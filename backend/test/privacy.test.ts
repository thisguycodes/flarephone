import { runInDurableObject } from 'cloudflare:test'
import { expect, it, vi } from 'vitest'
import type { Person } from '../src/person'
import { Device, personOf, refused } from './device'

it('stores nothing readable and logs nothing', async () => {
  const logs = (['log', 'info', 'warn', 'error', 'debug'] as const).map(level => vi.spyOn(console, level))
  const wait = vi.spyOn(scheduler, 'wait').mockResolvedValue(undefined)
  const phone = await Device.signIn('thisguy', 'fid')
  await Device.signIn('thisguy')
  await phone.text('a very private text')
  await phone.text('another one', { to: ['+12025550104', '24273'] })
  await phone.markRead('read-message')
  const callId = crypto.randomUUID()
  const place = { lineId: 'line-1', to: '+12025550123', sdpOffer: 'v=0 offer of the app' }
  expect((await phone.request('PUT', `/calls/${callId}`, place)).status).toBe(200)
  await vi.waitFor(async () => expect((await phone.request('POST', `/calls/${callId}/media/answer`, { sdpAnswer: 'v=0 answer of the app' })).status).toBe(204))
  await runInDurableObject(personOf('thisguy'), ({ calls }: Person) => calls.incoming('line-2', '+12025550122'))
  await vi.waitFor(async () => expect((await phone.items()).length).toBe(9), 3_000)
  await refused(await phone.request('PUT', `/messages/${crypto.randomUUID()}`, '{"text": "a very private text", oops'), 400, 'invalid_request')

  const stored = await runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) => {
    const tables = sql.exec<{ name: string }>("SELECT name FROM sqlite_schema WHERE type = 'table' AND name NOT LIKE '\\_cf%' ESCAPE '\\'").toArray()
    const latin = new TextDecoder('latin1')
    return Object.fromEntries(tables.map(({ name }) => [name, sql.exec(`SELECT * FROM ${name}`).toArray()
      .flatMap(row => Object.values(row)).map(value => value instanceof ArrayBuffer ? latin.decode(value) : String(value)).join('\n')]))
  })
  expect(Object.keys(stored).sort()).toEqual(['call', 'device', 'entry', 'message'])
  expect(stored.call).toMatch(/connected[^]*ringing/)
  const contents = await runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) =>
    sql.exec('SELECT 1 FROM entry WHERE content IS NOT NULL').toArray().length)
  expect(contents).toBe(6)
  expect(stored.entry!.length).toBeGreaterThan(10_000)
  const all = Object.values(stored).join('\n')
  for (const secret of ['private', 'another', 'You said', '2025550', 'Personal', 'read-message', 'thisguy', 'example.com', 'inbound', 'of the app', phone.token]) {
    expect(all.includes(secret), secret).toBe(false)
  }
  for (const log of logs) expect(log).not.toHaveBeenCalled()
  wait.mockRestore()
})
