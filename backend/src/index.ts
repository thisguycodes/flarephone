import { createRemoteJWKSet, errors, jwtVerify, type JWTVerifyGetKey } from 'jose'
import { answer, Failure, readJson, text, unauthorized, UUID } from './api'

export { Person } from './person'

export default {
  fetch: (request, env) => answer(async () => {
    const path = new URL(request.url).pathname
    if (request.method === 'POST' && path === '/v1/auth/google') return login(request, env)
    const personKey = request.headers.get('Authorization')?.match(/^Bearer ([0-9a-f]{64})\./)?.[1]
    // Nobody else gets as far as an object, and somebody taken off the list is out with the next request.
    const person = allowed(env).map(sub => env.PEOPLE.idFromName(sub)).find(id => id.toString() === personKey)
    if (!person) throw unauthorized()
    return env.PEOPLE.get(person).fetch(request)
  }),
} satisfies ExportedHandler<Env>

const allowed = (env: Env) => env.ALLOWED_GOOGLE_IDS.split(/\s+/).filter(Boolean)

async function login(request: Request, env: Env): Promise<Response> {
  const body = await readJson(request)
  const idToken = text(body, 'idToken')
  const deviceId = text(body, 'deviceId', UUID)
  const publicKey = text(body, 'publicKey')
  const sub = await userOf(idToken, env.GOOGLE_CLIENT_ID)
  if (!allowed(env).includes(sub)) throw new Failure(403, 'not_allowed', 'This Google account may not use the service.')
  return env.PEOPLE.getByName(sub).signIn(deviceId, publicKey)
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

async function userOf(idToken: string, audience: string): Promise<string> {
  try {
    const { payload } = await jwtVerify<{ sub: string }>(idToken, googleKey, {
      algorithms: ['RS256'],
      issuer: ['https://accounts.google.com', 'accounts.google.com'],
      audience,
      requiredClaims: ['sub', 'exp'],
    })
    return payload.sub
  } catch (e) {
    if (e instanceof errors.JOSEError) throw new Failure(401, 'unauthorized', 'The ID token is not valid.')
    throw e
  }
}
