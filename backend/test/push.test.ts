import { runInDurableObject } from 'cloudflare:test'
import { beforeEach, expect, it, vi } from 'vitest'
import type { QueueItem } from '../src/api'
import type { Person } from '../src/person'
import { Device, messageOf, ok, personOf, pushesTo, refused } from './device'
import { fcm } from './fakes'

const wait = vi.spyOn(scheduler, 'wait')
beforeEach(() => { wait.mockReset().mockResolvedValue(undefined) })

/** Something happens that no device has asked for. */
const happens = (item: QueueItem) =>
  runInDurableObject(personOf('thisguy'), async (person: Person) => { await person.exclusive(() => person.change([item])) })

const callStarted = (direction: 'inbound' | 'outbound'): QueueItem =>
  ({ type: 'call_started', callId: 'c1', lineId: 'line-1', direction, remoteNumber: '+12025550123', startedAt: 1 })

const push = (fid: string, count = 1) => vi.waitFor(() => {
  expect(pushesTo(fid).length).toBe(count)
  return pushesTo(fid)[count - 1]!
})

let fid: string
beforeEach(() => { fid = crypto.randomUUID() })

it('brings the same sealed entry as the queue', async () => {
  const phone = await Device.signIn('thisguy', fid)
  await happens({ type: 'read', messageIds: ['a'] })
  const entry = (await phone.read()).at(-1)!
  expect(await push(fid)).toEqual({
    fid,
    data: { deviceId: phone.id, number: `${entry.number}`, previous: `${entry.previous}`, keyId: entry.keyId, entry: entry.payload },
    android: { priority: 'NORMAL', ttl: '604800s' },
  })
})

it('leaves out the entry if it does not fit: 1,852 bytes do, 1,853 do not', async () => {
  const phone = await Device.signIn('thisguy', fid)
  const item = (length: number) => ({ type: 'read', messageIds: ['x'.repeat(length - '{"type":"read","messageIds":[""]}'.length)] }) satisfies QueueItem
  await happens(item(1_852))
  const { data } = await push(fid)
  expect(Object.entries(data).flat().join('').length).toBe(4_094)
  await happens(item(1_853))
  const entry = (await phone.read()).at(-1)!
  expect((await push(fid, 2)).data).toEqual({ deviceId: phone.id, number: `${entry.number}`, previous: `${entry.previous}` })
})

it('brings a text of 430 letters in two parts, and a longer one only by its numbers', async () => {
  const phone = await Device.signIn('thisguy', fid)
  const text = (length: number): QueueItem => ({
    type: 'message',
    message: {
      id: crypto.randomUUID(), lineId: 'line-1', direction: 'inbound', from: '+12025550123', participants: ['+12025550123'],
      text: 'x'.repeat(length), files: 0, status: 'received', attempt: 1, sentAt: Date.now(),
    },
  })
  await happens(text(430))
  const entry = (await phone.read()).at(-1)!
  expect((await push(fid)).data).toEqual({
    deviceId: phone.id, number: `${entry.number}`, previous: `${entry.previous}`, keyId: entry.keyId, entry: entry.payload,
    contentKeyId: entry.contentKeyId, content: entry.content,
  })
  await happens(text(470))
  expect(Object.keys((await push(fid, 2)).data)).toEqual(['deviceId', 'number', 'previous'])
  expect(messageOf(await phone.open((await phone.read()).at(-1)!)).text).toHaveLength(470)
})

it('hurries only for received messages and calls', async () => {
  const phone = await Device.signIn('thisguy', fid)
  const message = {
    id: 'm1', lineId: 'line-1', from: '+12025550123', participants: ['+12025550123'], text: 'Hi', files: 0, attempt: 1, sentAt: 1,
  }
  const cases: [QueueItem, string, string][] = [
    [{ type: 'message', message: { ...message, direction: 'inbound', status: 'received' } }, 'HIGH', '604800s'],
    [{ type: 'message', message: { ...message, direction: 'outbound', status: 'sent' } }, 'NORMAL', '604800s'],
    [{ type: 'status', messageId: 'm1', attempt: 1, status: 'failed' }, 'NORMAL', '604800s'],
    [callStarted('inbound'), 'HIGH', '0s'],
    [callStarted('outbound'), 'NORMAL', '604800s'],
    [{ type: 'call_ended', callId: 'c1', endReason: 'timeout', endedAt: 2 }, 'NORMAL', '604800s'],
  ]
  let count = 0
  for (const [item, priority, ttl] of cases) {
    await happens(item)
    expect((await push(fid, ++count)).android).toEqual({ priority, ttl })
  }
  // A copy of its token was used: signed out, but still told.
  const next = phone.token.replace('.1.', '.2.')
  await phone.request('POST', '/auth/renew', { nextToken: next })
  await ok(await phone.request('POST', '/queue', { after: 0, publicKey: phone.publicKey }, next))
  await refused(await phone.request('POST', '/auth/renew', { nextToken: `${phone.token.split('.')[0]}.2.${'A'.repeat(43)}` }), 401, 'unauthorized')
  await happens(callStarted('inbound'))
  expect((await push(fid, ++count)).android).toEqual({ priority: 'NORMAL', ttl: '604800s' })
})

it('gives an address to the last device that sent it', async () => {
  const before = await Device.signIn('thisguy', fid)
  const now = await Device.signIn('thisguy', fid)
  await happens({ type: 'read', messageIds: ['a'] })
  expect((await push(fid)).data.deviceId).toBe(now.id)
  expect(before.id).not.toBe(now.id)
})

it('forgets an address that FCM no longer knows', async () => {
  await Device.signIn('thisguy', fid)
  const address = () => runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) =>
    sql.exec('SELECT id FROM device WHERE fid = ?', fid).toArray().length)
  await onlyDevice(fid)
  fcm.failures.push(() => Response.json({
    error: { code: 404, status: 'NOT_FOUND', details: [{ '@type': 'type.googleapis.com/google.firebase.fcm.v1.FcmError', errorCode: 'UNREGISTERED' }] },
  }, { status: 404 }))
  expect(await address()).toBe(1)
  await happens({ type: 'read', messageIds: ['a'] })
  await vi.waitFor(async () => expect(await address()).toBe(0))
  expect(pushesTo(fid)).toEqual([])
  expect(wait).not.toHaveBeenCalled()
})

it('tries again after 10 s, twice, when FCM or its sign-in fails for now', async () => {
  const log = vi.spyOn(console, 'warn').mockImplementation(() => {})
  await Device.signIn('thisguy', fid)
  await onlyDevice(fid)
  fcm.failures.push(() => new Response('', { status: 429 }), () => { throw new Error('no access token') })
  await happens({ type: 'read', messageIds: ['a'] })
  await push(fid)
  expect(wait.mock.calls).toEqual([[10_000], [10_000]])

  fcm.failures.push(...Array.from({ length: 3 }, () => () => new Response('', { status: 503 })))
  await happens({ type: 'read', messageIds: ['b'] })
  await vi.waitFor(() => expect(fcm.failures).toEqual([]))

  fcm.failures.push(() => new Response('', { status: 400 }))
  await happens({ type: 'read', messageIds: ['c'] })
  await vi.waitFor(() => expect(fcm.failures).toEqual([]))
  await happens({ type: 'read', messageIds: ['d'] })
  await push(fid, 2)
  expect(wait).toHaveBeenCalledTimes(4)
  expect(log.mock.calls.flat().filter(text => String(text).includes(fid))).toEqual([])
  log.mockRestore()
})

/** So that a prepared failure meets the right push. */
const onlyDevice = (fid: string) => runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) => {
  sql.exec('UPDATE device SET fid = NULL WHERE fid <> ?', fid)
})
