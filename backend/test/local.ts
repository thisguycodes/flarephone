import worker, { Person as RealPerson } from '../src/index'
import { fcm, idToken, outside, people } from './fakes'
import { SECRET } from './sfu'

// The whole backend with an invented Google and media server: for the tests, and with `npm run dev` for an app on this computer.
//   GET /test/id-token   an ID token for /v1/auth/google (?sub=thisguy)
//   GET /test/pushes     the pushes since the last time

globalThis.fetch = outside

const withFakes = (env: Env): Env =>
  ({ ...env, ALLOWED_GOOGLE_IDS: [...people].join(' '), SFU_SECRET: SECRET, GOOGLE: fcm as unknown as Env['GOOGLE'] })

export class Person extends RealPerson {
  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, withFakes(env))
  }
}

export default {
  async fetch(request, env) {
    const { pathname, searchParams } = new URL(request.url)
    if (pathname === '/test/id-token') return new Response(await idToken(searchParams.get('sub') ?? 'thisguy'))
    if (pathname === '/test/pushes') return Response.json(fcm.pushes.splice(0))
    return worker.fetch(request, withFakes(env))
  },
} satisfies ExportedHandler<Env>
