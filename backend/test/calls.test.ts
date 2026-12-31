import { runDurableObjectAlarm, runInDurableObject } from 'cloudflare:test'
import { exports } from 'cloudflare:workers'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { CallEvent, QueueItem } from '../src/api'
import type { Person } from '../src/person'
import { Device, ok, personOf, pushesTo, refused } from './device'
import { fcm } from './fakes'
import { error, sfu } from './sfu'

const NUMBER = '+12025550123'
const MINUTE = 60_000
const OFFER = 'offer of the microphone'

/** Not kept: after a restart the old way to the object is broken. */
const person = () => personOf('thisguy')
const inside = <T>(work: (person: Person, state: DurableObjectState) => T | Promise<T>) => runInDurableObject(person(), work)
/** Lets everything happen that waits for nothing but the computer. */
const settle = () => new Promise(resolve => setTimeout(resolve, 60))

/** Time passes only when a test says so. A promise must be kept where it was made, hence the short real waits. */
const until = async (done: () => boolean) => { while (!done()) await new Promise(resolve => setTimeout(resolve, 2)) }
let waits: number[] = []
vi.spyOn(scheduler, 'wait').mockImplementation(ms => {
  const end = Date.now() + (ms as number)
  waits.push(end)
  return until(() => Date.now() >= end)
})

async function later(ms: number) {
  const end = Date.now() + ms
  for (;;) {
    await settle()
    const alarm = await inside((_, { storage }) => storage.getAlarm()) ?? Infinity
    waits = waits.filter(wait => wait > Date.now())
    const next = Math.min(alarm, ...waits)
    if (next > end) break
    vi.setSystemTime(Math.max(next, Date.now()))
    if (alarm <= Date.now()) await runDurableObjectAlarm(person())
  }
  vi.setSystemTime(end)
  await settle()
}

/** The runtime notes the time of a ping by its own clock: this translates it. */
let pings: { real: number; time: number }[] = []
const translatePings = () => inside(({ calls }) => {
  const { pinged } = calls
  calls.pinged = socket => pings.findLast(ping => ping.real <= pinged(socket))?.time ?? 0
})

/** A deployment or a new version of the runtime: what is in memory and all sockets are gone. */
async function restart() {
  waits = []
  await inside((_, state) => state.abort('restart')).catch(() => {})
  await settle()
  await translatePings()
}

/** Does not answer before the next restart. */
const hang = () => until(() => false) as Promise<undefined>

class Stream {
  events: CallEvent[] = []
  pongs = 0
  code: number | undefined

  constructor(private socket: WebSocket) {
    socket.addEventListener('message', ({ data }) => { data === 'pong' ? this.pongs++ : this.events.push(JSON.parse(data as string)) })
    socket.addEventListener('close', ({ code }) => { this.code = code })
    socket.accept()
  }

  static async open(device: Device, id: string): Promise<Stream> {
    const response = await Stream.request(device, id)
    expect(response.status, response.webSocket ? '' : await response.text()).toBe(101)
    const stream = new Stream(response.webSocket!)
    await settle()
    return stream
  }

  static request = (device: Device, id: string) => exports.default.fetch(`https://api.flarephone.app/v1/calls/${id}/events`, {
    headers: { Authorization: `Bearer ${device.token}`, Upgrade: 'websocket' },
  })

  send = (text: string) => this.socket.send(text)
  ping = () => {
    pings.push({ real: vi.getRealSystemTime(), time: Date.now() })
    this.socket.send('ping')
  }
  close = () => this.socket.close(1000)
  states = () => this.events.flatMap(event => event.type === 'state' ? event.state : [])
  offers = () => this.events.flatMap(event => event.type === 'media_offer' ? event.sdpOffer : [])
}

const place = (device: Device, id: string, change: object = {}) =>
  device.request('PUT', `/calls/${id}`, { lineId: 'line-1', to: NUMBER, sdpOffer: OFFER, ...change })
const answer = (device: Device, id: string) => device.request('POST', `/calls/${id}/answer`, { sdpOffer: OFFER })
const accept = (device: Device, id: string, sdpAnswer = 'answer of the app') => device.request('POST', `/calls/${id}/media/answer`, { sdpAnswer })
const hangUp = async (device: Device, id: string, reason?: string) =>
  expect((await device.request('POST', `/calls/${id}/hangup`, { reason })).status).toBe(204)
const sdpAnswer = async (response: Promise<Response>) => (await ok<{ sdpAnswer: string }>(await response)).sdpAnswer

/** What the app stores, without the lines. */
const history = async (device: Device) => (await device.items()).filter(item => item.type !== 'lines')
const ends = async (device: Device) => (await history(device)).filter(item => item.type === 'call_ended')
const row = (id: string) => inside((_, { storage: { sql } }) => sql.exec('SELECT * FROM call WHERE id = ?', id).toArray()[0])

/** Somebody calls the first line. */
async function ring(from = NUMBER): Promise<string> {
  await inside(({ calls }) => calls.incoming('line-1', from))
  return inside((_, { storage: { sql } }) => sql.exec<{ id: string }>("SELECT id FROM call WHERE state = 'ringing'").one().id)
}

/** An outgoing call in which both hear each other. */
async function talk(device: Device, to = NUMBER) {
  const id = crypto.randomUUID()
  await sdpAnswer(place(device, id, { to }))
  const stream = await Stream.open(device, id)
  await later(3_000)
  expect((await accept(device, id)).status).toBe(204)
  return { id, stream }
}

let phone: Device
let fid: string
beforeEach(async () => {
  vi.useFakeTimers({ toFake: ['Date'], now: Date.now() })
  await inside((_, { storage: { sql } }) => { for (const table of ['device', 'call', 'message']) sql.exec(`DELETE FROM ${table}`) })
  waits = []
  pings = []
  await translatePings()
  sfu.reset()
  fid = crypto.randomUUID()
  phone = await Device.signIn('thisguy', fid)
})
afterEach(() => {
  vi.useRealTimers()
  expect(sfu.complaints).toEqual([])
})

// ---- Outgoing ----

it('calls out: rings 3 s, then the caller hears the echo', async () => {
  const id = crypto.randomUUID()
  const startedAt = Date.now()
  const sdp = await sdpAnswer(place(phone, id))
  expect(sdp).toMatch(/^answer for /)
  expect(await history(phone)).toEqual([
    { type: 'call_started', callId: id, lineId: 'line-1', direction: 'outbound', remoteNumber: NUMBER, startedAt }])
  // There is no receipt, so the calling phone gets it by push as well.
  expect(pushesTo(fid).map(push => push.android.priority)).toEqual(['NORMAL'])

  const stream = await Stream.open(phone, id)
  await later(2_999)
  expect(stream.events).toEqual([{ type: 'state', state: 'dialing' }])
  await later(1)
  expect(stream.events.slice(1)).toEqual([
    { type: 'state', state: 'connected' }, { type: 'media_offer', sdpOffer: expect.stringMatching(/^offer of /) }])
  expect((await accept(phone, id)).status).toBe(204)

  // The echo: what is fetched is the microphone.
  expect(sfu.steps()).toEqual([
    'POST /sessions/new', 'POST /sessions/S/tracks/new publish', 'POST /sessions/new', 'POST /sessions/S/tracks/new pull',
    'PUT /sessions/S/renegotiate'])
  const [, publish, , pull, accepted] = sfu.requests
  expect(publish!.body!.sessionDescription).toEqual({ type: 'offer', sdp: OFFER })
  expect(publish!.path).toContain(pull!.body!.tracks![0]!.sessionId)
  expect(accepted!.path.split('/')[2]).toBe(pull!.path.split('/')[2])
  expect(accepted!.body!.sessionDescription).toEqual({ type: 'answer', sdp: 'answer of the app' })

  await later(1_000)
  await hangUp(phone, id)
  await settle()
  expect(stream.events.at(-1)).toEqual({ type: 'state', state: 'ended', endReason: 'local_hangup' })
  expect(stream.code).toBe(1000)
  expect(await ends(phone)).toEqual([
    { type: 'call_ended', callId: id, endReason: 'local_hangup', answeredAt: startedAt + 3_000, endedAt: startedAt + 4_000 }])
})

it('waits for the sound of the microphone, and gives up after 20 s', async () => {
  const errors = ['not_found_track_error', 'empty_track_error'] as const
  sfu.sound = () => errors[sfu.requests.length % 2]!
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  const stream = await Stream.open(phone, id)
  await later(10_000)
  sfu.sound = () => true
  await later(1_000)
  expect(stream.states()).toEqual(['dialing', 'connected'])
  // One session, however often it is tried.
  expect(sfu.steps().filter(step => step === 'POST /sessions/new')).toHaveLength(2)
  await hangUp(phone, id)

  sfu.sound = () => 'empty_track_error'
  const silent = crypto.randomUUID()
  await sdpAnswer(place(phone, silent))
  await later(22_999)
  expect((await row(silent))!.state).toBe('dialing')
  await later(1)
  expect((await ends(phone)).at(-1)).toMatchObject({ callId: silent, endReason: 'failed', answeredAt: expect.any(Number) })
  const requests = sfu.requests.length
  await later(5_000)
  expect(sfu.requests.length).toBe(requests)
})

it('ends a call to the busy and to the silent number', async () => {
  for (const [to, reason, after] of [['+12025550102', 'busy', 3_000], ['+12025550103', 'timeout', 30_000]] as const) {
    const id = crypto.randomUUID()
    await sdpAnswer(place(phone, id, { to }))
    const stream = await Stream.open(phone, id)
    await later(after - 1)
    expect(stream.states()).toEqual(['dialing'])
    await later(1)
    expect(stream.events.at(-1)).toEqual({ type: 'state', state: 'ended', endReason: reason })
    expect((await ends(phone)).at(-1)).toEqual({ type: 'call_ended', callId: id, endReason: reason, endedAt: Date.now() })
  }
})

it('has one call per line', async () => {
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await refused(await place(phone, crypto.randomUUID()), 409, 'line_busy')
  await sdpAnswer(place(phone, crypto.randomUUID(), { lineId: 'line-2' }))
  await hangUp(phone, id)
  await sdpAnswer(place(phone, crypto.randomUUID()))
  expect((await history(phone)).filter(item => item.type === 'call_started')).toHaveLength(3)
})

it('refuses what the contract does not allow, and keeps nothing of it', async () => {
  for (const change of [
    { to: '911' }, { to: '24273' }, { to: '12025550123' }, { to: '' }, { to: undefined }, { sdpOffer: '' }, { sdpOffer: undefined }, { lineId: undefined },
  ]) await refused(await place(phone, crypto.randomUUID(), change), 400, 'invalid_request')
  await refused(await place(phone, 'my-call'), 400, 'invalid_request')
  await refused(await place(phone, crypto.randomUUID(), { lineId: 'line-9' }), 404, 'not_found')
  const id = crypto.randomUUID()
  await refused(await answer(phone, id), 404, 'not_found')
  await refused(await accept(phone, id), 404, 'not_found')
  await refused(await Stream.request(phone, id), 404, 'not_found')
  await refused(await phone.request('GET', `/calls/${id}/events`), 400, 'invalid_request')
  await refused(await phone.request('POST', `/calls/${id}/hangup`, { reason: 'timeout' }), 400, 'invalid_request')
  await refused(await phone.request('POST', `/calls/${id}/dtmf`, { digits: '1' }), 501, 'not_supported')
  await refused(await phone.request('POST', `/calls/${id}/hold`, {}), 404, 'not_found')
  expect(await history(phone)).toEqual([])
  expect(sfu.requests).toEqual([])
})

it('dials nothing for a call that was hung up before it arrived', async () => {
  const id = crypto.randomUUID()
  await hangUp(phone, id)
  await refused(await place(phone, id), 409, 'call_gone')
  expect(sfu.requests).toEqual([])
  expect(await history(phone)).toEqual([])
  const stream = await Stream.open(phone, id)
  expect(stream.events).toEqual([{ type: 'state', state: 'ended', endReason: 'local_hangup' }])
})

it('answers a repeated request like the first, during and after it', async () => {
  const id = crypto.randomUUID()
  const [first, second] = await Promise.all([sdpAnswer(place(phone, id)), sdpAnswer(place(phone, id))])
  expect(second).toBe(first)
  await later(1_000)
  expect(await sdpAnswer(place(phone, id))).toBe(first)
  await later(2_000)
  expect(await sdpAnswer(place(phone, id))).toBe(first)
  expect(sfu.steps().filter(step => step.endsWith('publish'))).toHaveLength(1)
  expect(await history(phone)).toHaveLength(1)
  await hangUp(phone, id)
  await refused(await place(phone, id), 409, 'call_gone')
})

it('starts over when the media server refuses, without a second entry', async () => {
  const log = vi.spyOn(console, 'error').mockImplementation(() => {})
  const id = crypto.randomUUID()
  const failures: (() => Response)[] = [
    () => error(503, 'temporarily_unavailable_error'),
    () => { throw new Error('no network') },
    () => new Response('<html>', { status: 502 }),
    () => Response.json({ sessionId: 'x', errorCode: 'internal_error' }, { status: 201 }),
  ]
  // The failure of an item, in a reply that is a success otherwise.
  const item = () => Response.json(
    { tracks: [{ trackName: 'x', errorCode: 'internal_error', errorDescription: '' }], sessionDescription: { type: 'answer', sdp: '' } })
  for (const failure of failures) {
    sfu.before = failure
    await refused(await place(phone, id), 503, 'unavailable')
  }
  // Those are not what the media server's definition promises.
  sfu.complaints = []
  sfu.before = ({ body }) => body?.autoDiscover ? item() : undefined
  await refused(await place(phone, id), 503, 'unavailable')
  sfu.before = () => undefined
  await sdpAnswer(place(phone, id))
  expect(await history(phone)).toHaveLength(1)
  expect(log.mock.calls.flat().join(' ')).not.toMatch(/sfu-secret|offer/)
  log.mockRestore()
})

it('ends a call whose sound the media server refuses', async () => {
  const log = vi.spyOn(console, 'error').mockImplementation(() => {})
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  sfu.before = () => error(500, 'internal_error')
  await later(3_000)
  expect((await ends(phone))[0]).toMatchObject({ callId: id, endReason: 'failed' })
  log.mockRestore()
})

it('hangs up while the microphone is being published', async () => {
  let held = true
  sfu.before = async ({ body }) => { if (body?.autoDiscover) await until(() => !held) }
  const id = crypto.randomUUID()
  const placing = place(phone, id)
  await settle()
  await hangUp(phone, id)
  held = false
  await refused(await placing, 409, 'call_gone')
  await later(MINUTE)
  expect(await ends(phone)).toHaveLength(1)
  expect(sfu.steps()).toHaveLength(2)
})

it('hangs up while the sound of the other party is being fetched', async () => {
  let held = true
  sfu.before = async ({ body }) => { if (body?.tracks) await until(() => !held) }
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await later(3_000)
  expect(sfu.steps().at(-1)).toMatch(/ pull$/)
  await hangUp(phone, id)
  held = false
  await settle()
  expect((await row(id))!.state).toBe('ended')
  expect(await ends(phone)).toHaveLength(1)
})

// ---- The offered sound ----

it('passes the answer to the offer on once', async () => {
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await refused(await accept(phone, id), 400, 'invalid_request')
  await later(3_000)
  const early = await Stream.open(phone, id)
  const again = await Stream.open(phone, id)
  expect(early.offers()).toHaveLength(1)
  expect(again.offers()).toEqual(early.offers())
  const statuses = await Promise.all([accept(phone, id), accept(phone, id)])
  expect(statuses.map(response => response.status)).toEqual([204, 204])
  expect((await accept(phone, id)).status).toBe(204)
  await refused(await accept(phone, id, 'another answer'), 400, 'invalid_request')
  expect(sfu.steps().filter(step => step.startsWith('PUT'))).toHaveLength(1)
  expect((await Stream.open(phone, id)).events).toEqual([{ type: 'state', state: 'connected' }])
  await hangUp(phone, id)
  await refused(await accept(phone, id), 409, 'call_gone')
})

it('lets the app repeat an answer that did not get through', async () => {
  const log = vi.spyOn(console, 'error').mockImplementation(() => {})
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await later(3_000)
  sfu.before = () => error(503, 'temporarily_unavailable_error')
  await refused(await accept(phone, id), 503, 'unavailable')
  sfu.before = () => undefined
  expect((await Stream.open(phone, id)).offers()).toHaveLength(1)
  expect((await accept(phone, id)).status).toBe(204)
  log.mockRestore()
})

// ---- Incoming ----

it('rings every phone, and the first to answer gets the call', async () => {
  const otherFid = crypto.randomUUID()
  const other = await Device.signIn('thisguy', otherFid)
  const startedAt = Date.now()
  const id = await ring()
  await settle()
  for (const [device, address] of [[phone, fid], [other, otherFid]] as const) {
    const [push] = pushesTo(address)
    expect(push!.android).toEqual({ priority: 'HIGH', ttl: '0s' })
    expect(await device.open({ payload: push!.data.entry! })).toEqual(
      { type: 'call_started', callId: id, lineId: 'line-1', direction: 'inbound', remoteNumber: NUMBER, startedAt })
  }
  const mine = await Stream.open(phone, id)
  const theirs = await Stream.open(other, id)
  expect(theirs.events).toEqual([{ type: 'state', state: 'ringing' }])
  await later(5_000)

  const sdp = await sdpAnswer(answer(phone, id))
  await refused(await answer(other, id), 409, 'call_gone')
  expect(await sdpAnswer(answer(phone, id))).toBe(sdp)
  await settle()
  expect(mine.states()).toEqual(['ringing', 'connecting', 'connected'])
  expect(mine.offers()).toHaveLength(1)
  const elsewhere = { type: 'state', state: 'ended', endReason: 'answered_elsewhere' }
  expect(theirs.events.slice(1)).toEqual([elsewhere])
  expect(theirs.code).toBe(1000)
  const late = await Stream.open(other, id)
  expect(late.events).toEqual([elsewhere])
  expect(late.code).toBe(1000)
  expect((await accept(phone, id)).status).toBe(204)

  // From here on the other phone cannot do anything to it.
  await refused(await accept(other, id), 409, 'call_gone')
  for (const reason of [undefined, 'declined', 'failed']) await hangUp(other, id, reason)
  expect((await row(id))!.state).toBe('connected')
  await hangUp(phone, id)
  await hangUp(phone, id)
  expect(await ends(other)).toEqual([
    { type: 'call_ended', callId: id, endReason: 'local_hangup', answeredAt: startedAt + 5_000, endedAt: startedAt + 5_000 }])
})

it('gives the call to one of two that answer at once', async () => {
  const other = await Device.signIn('thisguy', crypto.randomUUID())
  const id = await ring()
  const statuses = (await Promise.all([answer(phone, id), answer(other, id)])).map(response => response.status)
  expect(statuses.sort()).toEqual([200, 409])
  expect(sfu.steps().filter(step => step.endsWith('publish'))).toHaveLength(1)
})

it('rings for 30 s', async () => {
  const id = await ring()
  const stream = await Stream.open(phone, id)
  await later(29_999)
  expect(stream.states()).toEqual(['ringing'])
  await later(1)
  expect(stream.events.at(-1)).toEqual({ type: 'state', state: 'ended', endReason: 'timeout' })
  expect(await ends(phone)).toEqual([{ type: 'call_ended', callId: id, endReason: 'timeout', endedAt: Date.now() }])
  await refused(await answer(phone, id), 409, 'call_gone')
})

it('stops ringing when the caller gives up', async () => {
  const id = await ring('')
  const stream = await Stream.open(phone, id)
  const told = await inside(async ({ calls, phone }) => {
    const hangUp = vi.spyOn(phone, 'hangUp')
    await calls.ended(id, 'caller_cancelled')
    await calls.ended(id, 'caller_cancelled')
    return hangUp.mock.calls
  })
  expect(told).toEqual([])
  await settle()
  expect(stream.events.at(-1)).toEqual({ type: 'state', state: 'ended', endReason: 'caller_cancelled' })
  expect(await history(phone)).toMatchObject([{ remoteNumber: '' }, { endReason: 'caller_cancelled' }])
})

it('declines for all phones, but one that cannot take the call leaves it to the others', async () => {
  const other = await Device.signIn('thisguy', crypto.randomUUID())
  await Device.signIn('thisguy') // without an address for pushes it cannot ring
  const reasonOf = async (id: string) => (await row(id))!.end_reason

  const first = await ring()
  await hangUp(phone, first)
  expect(await reasonOf(first)).toBe('declined')

  const second = await ring()
  await hangUp(phone, second, 'busy')
  await hangUp(phone, second, 'busy')
  expect((await row(second))!.state).toBe('ringing')
  await hangUp(other, second, 'failed')
  expect(await reasonOf(second)).toBe('failed')

  const third = await ring()
  await other.request('POST', '/auth/logout')
  await hangUp(phone, third, 'busy')
  expect(await reasonOf(third)).toBe('busy')
  expect((await ends(phone)).map(item => (item as { endReason: string }).endReason)).toEqual(['declined', 'failed', 'busy'])
})

it('writes a call for a busy line down at once, and does not ring', async () => {
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await settle()
  const before = pushesTo(fid).length
  await inside(({ calls }) => calls.incoming('line-1', '+12025550122'))
  await settle()
  const [, started, ended] = await history(phone) as [QueueItem, QueueItem & { type: 'call_started' }, QueueItem]
  expect(started).toMatchObject({ type: 'call_started', direction: 'inbound', remoteNumber: '+12025550122' })
  expect(ended).toEqual({ type: 'call_ended', callId: started.callId, endReason: 'busy', endedAt: started.startedAt })
  const pushes = pushesTo(fid).slice(before)
  expect(pushes).toHaveLength(1)
  expect(await phone.open({ payload: pushes[0]!.data.entry! })).toEqual(ended)
  expect((await Stream.open(phone, started.callId)).events).toEqual([{ type: 'state', state: 'ended', endReason: 'busy' }])
  expect((await row(id))!.state).toBe('dialing')
})

it('repeats the push of a call only while it rings', async () => {
  const log = vi.spyOn(console, 'warn').mockImplementation(() => {})
  const busy = () => new Response('', { status: 503 })
  fcm.failures.push(busy, busy)
  const id = await ring()
  await later(10_000)
  expect(fcm.failures).toEqual([])
  await hangUp(phone, id)
  await settle()
  const pushes = pushesTo(fid).length
  await later(20_000)
  expect(pushesTo(fid)).toHaveLength(pushes)
  log.mockRestore()
})

// ---- The demo ----

it('is called back 10 s after hanging up, although the object has forgotten everything during the call', async () => {
  const { id } = await talk(phone, '+12025550101')
  await restart()
  await hangUp(phone, id)
  await later(9_999)
  expect(await ends(phone)).toHaveLength((await history(phone)).length - 1)
  await later(1)
  expect((await history(phone)).at(-1)).toMatchObject({ type: 'call_started', direction: 'inbound', remoteNumber: '+12025550101' })
})

it('is called after the text "call me"', async () => {
  await phone.text(' Call me ', { to: [NUMBER] })
  await later(11_999)
  expect((await history(phone)).map(item => item.type)).toEqual(['message', 'status'])
  await later(1)
  expect((await history(phone)).at(-1)).toMatchObject({ type: 'call_started', direction: 'inbound', lineId: 'line-1', remoteNumber: NUMBER })
  await later(5_000)
  expect(await history(phone)).toHaveLength(3)
})

// ---- Limits ----

it('goes on for as long as the app sends its ping, also on hold', async () => {
  const { id, stream } = await talk(phone)
  for (let i = 0; i < 10; i++) {
    stream.ping()
    await later(20_000)
  }
  expect(stream.pongs).toBe(10)
  expect((await row(id))!.state).toBe('connected')
  // The backend hears nothing of a call on hold.
  expect(stream.events).toHaveLength(3)
})

it('takes no harm from anything else on the stream', async () => {
  const { id, stream } = await talk(phone)
  stream.send('hello')
  await settle()
  await later(80_000)
  stream.ping()
  await later(20_000)
  expect(stream.pongs).toBe(1)
  expect((await row(id))!.state).toBe('connected')
})

it('ends a call 90 s after the last ping of the app', async () => {
  const { id, stream } = await talk(phone)
  await later(12_000)
  stream.ping()
  await settle()
  await later(89_999)
  expect((await row(id))!.state).toBe('connected')
  await later(1)
  expect((await row(id))!.end_reason).toBe('failed')
})

it('counts the last ping of a stream that broke, and each new stream', async () => {
  const { id, stream } = await talk(phone)
  await later(25_000)
  stream.ping()
  await settle()
  stream.close()
  await later(80_000)
  await Stream.open(phone, id).then(again => again.close())
  await later(89_999)
  expect((await row(id))!.state).toBe('connected')
  await later(1)
  expect((await row(id))!.state).toBe('ended')
})

it('does not count the pings of another phone', async () => {
  const other = await Device.signIn('thisguy', crypto.randomUUID())
  const id = await ring()
  const theirs = await Stream.open(other, id)
  await sdpAnswer(answer(phone, id))
  for (let i = 0; i < 5; i++) {
    try { theirs.ping() } catch { /* closed */ }
    await later(20_000)
  }
  expect((await row(id))!.end_reason).toBe('failed')
})

it('forgets a call 1 h after its end', async () => {
  const { id, stream } = await talk(phone)
  stream.close()
  await hangUp(phone, id)
  const { sdp_answer, sdp_offer } = (await row(id))!
  expect([sdp_answer, sdp_offer]).toEqual([null, null])
  await later(60 * MINUTE - 1)
  expect((await Stream.open(phone, id)).states()).toEqual(['ended'])
  await later(1)
  expect(await row(id)).toBe(undefined)
  await refused(await Stream.request(phone, id), 404, 'not_found')
})

// ---- Restarts ----

it('survives a restart before the microphone is published', async () => {
  sfu.before = hang
  const id = crypto.randomUUID()
  const lost = place(phone, id).catch(() => {})
  await settle()
  await restart()
  sfu.before = () => undefined
  await sdpAnswer(place(phone, id))
  await later(3_000)
  expect((await row(id))!.state).toBe('connected')
  expect(await history(phone)).toHaveLength(1)
  await lost
})

it('fails a call whose invented callee is lost in a restart, after 90 s', async () => {
  const id = crypto.randomUUID()
  const sdp = await sdpAnswer(place(phone, id))
  await later(1_000)
  await restart()
  expect(await sdpAnswer(place(phone, id))).toBe(sdp)
  const stream = await Stream.open(phone, id)
  await later(88_999)
  expect(stream.states()).toEqual(['dialing'])
  await later(1)
  expect(stream.events.at(-1)).toEqual({ type: 'state', state: 'ended', endReason: 'failed' })
})

it('connects after a restart in the middle of connecting', async () => {
  sfu.sound = () => 'empty_track_error'
  const id = await ring()
  await sdpAnswer(answer(phone, id))
  await later(2_000)
  sfu.sound = () => true
  // Whatever comes next wakes the object: the app opens its stream again.
  await restart()
  const stream = await Stream.open(phone, id)
  await settle()
  expect(stream.states().at(-1)).toBe('connected')
  expect(stream.offers()).toHaveLength(1)
  expect((await accept(phone, id)).status).toBe(204)
})

it('keeps a ringing call and its limit over a restart', async () => {
  const id = await ring()
  await later(10_000)
  await restart()
  expect((await Stream.open(phone, id)).states()).toEqual(['ringing'])
  await later(20_000)
  expect((await row(id))!.end_reason).toBe('timeout')
})

it('does not pass an answer on again after a restart in the middle of it', async () => {
  const id = crypto.randomUUID()
  await sdpAnswer(place(phone, id))
  await later(3_000)
  sfu.before = hang
  const lost = accept(phone, id).catch(() => {})
  await settle()
  await restart()
  sfu.before = () => undefined
  expect((await accept(phone, id)).status).toBe(204)
  expect(sfu.steps().filter(step => step.startsWith('PUT'))).toHaveLength(1)
  await lost
})

it('goes on talking over a restart', async () => {
  const { id } = await talk(phone)
  await later(20_000)
  await restart()
  const stream = await Stream.open(phone, id)
  expect(stream.events).toEqual([{ type: 'state', state: 'connected' }])
  await later(80_000)
  expect((await row(id))!.state).toBe('connected')
  await hangUp(phone, id)
  expect(await ends(phone)).toHaveLength(1)
})
