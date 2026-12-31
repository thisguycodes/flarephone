import { invalid, unauthorized } from './api'

// The table of the token rules is at `login` in docs/backend-api.yaml. The database has only hashes. No function
// here waits between reading and writing.

const HOUR = 3_600_000
export const DAY = 24 * HOUR
const VALID = 30 * DAY

const TOKEN = /^([0-9a-f]{64})\.([1-9][0-9]*)\.[A-Za-z0-9_-]{43}$/

export interface Token { person: string; number: number; hash: string }

export function newToken(person: string): string {
  const random = crypto.getRandomValues(new Uint8Array(32)).toBase64({ alphabet: 'base64url', omitPadding: true })
  return `${person}.1.${random}`
}

/** Null if it has not the format of a token. */
export async function parse(token: string): Promise<Token | null> {
  const [, person, number] = token.match(TOKEN) ?? []
  if (!person) return null
  const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(token))).toHex()
  return { person, number: Number(number), hash }
}

type Row = { id: string; token: string; token_end: number; previous_end: number }

const find = (sql: SqlStorage, { hash }: Token) =>
  sql.exec<Row>('SELECT id, token, token_end, previous_end FROM device WHERE token = ?1 OR previous = ?1', hash).toArray()[0]

/** The device that uses the token, and whether it should replace it. */
export function authorize(sql: SqlStorage, token: Token, now: number): { id: string; renew: boolean } {
  const device = find(sql, token)
  if (!device) throw unauthorized()
  const current = device.token === token.hash
  if (now >= (current ? device.token_end : device.previous_end)) throw unauthorized()
  // The first use of the new token ends the one before it.
  sql.exec('UPDATE device SET contact = ?, previous_end = min(previous_end, ?) WHERE id = ?', now, current ? now : device.previous_end, device.id)
  return { id: device.id, renew: !current || now > device.token_end - VALID + DAY }
}

export function start(sql: SqlStorage, id: string, token: Token, now: number) {
  sql.exec(
    'UPDATE device SET token = ?, token_end = ?, previous = NULL, previous_end = 0, contact = ? WHERE id = ?',
    token.hash, now + VALID, now, id,
  )
}

export function end(sql: SqlStorage, id: string) {
  sql.exec('UPDATE device SET token = NULL, token_end = 0, previous = NULL, previous_end = 0 WHERE id = ?', id)
}

export function renew(sql: SqlStorage, token: Token, next: Token | null, now: number) {
  const device = find(sql, token)
  if (!device) throw unauthorized()
  if (next?.person !== token.person || next.number !== token.number + 1) throw invalid('nextToken')
  const replace = 'UPDATE device SET contact = ?1, token = ?2, token_end = ?3'
  if (device.token === token.hash) {
    if (now >= device.token_end) throw unauthorized()
    sql.exec(`${replace}, previous = ?4, previous_end = min(?5, token_end) WHERE id = ?6`,
      now, next.hash, now + VALID, token.hash, now + HOUR, device.id)
  } else if (device.token !== next.hash) {
    if (now >= device.previous_end) {
      end(sql, device.id)
      throw unauthorized()
    }
    sql.exec(`${replace} WHERE id = ?4`, now, next.hash, now + VALID, device.id)
  }
}
