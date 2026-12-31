import { Failure } from './api'

/** Sound at Cloudflare's media server (Realtime SFU): what one connection sends, for others to fetch. */
export interface Track { sessionId: string; trackName: string }

interface Item extends Partial<Track> { errorCode?: string }
interface Reply { errorCode?: string; sessionId?: string; sessionDescription?: { type: string; sdp: string }; tracks?: Item[] }

const API = 'https://rtc.live.cloudflare.com/v1/apps'
const TIMEOUT = 20_000

/** The sound has not arrived there yet. */
const NO_SOUND = ['not_found_track_error', 'empty_track_error']

/** Takes the microphone that the app offers. */
export async function publish(env: Env, sdpOffer: string): Promise<{ mic: Track; sdpAnswer: string }> {
  const sessionId = await newSession(env)
  const { tracks, sessionDescription } = await request(env, 'POST', `/${sessionId}/tracks/new`, {
    autoDiscover: true, sessionDescription: { type: 'offer', sdp: sdpOffer },
  })
  const [track] = tracks ?? []
  if (track?.errorCode || !track?.trackName || !sessionDescription) throw refused(track?.errorCode)
  return { mic: { sessionId, trackName: track.trackName }, sdpAnswer: sessionDescription.sdp }
}

/** Offers [track] to the app, as soon as there is sound. Null if it is not [wanted] any more. */
export async function pull(env: Env, track: Track, wanted: () => boolean): Promise<{ sessionId: string; sdpOffer: string } | null> {
  const sessionId = await newSession(env)
  while (wanted()) {
    const { tracks, sessionDescription } = await request(env, 'POST', `/${sessionId}/tracks/new`, { tracks: [{ location: 'remote', ...track }] })
    const error = tracks?.[0]?.errorCode
    if (!error && sessionDescription) return { sessionId, sdpOffer: sessionDescription.sdp }
    if (!error || !NO_SOUND.includes(error)) throw refused(error)
    await scheduler.wait(1_000)
  }
  return null
}

/** The app's answer to the offer of [pull]. Only once: a second one can be refused. */
export async function accept(env: Env, sessionId: string, sdpAnswer: string) {
  await request(env, 'PUT', `/${sessionId}/renegotiate`, { sessionDescription: { type: 'answer', sdp: sdpAnswer } })
}

async function newSession(env: Env): Promise<string> {
  const { sessionId } = await request(env, 'POST', '/new')
  if (!sessionId) throw refused()
  return sessionId
}

async function request(env: Env, method: string, path: string, body?: object): Promise<Reply> {
  let response: Response
  let reply: Reply
  try {
    response = await fetch(`${API}/${env.SFU_APP_ID}/sessions${path}`, {
      method,
      headers: { Authorization: `Bearer ${env.SFU_SECRET}`, ...(body && { 'Content-Type': 'application/json' }) },
      body: body && JSON.stringify(body),
      signal: AbortSignal.timeout(TIMEOUT),
    })
    reply = await response.json()
  } catch {
    throw refused('no answer')
  }
  if (!response.ok || reply.errorCode) throw refused(reply.errorCode ?? `${response.status}`)
  return reply
}

function refused(code = 'incomplete answer'): Failure {
  console.error('The media server refused a request:', code)
  return new Failure(503, 'unavailable', 'The media server did not take the call.')
}
