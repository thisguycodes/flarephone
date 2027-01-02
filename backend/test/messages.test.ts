import { evictDurableObject, runInDurableObject } from 'cloudflare:test'
import { exports } from 'cloudflare:workers'
import { beforeEach, expect, it, vi } from 'vitest'
import type { Message } from '../src/api'
import type { Person } from '../src/person'
import { Device, messageOf, ok, personOf, pushesTo, refused } from './device'

const wait = vi.spyOn(scheduler, 'wait')
/** The demo waits in no time. */
beforeEach(() => { wait.mockReset().mockResolvedValue(undefined) })

/** What the app would have in the end, without the lines. */
const until = async (device: Device, count: number) =>
  vi.waitFor(async () => {
    const items = (await device.items()).slice(1)
    expect(items.length).toBe(count)
    return items
  }, 3_000)

/** Replaces the provider by one that notes what it is given. */
const provider = (send: (message: Message) => Promise<void>) =>
  runInDurableObject(personOf('thisguy'), (person: Person) => {
    person.phone.send = send
  })

it('puts a text into every queue, then its delivery and the reply', async () => {
  const phone = await Device.signIn('thisguy', 'fid-1')
  const other = await Device.signIn('thisguy', 'fid-2')
  const id = crypto.randomUUID()
  const before = Date.now()
  const { entry } = await phone.text('Hello ThisGuy', { id, to: ['+12025550123', '+12025550122', '+12025550123'] })
  const message = messageOf(await phone.open(entry!))
  expect(message).toEqual({
    id, lineId: 'line-1', direction: 'outbound', from: '+12025550100', participants: ['+12025550122', '+12025550123'],
    text: 'Hello ThisGuy', media: [], status: 'sent', attempt: 1, sentAt: expect.any(Number),
  })
  expect(message.sentAt).toBeGreaterThanOrEqual(before)

  const items = await until(phone, 3)
  expect(items.slice(0, 2)).toEqual([{ type: 'message', message }, { type: 'status', messageId: id, attempt: 1, status: 'delivered' }])
  expect(messageOf(items[2]!)).toEqual({
    id: expect.not.stringMatching(id), lineId: 'line-1', direction: 'inbound', from: '+12025550122',
    participants: ['+12025550122', '+12025550123'], text: 'You said: "Hello ThisGuy"', media: [], status: 'received', attempt: 1,
    sentAt: expect.any(Number),
  })
  expect(wait.mock.calls).toEqual([[2_000], [3_000]])
  expect(await other.items().then(all => all.slice(1))).toEqual(items)
  await vi.waitFor(() => expect([pushesTo('fid-1').length, pushesTo('fid-2').length]).toEqual([2, 3]))
})

it('reports a text to the undeliverable number as failed, without a reply', async () => {
  const phone = await Device.signIn('thisguy')
  await phone.text('Hello', { to: ['+12025550104'] })
  expect((await until(phone, 2))[1]).toMatchObject({ type: 'status', status: 'failed' })
  expect(wait.mock.calls).toEqual([[2_000]])
})

it('sends each attempt once and answers with the entry of the latest', async () => {
  const phone = await Device.signIn('thisguy')
  const other = await Device.signIn('thisguy')
  const sent: number[] = []
  await provider(async ({ attempt }) => { sent.push(attempt) })
  const id = crypto.randomUUID()
  const first = await phone.text('Hello', { id })
  expect(await phone.text('Hello', { id })).toEqual(first)
  const third = await phone.text('Hello', { id, attempt: 3 })
  expect(third.entry!.previous).toBe(first.entry!.number)
  expect(await phone.text('Hello', { id, attempt: 3 })).toEqual(third)
  expect(await phone.text('Hello', { id, attempt: 2 })).toEqual(third)
  const theirs = await other.text('Hello', { id, attempt: 3 })
  expect(messageOf(await other.open(theirs.entry!))).toEqual(messageOf(await phone.open(third.entry!)))
  expect(sent).toEqual([1, 3])

  await phone.confirm(third.entry!.number)
  await evictDurableObject(personOf('thisguy'))
  const repeated = await phone.text('Hello', { id, attempt: 3 })
  expect(await phone.open(repeated.entry!)).toEqual({ type: 'status', messageId: id, attempt: 3, status: 'sent' })
  expect(repeated.entry!.previous).toBe(third.entry!.number)
  expect(await until(other, 3)).toHaveLength(3)
  expect(sent).toEqual([1, 3])
})

it('tells a phone that signs in later what became of a text it has a copy of', async () => {
  const old = await Device.signIn('thisguy')
  const id = crypto.randomUUID()
  const sent: string[] = []
  await provider(async message => { sent.push(message.id) })
  await old.text('Hello', { id })
  await runInDurableObject(personOf('thisguy'), ({ messages }: Person) => messages.status(id, 1, 'failed'))
  const copy = await Device.signIn('thisguy')
  const { entry } = await copy.text('Hello', { id })
  expect(await copy.open(entry!)).toEqual({ type: 'status', messageId: id, attempt: 1, status: 'failed' })
  expect(sent).toEqual([id])
})

it('sends again, without a second entry, when it is not known that the provider has it', async () => {
  const phone = await Device.signIn('thisguy')
  const id = crypto.randomUUID()
  const request = () => phone.request('PUT', `/messages/${id}`, { lineId: 'line-1', to: ['+12025550123'], text: 'Hello', attempt: 1 })
  const log = vi.spyOn(console, 'error').mockImplementation(() => {})
  await provider(async () => { throw new Error('no network') })
  await refused(await request(), 500, 'internal')
  await evictDurableObject(personOf('thisguy'))
  const sent: (string | undefined)[] = []
  await provider(async ({ text }) => { sent.push(text) })
  const receipt = await ok(await request())
  expect(await ok(await request())).toEqual(receipt)
  expect(sent).toEqual(['Hello'])
  expect(await until(phone, 1)).toHaveLength(1)
  log.mockRestore()
})

it('sends once when the same request comes several times at once', async () => {
  const phone = await Device.signIn('thisguy')
  let sent = 0
  await provider(async () => {
    sent++
    await new Promise(resolve => setTimeout(resolve, 50))
  })
  const id = crypto.randomUUID()
  const [first, ...more] = await Promise.all([1, 2, 3, 4].map(() => phone.text('Hello', { id })))
  for (const receipt of more) expect(receipt).toEqual(first)
  expect(sent).toBe(1)
})

it('passes on a report of the provider once, and only about the latest attempt', async () => {
  const phone = await Device.signIn('thisguy')
  await provider(async () => {})
  const id = crypto.randomUUID()
  await phone.text('Hello', { id, attempt: 2 })
  await runInDurableObject(personOf('thisguy'), async ({ messages }: Person) => {
    await messages.status(id, 1, 'failed')
    await messages.status(id, 2, 'delivered')
    await messages.status(id, 2, 'delivered')
    await messages.status(crypto.randomUUID(), 1, 'delivered')
  })
  expect((await until(phone, 2))[1]).toEqual({ type: 'status', messageId: id, attempt: 2, status: 'delivered' })
})

it('refuses what the contract does not allow, and keeps nothing of it', async () => {
  const phone = await Device.signIn('thisguy')
  const good = { lineId: 'line-1', to: ['+12025550123'], text: 'Hello', attempt: 1 }
  const put = (change: object, id: string = crypto.randomUUID()) => phone.request('PUT', `/messages/${id}`, { ...good, ...change })
  for (const change of [
    { to: [] }, { to: ['AMAZON'] }, { to: '+12025550123' }, { to: ['+12025550100'] }, { text: '' }, { text: null }, { text: undefined },
    { attempt: 0 }, { attempt: 1.5 }, { attempt: undefined }, { lineId: undefined },
  ]) await refused(await put(change), 400, 'invalid_request')
  await refused(await put({}, 'my-message'), 400, 'invalid_request')
  await refused(await put({ lineId: 'line-9' }), 404, 'not_found')
  await refused(await put({ text: 'x'.repeat(65_536) }), 413, 'too_large')
  const files = new FormData()
  files.set('message', JSON.stringify(good))
  files.set('file', new File(['x'], 'sunset.png'))
  const request = new Request(`https://api.flarephone.app/v1/messages/${crypto.randomUUID()}`, {
    method: 'PUT', body: files, headers: { Authorization: `Bearer ${phone.token}` },
  })
  await refused(await exports.default.fetch(request), 501, 'not_supported')
  await until(phone, 0)
})

it('puts read marks into every queue', async () => {
  const phone = await Device.signIn('thisguy')
  const other = await Device.signIn('thisguy')
  const entry = await phone.markRead('a', 'b')
  expect(await phone.open(entry)).toEqual({ type: 'read', messageIds: ['a', 'b'] })
  expect(await until(other, 1)).toEqual([{ type: 'read', messageIds: ['a', 'b'] }])
  for (const messageIds of [[], ['a b'], [1], Array.from({ length: 201 }, (_, i) => `${i}`), undefined]) {
    await refused(await phone.request('POST', '/messages/read', { messageIds }), 400, 'invalid_request')
  }
})
