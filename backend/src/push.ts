import type { QueueEntry, QueueItem } from './api'

/** What FCM accepts as data of one message, keys and values together. */
const MAX_DATA = 4096
const RETRIES = 2

/** `x-fcm-messages` in docs/backend-api.yaml: the whole entry if it fits, otherwise only its numbers. */
export function pushData(deviceId: string, { number, previous, keyId, payload, contentKeyId, content }: QueueEntry): Record<string, string> {
  const numbers = { deviceId, number: `${number}`, previous: `${previous}` }
  const whole = { ...numbers, keyId, entry: payload, ...contentKeyId && content && { contentKeyId, content } }
  return Object.entries(whole).flat().join('').length <= MAX_DATA ? whole : numbers
}

/** The `android` block of an FCM message. A device without a token cannot take a call. */
export function urgency(item: QueueItem, signedIn: boolean): { priority: 'HIGH' | 'NORMAL'; ttl: string } {
  if (item.type === 'call_started' && item.direction === 'inbound' && signedIn) return { priority: 'HIGH', ttl: '0s' }
  const received = item.type === 'message' && item.message.direction === 'inbound'
  return { priority: received ? 'HIGH' : 'NORMAL', ttl: '604800s' }
}

/**
 * Gives up after a while, or when the push is not [wanted] any more: the queue has everything. Returns false if [fid]
 * is no longer registered.
 */
export async function send(env: Env, fid: string, data: Record<string, string>, android: object, wanted: () => boolean): Promise<boolean> {
  for (let retry = 0; ; retry++) {
    const status = await post(env, { fid, data, android })
    if (status === 'unregistered') return false
    if (status === 200) return true
    console.warn('FCM refused a push', status)
    if (retry === RETRIES || (status < 500 && status !== 429)) return true
    await scheduler.wait(10_000)
    if (!wanted()) return true
  }
}

async function post(env: Env, message: object): Promise<number | 'unregistered'> {
  try {
    const response = await env.GOOGLE.fetch(`https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT}/messages:send`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ message }),
    })
    const reply = await response.text()
    return !response.ok && reply.includes('"UNREGISTERED"') ? 'unregistered' : response.status
  } catch {
    // The binding throws if it gets no access token.
    return 503
  }
}
