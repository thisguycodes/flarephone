import { Validator, type Schema } from '@cfworker/json-schema'
import { env } from 'cloudflare:workers'
import definition from './sfu-api.json'

/**
 * Cloudflare's media server, as far as the backend talks to it. Every request and every reply is checked against
 * Cloudflare's own definition of the API; the order of the steps is that of the documentation.
 */

export const SFU = `${definition.servers[0]!.url}/apps/${env.SFU_APP_ID}`
export const SECRET = 'sfu-secret'

interface Request { method: string; path: string; body?: { tracks?: Track[]; sessionDescription?: { type: string; sdp: string }; autoDiscover?: true } }
interface Track { location?: string; sessionId?: string; trackName?: string; errorCode?: string; errorDescription?: string; mid?: string }

export const sfu = {
  requests: [] as Request[],
  /** What was wrong with a request: the backend must never cause this. */
  complaints: [] as string[],
  /** Decides about each request before the media server does, by returning a reply or taking its time. */
  before: (_: Request): Response | undefined | Promise<Response | undefined | void> => undefined,
  /** Whether packets arrive from the microphones. */
  sound: (): true | 'not_found_track_error' | 'empty_track_error' => true,
  reset() {
    Object.assign(sfu, { requests: [], complaints: [], before: () => undefined, sound: () => true })
  },
  /** The requests until now, in short. */
  steps: () => sfu.requests.map(({ method, path, body }) =>
    `${method} ${path.replace(/[0-9a-f]{32}/, 'S')}${body?.autoDiscover ? ' publish' : body?.tracks ? ' pull' : ''}`),
}

const sessions = new Map<string, { tracks: Set<string>; offered: boolean }>()

export async function mediaServer(url: string, init: RequestInit): Promise<Response> {
  try {
    return await handle(url, init)
  } catch (e) {
    sfu.complaints.push(String(e))
    throw e
  }
}

async function handle(url: string, init: RequestInit): Promise<Response> {
  const path = url.slice(SFU.length)
  const [, id = ''] = path.match(/^\/sessions\/([0-9a-f]{32})\//) ?? []
  const template = `/apps/{appId}${id ? path.replace(id, '{sessionId}') : path}`
  const operation = operations[template]?.[init.method!.toLowerCase()]
  if (!operation) throw new Error(`No such operation: ${init.method} ${template}`)
  const headers = new Headers(init.headers)
  if (headers.get('Authorization') !== `Bearer ${SECRET}`) throw new Error('No secret')
  const text = init.body as string | undefined
  if (operation.requestBody) {
    if (headers.get('Content-Type') !== 'application/json') throw new Error('No media type')
    check(strict, operation.requestBody.content['application/json'].schema, JSON.parse(text!))
  } else if (text !== undefined) throw new Error('A body that the operation does not have')
  const request = { method: init.method!, path, ...(text && { body: JSON.parse(text) }) } as Request
  sfu.requests.push(request)

  const reply = await sfu.before(request) ?? answer(request, id)
  const response = operation.responses[reply.status] ?? definition.components.responses.RequestError
  check(definition, response.content['application/json'].schema, await reply.clone().json())
  return reply
}

function answer({ path, body }: Request, id: string): Response {
  if (path === '/sessions/new') {
    const sessionId = crypto.randomUUID().replaceAll('-', '')
    sessions.set(sessionId, { tracks: new Set(), offered: false })
    return Response.json({ sessionId }, { status: 201 })
  }
  const session = sessions.get(id)
  if (!session) return error(410, 'session_error')
  if (path.endsWith('/renegotiate')) {
    if (!session.offered || body!.sessionDescription!.type !== 'answer') return error(406, 'invalid_session_description')
    session.offered = false
    return Response.json({})
  }
  if (session.offered) return error(406, 'invalid_session_description')
  if (body!.autoDiscover) {
    if (body!.sessionDescription!.type !== 'offer') return error(406, 'invalid_session_description')
    const trackName = crypto.randomUUID()
    session.tracks.add(trackName)
    return Response.json({
      requiresImmediateRenegotiation: false, tracks: [{ trackName, mid: '0' }], sessionDescription: { type: 'answer', sdp: `answer for ${id}` },
    })
  }
  const [{ location, sessionId, trackName }] = body!.tracks as [Track]
  if (location !== 'remote') throw new Error('Not a track to fetch')
  const sound = sessions.get(sessionId!)?.tracks.has(trackName!) ? sfu.sound() : 'not_found_track_error'
  if (sound !== true) {
    return Response.json({ requiresImmediateRenegotiation: false, tracks: [{ sessionId, trackName, errorCode: sound, errorDescription: '' }] })
  }
  session.offered = true
  return Response.json({
    requiresImmediateRenegotiation: true, tracks: [{ sessionId, trackName, mid: '0' }], sessionDescription: { type: 'offer', sdp: `offer of ${id}` },
  })
}

export const error = (status: number, errorCode: string) => Response.json({ errorCode, errorDescription: 'No.' }, { status })

type Content = { content: { 'application/json': { schema: Schema } } }
const operations = definition.paths as unknown as
  Record<string, Record<string, { requestBody?: Content; responses: Record<string, Content | undefined> }>>

/** The definition ignores unknown properties, which could hide a misspelt one. */
const strict = structuredClone(definition)
for (const schema of Object.values(strict.components.schemas)) Object.assign(schema, { additionalProperties: false })

function check({ components }: { components: object }, schema: Schema, value: unknown) {
  const { valid, errors } = new Validator({ ...schema, components } as Schema, '4').validate(value)
  if (!valid) throw new Error(JSON.stringify(errors))
}
