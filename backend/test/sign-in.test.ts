import { listDurableObjectIds } from 'cloudflare:test'
import { env } from 'cloudflare:workers'
import { generateKeyPair } from 'jose'
import { expect, it, vi } from 'vitest'
import { call, Device, ok, personOf, refused } from './device'
import { idToken, outside, people } from './fakes'

const phone = new Device()
await phone.newKey()
const login = (token: string, change = {}) =>
  call('POST', '/auth/google', { idToken: token, deviceId: phone.id, publicKey: phone.publicKey, ...change })

it('answers 503 while Google cannot be reached', async () => {
  const token = await idToken('thisguy')
  const outage = vi.spyOn(globalThis, 'fetch').mockResolvedValue(new Response('', { status: 500 }))
  await refused(await login(token), 503, 'unavailable')
  outage.mockRejectedValue(new TypeError('no network'))
  await refused(await login(token), 503, 'unavailable')
  outage.mockRestore()
  expect(globalThis.fetch).toBe(outside)
})

it('refuses an ID token that is not from Google, not for us or over', async () => {
  const now = Math.floor(Date.now() / 1000)
  const tokens = {
    signature: await idToken('thisguy', {}, (await generateKeyPair('RS256')).privateKey),
    issuer: await idToken('thisguy', { iss: 'https://example.com' }),
    audience: await idToken('thisguy', { aud: 'other.apps.googleusercontent.com' }),
    expired: await idToken('thisguy', { exp: now - 1 }),
    endless: await idToken('thisguy', { exp: undefined }),
    unsigned: `${btoa('{"alg":"none"}')}.${btoa('{"sub":"thisguy"}')}.`.replaceAll('=', ''),
    nonsense: 'abc',
  }
  for (const token of Object.values(tokens)) await refused(await login(token), 401, 'unauthorized')
})

it('does not let in who is not on the list, and makes no object for them', async () => {
  await refused(await login(await idToken('stranger')), 403, 'not_allowed')
  expect(await listDurableObjectIds(env.PEOPLE)).toEqual([])
})

it('refuses what the contract does not allow', async () => {
  const token = await idToken('thisguy')
  await refused(await login(token, { deviceId: 'phone' }), 400, 'invalid_request')
  await refused(await login(token, { publicKey: undefined }), 400, 'invalid_request')
  await refused(await login(token, { publicKey: btoa('short') }), 400, 'invalid_request')
  await refused(await login(token, { publicKey: new Uint8Array(1216).fill(255).toBase64() }), 400, 'invalid_request')
  await refused(await call('POST', '/auth/google', '{"idToken": secret'), 400, 'invalid_request')
  await refused(await call('POST', '/auth/google', '[]'), 400, 'invalid_request')
  await refused(await call('POST', '/auth/google', JSON.stringify({ idToken: 'x'.repeat(65_536) })), 413, 'too_large')
})

it('accepts both names of Google and gives out token number 1', async () => {
  const { token } = await ok<{ token: string }>(await login(await idToken('thisguy', { iss: 'accounts.google.com' })))
  expect(token).toMatch(/^[0-9a-f]{64}\.1\.[A-Za-z0-9_-]{43}$/)
  expect(token.split('.')[0]).toBe(personOf('thisguy').id.toString())
})

it('knows a device again: the old token ends, the queue stays', async () => {
  const device = await Device.signIn('thisguy')
  await device.markRead('one')
  const before = await device.read()
  const old = device.token
  await device.signIn('thisguy')
  await refused(await device.request('POST', '/queue', { after: 0, publicKey: device.publicKey }, old), 401, 'unauthorized')
  expect(await device.read()).toEqual(before)
})

it('knows nobody without a token', async () => {
  const device = await Device.signIn('thisguy')
  const [person, , secret] = device.token.split('.')
  for (const token of [
    undefined, 'nonsense', `${'0'.repeat(64)}.1.${secret}`, `${person}.2.${secret}`, `${person}.1.${'A'.repeat(43)}`, `${person}.1.`,
    `${personOf('somebody').id}.1.${secret}`,
  ]) {
    await refused(await call('POST', '/queue', { after: 0, publicKey: device.publicKey }, token), 401, 'unauthorized')
  }
  await refused(await device.request('GET', '/nothing'), 404, 'not_found')
})

it('shuts out somebody taken off the list with the next request', async () => {
  const device = await Device.signIn('somebody')
  people.delete('somebody')
  await refused(await device.request('POST', '/queue', { after: 0, publicKey: device.publicKey }), 401, 'unauthorized')
  await refused(await device.request('POST', '/auth/renew', { nextToken: device.token }), 401, 'unauthorized')
  people.add('somebody')
  await device.read()
})

it('keeps people apart', async () => {
  const mine = await Device.signIn('thisguy')
  const other = await Device.signIn('somebody')
  await mine.markRead('only-mine')
  expect((await other.items()).map(item => item.type)).toEqual(['lines'])
  expect((await other.request('POST', '/queue/adopt', { deviceIds: [mine.id] })).status).toBe(204)
  expect((await other.items()).map(item => item.type)).toEqual(['lines'])
})
