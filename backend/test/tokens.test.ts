import { evictDurableObject, runInDurableObject } from 'cloudflare:test'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { Device, personOf, refused } from './device'
import { fcm } from './fakes'

// The rows of the table at `login` in docs/backend-api.yaml. Every step runs once in the same object and once in
// one that was restarted before it.

const MINUTE = 60_000
const HOUR = 60 * MINUTE
const DAY = 24 * HOUR

beforeEach(() => { vi.useFakeTimers({ toFake: ['Date'], now: Date.now() }) })
afterEach(() => { vi.useRealTimers() })

const later = (ms: number) => vi.setSystemTime(Date.now() + ms)

const after = (token: string, random = crypto.getRandomValues(new Uint8Array(32))) => {
  const [person, number] = token.split('.')
  return `${person}.${Number(number) + 1}.${random.toBase64({ alphabet: 'base64url', omitPadding: true })}`
}

describe.each([['in one go', false], ['with a restart before every step', true]])('%s', (_, restart) => {
  let phone: Device
  let first: string

  const step = async () => {
    if (restart) await evictDurableObject(personOf('thisguy'))
  }
  const renew = async (from: string, to: string) => {
    await step()
    return phone.request('POST', '/auth/renew', { nextToken: to }, from)
  }
  const renewed = async (from: string, to: string) => expect((await renew(from, to)).status).toBe(204)
  const use = async (token: string) => {
    await step()
    return phone.request('POST', '/queue', { after: 0, publicKey: phone.publicKey }, token)
  }
  const accepted = async (token: string) => {
    const response = await use(token)
    expect(response.status).toBe(200)
    return (await response.json() as { renew: boolean }).renew
  }
  const ended = async (token: string) => refused(await use(token), 401, 'unauthorized')

  beforeEach(async () => {
    phone = await Device.signIn('thisguy')
    first = phone.token
  })

  it('accepts the current token for 30 days from its issue, however much it is used', async () => {
    expect(await accepted(first)).toBe(false)
    later(DAY)
    expect(await accepted(first)).toBe(false)
    later(1)
    expect(await accepted(first)).toBe(true)
    later(29 * DAY - 2)
    expect(await accepted(first)).toBe(true)
    later(1)
    await ended(first)
    await refused(await renew(first, after(first)), 401, 'unauthorized')
  })

  it('accepts the previous token for one hour while the new one is not used', async () => {
    const second = after(first)
    await renewed(first, second)
    expect(await accepted(first)).toBe(true)
    later(HOUR - 1)
    expect(await accepted(first)).toBe(true)
    later(1)
    await ended(first)
    expect(await accepted(second)).toBe(false)
  })

  it('ends the previous token with the first use of the new one', async () => {
    const second = after(first)
    await renewed(first, second)
    await accepted(second)
    await ended(first)
    await accepted(second)
  })

  it('never lets the previous token outlive its own 30 days', async () => {
    later(30 * DAY - MINUTE)
    const second = after(first)
    await renewed(first, second)
    expect(await accepted(first)).toBe(true)
    later(MINUTE)
    await ended(first)
    await accepted(second)
  })

  it('answers the same renewal again without starting the hour again', async () => {
    const second = after(first)
    await renewed(first, second)
    later(HOUR - 1)
    await renewed(first, second)
    await accepted(first)
    later(1)
    await ended(first)
    await renewed(first, second)
    await ended(first)
    await accepted(second)
    await renewed(first, second)
    await accepted(second)
  })

  it('replaces a successor that was never used, and the end of the previous token stays', async () => {
    const lost = after(first)
    const second = after(first)
    await renewed(first, lost)
    later(HOUR - 1)
    await renewed(first, second)
    await ended(lost)
    await accepted(first)
    later(1)
    await ended(first)
    await accepted(second)
  })

  it.each([
    ['by the hour', () => { later(HOUR) }],
    ['by the use of the new one', (second: string) => accepted(second)],
  ])('ends everything when a previous token that ended %s is to be renewed to something new', async (_, end) => {
    const second = after(first)
    await renewed(first, second)
    await end(second)
    await refused(await renew(first, after(first)), 401, 'unauthorized')
    await ended(second)
    await refused(await renew(second, after(second)), 401, 'unauthorized')
    await phone.signIn('thisguy')
    await accepted(phone.token)
  })

  it('knows only the last two tokens', async () => {
    const second = after(first)
    const third = after(second)
    await renewed(first, second)
    await renewed(second, third)
    await ended(first)
    await refused(await renew(first, second), 401, 'unauthorized')
    expect(await accepted(second)).toBe(true)
    await accepted(third)
  })

  it('refuses what is not the next token, and changes nothing', async () => {
    const second = after(first)
    const [person, , random] = second.split('.')
    for (const wrong of ['nonsense', first, after(second), `${personOf('somebody').id}.2.${random}`, `${person}.02.${random}`, `${person}.2.short`]) {
      await refused(await renew(first, wrong), 400, 'invalid_request')
    }
    expect(await accepted(first)).toBe(false)
    await refused(await renew(after(first), after(after(first))), 401, 'unauthorized')
  })

  it('forgets the device at logout, with its queue and push address', async () => {
    await phone.read(0, 'fid-logout')
    await step()
    expect((await phone.request('POST', '/auth/logout')).status).toBe(204)
    await ended(first)
    await refused(await renew(first, after(first)), 401, 'unauthorized')
    fcm.pushes.length = 0
    const other = await Device.signIn('thisguy')
    await other.markRead('meanwhile')
    expect(fcm.pushes).toEqual([])
    await runInDurableObject(personOf('thisguy'), (_, { storage: { sql } }) => {
      expect(sql.exec('SELECT device FROM entry WHERE device = ?1 UNION SELECT id FROM device WHERE id = ?1', phone.id).toArray()).toEqual([])
    })
    await phone.signIn('thisguy')
    expect((await phone.items()).map(item => item.type)).toEqual(['lines'])
  })
})
