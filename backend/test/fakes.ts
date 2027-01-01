import { env } from 'cloudflare:workers'
import { exportJWK, generateKeyPair, SignJWT, type JWTPayload } from 'jose'
import { mediaServer, SFU } from './sfu'

/** What the backend talks to: Google, its messaging, and Cloudflare's media server. */

export const CERTIFICATES = 'https://www.googleapis.com/oauth2/v3/certs'

let made: ReturnType<typeof generateKeyPair> | undefined
const keys = () => made ??= generateKeyPair('RS256')

/** Everybody is at example.com, but a stranger has a private account. */
export async function idToken(sub: string, claims: JWTPayload = {}, key?: CryptoKey): Promise<string> {
  const now = Math.floor(Date.now() / 1000)
  return new SignJWT({ iss: 'https://accounts.google.com', aud: env.GOOGLE_CLIENT_ID, email: `${sub}@example.com`, hd: sub === 'stranger' ? undefined : 'example.com', iat: now, exp: now + 3600, ...claims, sub })
    .setProtectedHeader({ alg: 'RS256', kid: 'test' })
    .sign(key ?? (await keys()).privateKey)
}

export async function outside(input: RequestInfo | URL, init?: RequestInit): Promise<Response> {
  if (String(input).startsWith(SFU)) return mediaServer(String(input), init!)
  if (String(input) !== CERTIFICATES) throw new Error(`Unexpected request to ${input}`)
  return Response.json({ keys: [{ ...await exportJWK((await keys()).publicKey), alg: 'RS256', kid: 'test', use: 'sig' }] })
}

export interface Push { fid: string; data: Record<string, string>; android: { priority: string; ttl: string } }

export const fcm = {
  pushes: [] as Push[],
  /** What the next requests are answered with instead of 200. */
  failures: [] as (() => Response)[],
  async fetch(url: string, init: RequestInit): Promise<Response> {
    if (url !== `https://fcm.googleapis.com/v1/projects/${env.FIREBASE_PROJECT}/messages:send`) throw new Error(`Unexpected request to ${url}`)
    const failure = fcm.failures.shift()
    if (failure) return failure()
    fcm.pushes.push(JSON.parse(init.body as string).message)
    return Response.json({ name: 'projects/example/messages/1' })
  },
}
