import { AEAD_AES_256_GCM, CipherSuite, KDF_HKDF_SHA256, KEM_MLKEM768_X25519 } from 'hpke'
import type { MessageContent, QueueItem } from './api'

export const suite = new CipherSuite(KEM_MLKEM768_X25519, KDF_HKDF_SHA256, AEAD_AES_256_GCM)

export interface Sealed { keyId: string; bytes: Uint8Array }
export interface SealedItem { payload: Sealed; content?: Sealed }

/** What a device can open while it is locked, and apart from it the content of a message. */
export async function sealFor(device: { public_key: string; content_key: string | null }, item: QueueItem): Promise<SealedItem> {
  // A version of the app before the content key. Remove this, and make `contentKey` required, 30 days after every phone has
  // a newer one. In the app, `merge` has the other half.
  if (item.type !== 'message' || !device.content_key) return { payload: await seal(device.public_key, item, 'entry') }
  const { text, ...message } = item.message
  const [payload, content] = await Promise.all([
    seal(device.public_key, { type: 'message', message } satisfies QueueItem, 'entry'),
    seal(device.content_key, { text, files: [] } satisfies MessageContent, 'content', message.id),
  ])
  return { payload, content }
}

/** `x-sealing` in docs/backend-api.yaml. Opening it takes the same [aad]. */
export async function seal(publicKey: string, item: object, purpose: 'entry' | 'content', aad = ''): Promise<Sealed> {
  const raw = Uint8Array.fromBase64(publicKey)
  const utf8 = new TextEncoder()
  const { encapsulatedSecret, ciphertext } =
    await suite.Seal(await suite.DeserializePublicKey(raw), utf8.encode(JSON.stringify(item)),
      { info: utf8.encode(`flarephone/${purpose}/1`), aad: utf8.encode(aad) })
  const bytes = new Uint8Array(encapsulatedSecret.length + ciphertext.length)
  bytes.set(encapsulatedSecret)
  bytes.set(ciphertext, encapsulatedSecret.length)
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', raw))
  return { keyId: hash.subarray(0, 8).toHex(), bytes }
}
