import { evictDurableObject, runDurableObjectAlarm, runInDurableObject } from 'cloudflare:test'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { lines } from '../src/demo'
import { suite } from '../src/seal'
import { Device, personOf, refused } from './device'

const HOUR = 3_600_000
const DAY = 24 * HOUR

beforeEach(() => { vi.useFakeTimers({ toFake: ['Date'], now: Date.now() }) })
afterEach(() => { vi.useRealTimers() })

const later = (ms: number) => vi.setSystemTime(Date.now() + ms)
const types = async (device: Device) => (await device.items()).map(item => item.type)
const reads = async (device: Device, after = 0) => (await device.items(after)).flatMap(item => item.type === 'read' ? item.messageIds : [])
const adopt = async (device: Device, ...others: string[]) =>
  expect((await device.request('POST', '/queue/adopt', { deviceIds: others })).status).toBe(204)

it('starts with the lines, and has them again for whoever starts at 0', async () => {
  const phone = await Device.signIn('thisguy')
  const [first, ...more] = await phone.read()
  expect(more).toEqual([])
  expect(first!.previous).toBe(0)
  expect(await phone.open(first!)).toEqual({ type: 'lines', lines })

  await phone.confirm(first!.number)
  expect(await phone.read(first!.number)).toEqual([])
  const [again] = await phone.read()
  expect(again!.previous).toBe(first!.number)
  expect(await phone.open(again!)).toEqual({ type: 'lines', lines })
  expect(await phone.read()).toEqual([again])
})

it('numbers the entries by the time, always upwards, and links them without a gap', async () => {
  const phone = await Device.signIn('thisguy')
  const other = await Device.signIn('thisguy')
  const start = Date.now()
  const receipts = [await phone.markRead('a'), await phone.markRead('b')]
  later(1_000)
  receipts.push(await phone.markRead('c'))
  vi.setSystemTime(start - HOUR)
  receipts.push(await phone.markRead('d'))
  await evictDurableObject(personOf('thisguy'))
  receipts.push(await phone.markRead('e'))

  const entries = await phone.read()
  expect(entries.slice(1)).toEqual(receipts)
  expect(entries.map(entry => entry.number)).toEqual([start, start + 1, start + 2, start + 1_000, start + 1_001, start + 1_002])
  expect(entries.map(entry => entry.previous)).toEqual([0, ...entries.slice(0, -1).map(entry => entry.number)])
  expect(await phone.read(entries[3]!.number)).toEqual(entries.slice(4))
  expect(await reads(phone)).toEqual(['a', 'b', 'c', 'd', 'e'])
  expect(await reads(other)).toEqual(['a', 'b', 'c', 'd', 'e'])
})

it('loses nothing when many changes come at once', async () => {
  const phone = await Device.signIn('thisguy')
  const ids = Array.from({ length: 20 }, (_, i) => `m${i}`)
  await Promise.all(ids.map(id => phone.markRead(id)))
  const entries = await phone.read()
  expect(entries.map(entry => entry.previous)).toEqual([0, ...entries.slice(0, -1).map(entry => entry.number)])
  expect((await reads(phone)).sort()).toEqual(ids.sort())
})

it('leaves nothing out for a device that signs in while an entry is being sealed', async () => {
  const phone = await Device.signIn('thisguy')
  const { promise: held, resolve: release } = Promise.withResolvers<void>()
  const seal = suite.Seal.bind(suite)
  const spy = vi.spyOn(suite, 'Seal').mockImplementationOnce(async (...args) => {
    await held
    return seal(...args)
  })
  const marking = phone.markRead('a')
  await vi.waitFor(() => expect(spy).toHaveBeenCalled())
  const signingIn = Device.signIn('thisguy')
  await new Promise(resolve => setTimeout(resolve, 200))
  later(1_000)
  release()
  const { number } = await marking
  spy.mockRestore()
  // The new queue starts after the change, not before it and without it.
  const [first] = await (await signingIn).read()
  expect(first!.number).toBeGreaterThanOrEqual(number)
})

it('gives out pages of 200 entries and about 1 MB', async () => {
  const phone = await Device.signIn('thisguy')
  await runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) => {
    const { last } = sql.exec<{ last: number }>('SELECT last FROM device WHERE id = ?', phone.id).one()
    for (let i = 1; i <= 210; i++) {
      sql.exec("INSERT INTO entry VALUES (?, ?, ?, 'k', 'read', NULL, ?, ?)", phone.id, last + i, last + i - 1, new Uint8Array(i > 200 ? 300_000 : 10), Date.now())
    }
    sql.exec('UPDATE device SET last = last + 210 WHERE id = ?', phone.id)
  })
  const first = await phone.page()
  expect([first.entries.length, first.more]).toEqual([200, true])
  const second = await phone.page(first.entries.at(-1)!.number)
  expect([second.entries.length, second.more]).toEqual([4, true])
  let page = second
  let count = 204
  while (page.more) {
    page = await phone.page(page.entries.at(-1)!.number)
    count += page.entries.length
  }
  expect(count).toBe(211)
})

it('deletes what is confirmed, only for this device', async () => {
  const phone = await Device.signIn('thisguy')
  const other = await Device.signIn('thisguy')
  await phone.markRead('a')
  const { number } = await phone.markRead('b')
  await phone.markRead('c')
  await phone.confirm(number)
  await phone.confirm(number)
  expect(await reads(phone, 1)).toEqual(['c'])
  expect(await reads(other)).toEqual(['a', 'b', 'c'])
})

it('seals for the new key from then on, and asks for the next one after 7 days', async () => {
  const phone = await Device.signIn('thisguy')
  later(7 * DAY)
  expect(await phone.confirm(0)).toBe(false)
  later(1)
  expect(await phone.confirm(0)).toBe(true)
  await phone.newKey()
  expect(await phone.confirm(0)).toBe(false)
  const [old] = await phone.read()
  const entry = await phone.markRead('a')
  expect(entry.keyId).not.toBe(old!.keyId)
  later(7 * DAY)
  await phone.read()
  expect(await phone.confirm(0)).toBe(false)
  later(1)
  expect(await phone.confirm(0)).toBe(true)
  expect(await types(phone)).toEqual(['lines', 'read'])
})

it('refuses a damaged key, so that it cannot block the queues', async () => {
  const phone = await Device.signIn('thisguy')
  const damaged = new Uint8Array(1216).fill(255).toBase64()
  await refused(await phone.request('POST', '/queue', { after: 0, publicKey: damaged }), 400, 'invalid_request')
  await refused(await phone.request('POST', '/queue/confirm', { number: 0, publicKey: damaged }), 400, 'invalid_request')
  await refused(await phone.request('POST', '/queue', { after: -1, publicKey: phone.publicKey }), 400, 'invalid_request')
  await refused(await phone.request('POST', '/queue', { after: '0', publicKey: phone.publicKey }), 400, 'invalid_request')
  await phone.markRead('a')
})

it('adopts what waits for other devices, once', async () => {
  const lost = await Device.signIn('thisguy')
  const { number } = await lost.markRead('confirmed')
  await lost.markRead('waiting')
  await lost.confirm(number)

  const phone = await Device.signIn('thisguy')
  phone.takeKeys(lost)
  await adopt(phone, lost.id, lost.id, phone.id, crypto.randomUUID())
  await adopt(phone, lost.id)
  const entries = await phone.read()
  expect(await reads(phone)).toEqual(['waiting'])
  expect(entries.map(entry => entry.previous)).toEqual([0, entries[0]!.number])
  const [original] = await lost.read(number)
  expect(entries[1]).toMatchObject({ keyId: original!.keyId, payload: original!.payload })

  await lost.markRead('later')
  expect(await reads(phone)).toEqual(['waiting', 'later'])
  await refused(await phone.request('POST', '/queue/adopt', { deviceIds: ['x'] }), 400, 'invalid_request')
})

it('does not adopt again what it has from a third device', async () => {
  const first = await Device.signIn('thisguy')
  await first.markRead('a')
  const second = await Device.signIn('thisguy')
  await adopt(second, first.id)
  await second.markRead('b')
  const third = await Device.signIn('thisguy')
  await adopt(third, first.id, second.id)
  await adopt(first, second.id, third.id)
  third.takeKeys(first)
  third.takeKeys(second)
  // One of each device's own entries: its lines, "a" for the first, "b" for the first and the second.
  expect((await types(third)).sort()).toEqual(['lines', 'lines', 'lines', 'read', 'read', 'read'])
  expect(await first.read()).toHaveLength(6)
})

it('keeps an entry for 30 days from its arrival, also an adopted one', async () => {
  const old = await Device.signIn('thisguy')
  await old.markRead('a')
  const person = personOf('thisguy')
  later(20 * DAY)
  await old.read()
  const phone = await Device.signIn('thisguy')
  phone.takeKeys(old)
  await adopt(phone, old.id)
  await old.request('POST', '/auth/renew', { nextToken: old.token.replace('.1.', '.2.') })
  old.token = old.token.replace('.1.', '.2.')
  later(10 * DAY - 1)
  await evictDurableObject(person)
  await runDurableObjectAlarm(person)
  expect(await reads(phone)).toEqual(['a'])
  expect(await runInDurableObject(person, (_, { storage }) => storage.getAlarm())).toBe(Date.now() + 1)
  later(1)
  await runDurableObjectAlarm(person)
  expect(await reads(phone, 1)).toEqual([])
  expect(await reads(old, 1)).toEqual([])
})

it('deletes a device 30 days after its last contact; the same id then starts a new queue', async () => {
  const person = personOf('somebody')
  const phone = await Device.signIn('somebody')
  const other = await Device.signIn('somebody')
  await adopt(other, phone.id)
  const { number } = await phone.markRead('a')
  later(DAY)
  await phone.read()
  later(30 * DAY - 1)
  await runDurableObjectAlarm(person)
  const devices = () => runInDurableObject(person, (_, { storage: { sql } }) => sql.exec('SELECT id FROM device').toArray().map(row => row.id))
  expect(await devices()).toEqual([phone.id])
  later(1)
  await runDurableObjectAlarm(person)
  await runInDurableObject(person, async (_, { storage }) => {
    for (const table of ['device', 'entry', 'message', 'adopted']) expect(storage.sql.exec(`SELECT * FROM ${table}`).toArray()).toEqual([])
    expect(await storage.getAlarm()).toBe(null)
  })
  await phone.signIn('somebody')
  const [first] = await phone.read(number)
  expect(first!.previous).toBe(0)
  expect(await runInDurableObject(person, (_, { storage }) => storage.getAlarm())).toBe(Date.now() + 30 * DAY)
})
