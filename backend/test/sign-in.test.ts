import { listDurableObjectIds, runInDurableObject } from 'cloudflare:test'
import { env } from 'cloudflare:workers'
import { generateKeyPair } from 'jose'
import { expect, it, vi } from 'vitest'
import { call, Device, ok, personOf, refused } from './device'
import { idToken, outside } from './fakes'

const phone = new Device()
await phone.newKeys()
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

it('does not let in anybody else, whatever their address says, and makes no object for them', async () => {
  for (const hd of [undefined, '', 'example.net', 'sub.example.com', 'example.com example.org']) {
    await refused(await login(await idToken('stranger', { hd, email: 'stranger@example.com' })), 403, 'not_allowed')
  }
  expect(await listDurableObjectIds(env.PEOPLE)).toEqual([])
})

it('lets in every domain on the list', async () => {
  for (const hd of ['example.com', 'example.org']) await ok(await login(await idToken(`at-${hd}`, { hd })))
})

it('refuses what the contract does not allow', async () => {
  const token = await idToken('thisguy')
  await refused(await login(token, { deviceId: 'phone' }), 400, 'invalid_request')
  await refused(await login(token, { publicKey: undefined }), 400, 'invalid_request')
  await refused(await login(token, { publicKey: btoa('short') }), 400, 'invalid_request')
  await refused(await login(token, { contentKey: btoa('short') }), 400, 'invalid_request')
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

it('tells whether another device is signed in', async () => {
  const signIn = async (deviceId: string, sub = 'two-phones') =>
    (await ok<{ otherDevices: boolean }>(await login(await idToken(sub), { deviceId }))).otherDevices
  expect(await signIn(phone.id)).toBe(false)
  expect(await signIn(phone.id)).toBe(false)
  expect(await signIn(crypto.randomUUID(), 'somebody')).toBe(false)

  const other = await Device.signIn('two-phones')
  expect(await signIn(phone.id)).toBe(true)
  await other.request('POST', '/auth/logout')
  expect(await signIn(phone.id)).toBe(false)

  // A device whose token has run out.
  await Device.signIn('two-phones')
  await runInDurableObject(personOf('two-phones'), (_, { storage: { sql } }) => {
    sql.exec('UPDATE device SET token_end = ? WHERE id <> ?', Date.now(), phone.id)
  })
  expect(await signIn(phone.id)).toBe(false)
})

it('tells the keys of the other signed-in devices of the same person', async () => {
  const [one, two, somebody] = [await Device.signIn('with-keys'), await Device.signIn('with-keys'), await Device.signIn('with-one-phone')]
  const keys = async (device: Device) => (await ok<{ publicKeys: string[] }>(await device.request('GET', '/keys'))).publicKeys
  expect(await keys(one)).toEqual([two.contentKey])
  expect(await keys(somebody)).toEqual([])

  await two.newKeys()
  await two.read()
  expect(await keys(one)).toEqual([two.contentKey])
  expect(await keys(two)).toEqual([one.contentKey])
  // One with the app as it was before.
  await runInDurableObject(personOf('with-keys'), (_, { storage: { sql } }) => {
    sql.exec('UPDATE device SET content_key = NULL WHERE id = ?', two.id)
  })
  expect(await keys(one)).toEqual([two.publicKey])
  await refused(await call('GET', '/keys'), 401, 'unauthorized')

  await two.request('POST', '/auth/logout')
  expect(await keys(one)).toEqual([])
  // A device whose token has run out.
  const three = await Device.signIn('with-keys')
  await runInDurableObject(personOf('with-keys'), (_, { storage: { sql } }) => {
    sql.exec('UPDATE device SET token_end = ? WHERE id = ?', Date.now(), three.id)
  })
  expect(await keys(one)).toEqual([])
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

it('keeps people apart', async () => {
  const mine = await Device.signIn('thisguy')
  const other = await Device.signIn('somebody')
  await mine.markRead('only-mine')
  expect((await other.items()).map(item => item.type)).toEqual(['lines'])
})
