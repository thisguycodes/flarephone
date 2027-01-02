// The types of docs/backend-api.yaml, named like its schemas, and the checks of what comes in.

export interface QueueEntry { number: number; previous: number; keyId: string; payload: string; contentKeyId?: string; content?: string }
export interface QueuePage { entries: QueueEntry[]; more: boolean; renew: boolean }
export interface ConfirmReply { rotate: boolean }
export interface Receipt { entry?: QueueEntry }

export interface Line { id: string; number: string; countryIso: string; label: string }

export type MessageStatus = 'sent' | 'delivered' | 'failed' | 'received'
export interface Message {
  id: string
  lineId: string
  direction: 'inbound' | 'outbound'
  from: string
  participants: string[]
  /** In the payload only for a device without a content key; otherwise in `MessageContent`. */
  text?: string
  files: number
  status: MessageStatus
  attempt: number
  sentAt: number
}

export interface MessageContent { text?: string; files: { contentType: string; fileName?: string; key: string }[] }

export type CallEndReason = 'local_hangup' | 'remote_hangup' | 'caller_cancelled' | 'timeout' | 'declined' | 'busy' | 'failed' | 'unknown'

export type HangupReason = 'declined' | 'busy' | 'failed'
export type CallEvent =
  | { type: 'state'; state: 'ringing' | 'dialing' | 'connecting' | 'connected' }
  | { type: 'state'; state: 'ended'; endReason: CallEndReason | 'answered_elsewhere' }
  | { type: 'media_offer'; sdpOffer: string }

export type QueueItem =
  | { type: 'message'; message: Message }
  | { type: 'status'; messageId: string; attempt: number; status: MessageStatus }
  | { type: 'call_started'; callId: string; lineId: string; direction: 'inbound' | 'outbound'; remoteNumber: string; startedAt: number }
  | { type: 'call_ended'; callId: string; endReason: CallEndReason; answeredAt?: number; endedAt: number }
  | { type: 'read'; messageIds: string[] }
  | { type: 'lines'; lines: Line[] }

/** An answer other than 2xx: `ApiError`. */
export class Failure extends Error {
  constructor(readonly status: number, readonly code: string, message: string) {
    super(message)
  }
}

export const invalid = (what: string) => new Failure(400, 'invalid_request', `Not valid: ${what}.`)
export const unauthorized = () => new Failure(401, 'unauthorized', 'Not signed in.')
export const notSupported = (what: string) => new Failure(501, 'not_supported', `${what} are not available.`)

/** Answers a request with what [handle] returns, or with the failure it throws. */
export async function answer(handle: () => Promise<Response>): Promise<Response> {
  try {
    return await handle()
  } catch (e) {
    if (e instanceof Failure) return Response.json({ code: e.code, message: e.message }, { status: e.status })
    console.error(e)
    return Response.json({ code: 'internal', message: 'The server failed.' }, { status: 500 })
  }
}

const MAX_BODY = 64 * 1024

type Fields = Record<string, unknown>

/** The only place that parses a request: the error of `JSON.parse` can quote the content. */
export async function readJson(request: Request): Promise<Fields> {
  let text = ''
  const decoder = new TextDecoder()
  let size = 0
  for await (const chunk of request.body ?? []) {
    size += chunk.length
    if (size > MAX_BODY) throw new Failure(413, 'too_large', 'The request is too large.')
    text += decoder.decode(chunk, { stream: true })
  }
  let body: unknown
  try {
    body = JSON.parse(text)
  } catch {
    throw invalid('JSON')
  }
  if (typeof body !== 'object' || body === null || Array.isArray(body)) throw invalid('JSON')
  return body as Fields
}

export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/
export const ID = /^[A-Za-z0-9._~-]{1,64}$/
export const E164 = /^\+[1-9][0-9]{6,14}$/
export const PHONE_NUMBER = /^(\+[1-9][0-9]{6,14}|[0-9]{3,6})$/

export function text(body: Fields, name: string, pattern = /^[^]+$/): string {
  const value = body[name]
  if (typeof value !== 'string' || !pattern.test(value)) throw invalid(name)
  return value
}

/** Null if it was left out. */
export const optional = (body: Fields, name: string) => body[name] === undefined ? null : text(body, name)

export function whole(body: Fields, name: string, min: number): number {
  const value = body[name]
  if (!Number.isSafeInteger(value) || (value as number) < min) throw invalid(name)
  return value as number
}

/** Without duplicates. */
export function texts(body: Fields, name: string, pattern: RegExp, min = 0, max = Infinity): string[] {
  const value = body[name]
  if (!Array.isArray(value) || value.length < min || value.length > max) throw invalid(name)
  if (!value.every(each => typeof each === 'string' && pattern.test(each))) throw invalid(name)
  return [...new Set(value as string[])]
}
