import { env, exports } from 'cloudflare:workers'
import { expect } from 'vitest'
import type { Message, MessageContent, QueueEntry, QueueItem, QueuePage, Receipt } from '../src/api'
import { suite } from '../src/seal'
import { fcm, idToken } from './fakes'

export const personOf = (sub: string) => env.PEOPLE.getByName(sub)

/** What the app does, for one signed-in installation. */
export class Device {
  readonly id = crypto.randomUUID()
  token = ''
  publicKey = ''
  /** Undefined: a version of the app before it. */
  contentKey?: string
  private privateKeys: CryptoKey[] = []

  static async signIn(sub: string, fid?: string): Promise<Device> {
    const device = new Device()
    await device.newKeys()
    await device.signIn(sub)
    if (fid) await device.read(0, fid)
    return device
  }

  async newKeys() {
    this.publicKey = await this.newKey()
    this.contentKey = await this.newKey()
  }

  private async newKey() {
    const pair = await suite.GenerateKeyPair(true)
    this.privateKeys.push(pair.privateKey as CryptoKey)
    return (await suite.SerializePublicKey(pair.publicKey)).toBase64()
  }

  private get keys() {
    return { publicKey: this.publicKey, contentKey: this.contentKey }
  }

  async signIn(sub: string) {
    const response = await call('POST', '/auth/google', { idToken: await idToken(sub), deviceId: this.id, ...this.keys })
    this.token = (await ok<{ token: string }>(response)).token
  }

  request(method: string, path: string, body?: unknown, token = this.token) {
    return call(method, path, body, token)
  }

  async page(after = 0, installationId?: string): Promise<QueuePage> {
    return ok(await this.request('POST', '/queue', { after, ...this.keys, installationId }))
  }

  async read(after = 0, installationId?: string): Promise<QueueEntry[]> {
    return (await this.page(after, installationId)).entries
  }

  async items(after = 0): Promise<QueueItem[]> {
    return Promise.all((await this.read(after)).map(entry => this.open(entry)))
  }

  async confirm(number: number): Promise<boolean> {
    return (await ok<{ rotate: boolean }>(await this.request('POST', '/queue/confirm', { number, ...this.keys }))).rotate
  }

  async markRead(...messageIds: string[]): Promise<QueueEntry> {
    return (await ok<Receipt>(await this.request('POST', '/messages/read', { messageIds }))).entry!
  }

  async text(text: string, { id = crypto.randomUUID() as string, to = ['+12025550123'], attempt = 1 } = {}): Promise<Receipt> {
    return ok(await this.request('PUT', `/messages/${id}`, { lineId: 'line-1', to, text, attempt }))
  }

  /** With the text back in its place. */
  async open({ payload, content }: Pick<QueueEntry, 'payload' | 'content'>): Promise<QueueItem> {
    const item = await this.unseal<QueueItem>(payload, 'entry')
    if (item.type !== 'message' || !content) return item
    const { text } = await this.unseal<MessageContent>(content, 'content', item.message.id)
    return { ...item, message: { ...item.message, text } }
  }

  private async unseal<T>(base64: string, purpose: string, aad = ''): Promise<T> {
    const sealed = Uint8Array.fromBase64(base64)
    for (const key of this.privateKeys) {
      try {
        const context = { info: new TextEncoder().encode(`flarephone/${purpose}/1`), aad: new TextEncoder().encode(aad) }
        return JSON.parse(new TextDecoder().decode(await suite.Open(key, sealed.slice(0, 1120), sealed.slice(1120), context)))
      } catch {
        // Sealed for another key.
      }
    }
    throw new Error('No key opens this')
  }
}

export function call(method: string, path: string, body?: unknown, token?: string): Promise<Response> {
  return exports.default.fetch(`https://api.flarephone.app/v1${path}`, {
    method,
    headers: token ? { Authorization: `Bearer ${token}` } : {},
    body: body === undefined ? undefined : typeof body === 'string' ? body : JSON.stringify(body),
  })
}

export async function ok<T>(response: Response): Promise<T> {
  const body = await response.text()
  expect(response.status, body).toBe(200)
  return JSON.parse(body) as T
}

export async function refused(response: Response, status: number, code: string) {
  expect({ status: response.status, body: await response.json() }).toEqual({ status, body: { code, message: expect.any(String) } })
}

export const messageOf = (item: QueueItem): Message => {
  if (item.type !== 'message') throw new Error(item.type)
  return item.message
}

export const pushesTo = (fid: string) => fcm.pushes.filter(push => push.fid === fid)
