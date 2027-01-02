import { createRemoteJWKSet, errors, jwtVerify, type JWTVerifyGetKey } from 'jose'
import { answer, Failure, optional, readJson, text, unauthorized, UUID } from './api'

export { Person } from './person'

export default {
  fetch: (request, env) => answer(async () => {
    const path = new URL(request.url).pathname
    if (request.method === 'POST' && path === '/v1/auth/google') return login(request, env)
    const personKey = request.headers.get('Authorization')?.match(/^Bearer ([0-9a-f]{64})\./)?.[1]
    if (!personKey) throw unauthorized()
    return env.PEOPLE.get(personOf(personKey, env)).fetch(request)
  }),
} satisfies ExportedHandler<Env>

/** An invented key gets no object: Cloudflare knows the ids it has made. */
function personOf(key: string, env: Env): DurableObjectId {
  try {
    return env.PEOPLE.idFromString(key)
  } catch {
    throw unauthorized()
  }
}

async function login(request: Request, env: Env): Promise<Response> {
  const body = await readJson(request)
  const idToken = text(body, 'idToken')
  const deviceId = text(body, 'deviceId', UUID)
  const publicKey = text(body, 'publicKey')
  const contentKey = optional(body, 'contentKey')
  const { sub, hd } = await userOf(idToken, env.GOOGLE_CLIENT_ID)
  // `hd` is there only if the organization that owns the domain manages the account. An address proves nothing.
  if (!hd || !env.ALLOWED_DOMAINS.split(/\s+/).includes(hd)) throw new Failure(403, 'not_allowed', 'This Google account may not use the service.')
  return env.PEOPLE.getByName(sub).signIn(deviceId, publicKey, contentKey)
}

const certificates = createRemoteJWKSet(new URL('https://www.googleapis.com/oauth2/v3/certs'))

const googleKey: JWTVerifyGetKey = async (header, token) => {
  try {
    return await certificates(header, token)
  } catch (e) {
    if (e instanceof errors.JWKSNoMatchingKey) throw e
    throw new Failure(503, 'unavailable', 'Google could not be reached.')
  }
}

async function userOf(idToken: string, audience: string): Promise<{ sub: string; hd?: string }> {
  try {
    const { payload } = await jwtVerify<{ sub: string; hd?: string }>(idToken, googleKey, {
      algorithms: ['RS256'],
      issuer: ['https://accounts.google.com', 'accounts.google.com'],
      audience,
      requiredClaims: ['sub', 'exp'],
    })
    return payload
  } catch (e) {
    if (e instanceof errors.JOSEError) throw new Failure(401, 'unauthorized', 'The ID token is not valid.')
    throw e
  }
}
