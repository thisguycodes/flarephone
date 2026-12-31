import { expect, it } from 'vitest'
import vector from '../../docs/sealing-vector.json'
import { sealEntry, suite } from '../src/seal'

const bytes = (base64: string) => Uint8Array.fromBase64(base64)
const key = () => suite.DeserializePrivateKey(bytes(vector.privateKey), false)

async function open(sealed: Uint8Array<ArrayBuffer>, info: string, aad: string, privateKey?: Awaited<ReturnType<typeof key>>) {
  const utf8 = new TextEncoder()
  const context = { info: utf8.encode(info), aad: utf8.encode(aad) }
  return new Uint8Array(await suite.Open(privateKey ?? await key(), sealed.slice(0, 1120), sealed.slice(1120), context)).toBase64()
}

for (const kind of ['entry', 'file'] as const) {
  const { info, aad, plaintext, sealed } = vector[kind]

  it(`opens the shared example: ${kind}`, async () => {
    expect(await open(bytes(sealed), info, aad)).toBe(plaintext)
  })

  it(`refuses another key, purpose or place and damaged bytes: ${kind}`, async () => {
    const other = (await suite.GenerateKeyPair(false)).privateKey
    await expect(open(bytes(sealed), info, aad, other)).rejects.toThrow()
    await expect(open(bytes(sealed), 'flarephone/other/1', aad)).rejects.toThrow()
    await expect(open(bytes(sealed), info, `${aad}1`)).rejects.toThrow()
    for (const position of [0, 1_100, 1_120, bytes(sealed).length - 1]) {
      const damaged = bytes(sealed)
      damaged[position]! ^= 1
      await expect(open(damaged, info, aad)).rejects.toThrow()
    }
  })
}

it('seals like the shared example', async () => {
  const { info, aad, plaintext, sealed } = vector.entry
  const own = await sealEntry(vector.publicKey, JSON.parse(new TextDecoder().decode(bytes(plaintext))))
  expect(own.keyId).toBe(vector.keyId)
  expect(own.bytes.length).toBe(bytes(sealed).length)
  expect(await open(own.bytes as Uint8Array<ArrayBuffer>, info, aad)).toBe(plaintext)
})
