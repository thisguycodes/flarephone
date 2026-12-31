import { AEAD_AES_256_GCM, CipherSuite, KDF_HKDF_SHA256, KEM_MLKEM768_X25519 } from 'hpke'

export const suite = new CipherSuite(KEM_MLKEM768_X25519, KDF_HKDF_SHA256, AEAD_AES_256_GCM)

export interface Sealed { keyId: string; bytes: Uint8Array }

/** `x-sealing` in docs/backend-api.yaml. */
export async function sealEntry(publicKey: string, item: object): Promise<Sealed> {
  const raw = Uint8Array.fromBase64(publicKey)
  const utf8 = new TextEncoder()
  const { encapsulatedSecret, ciphertext } =
    await suite.Seal(await suite.DeserializePublicKey(raw), utf8.encode(JSON.stringify(item)), { info: utf8.encode('flarephone/entry/1') })
  const bytes = new Uint8Array(encapsulatedSecret.length + ciphertext.length)
  bytes.set(encapsulatedSecret)
  bytes.set(ciphertext, encapsulatedSecret.length)
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', raw))
  return { keyId: hash.subarray(0, 8).toHex(), bytes }
}
