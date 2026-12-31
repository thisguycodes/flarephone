import { DurableObject } from 'cloudflare:workers'
import {
  answer, Failure, ID, invalid, notSupported, readJson, text, texts, unauthorized, UUID, whole,
  type ConfirmReply, type HangupReason, type QueueEntry, type QueueItem, type QueuePage, type Receipt,
} from './api'
import { Calls } from './calls'
import { Demo, lines } from './demo'
import { Messages } from './messages'
import type { Phone } from './phone'
import { pushData, send, urgency } from './push'
import { sealEntry, type Sealed } from './seal'
import * as tokens from './tokens'
import { DAY } from './tokens'

const KEPT = 30 * DAY
const KEY_AGE = 7 * DAY
const PAGE = 200
const PAGE_BYTES = 1_000_000

type Device = {
  id: string
  public_key: string
  key_since: number
  token_end: number
  fid: string | null
  last: number
}
type Entry = {
  number: number
  previous: number
  key_id: string
  kind: QueueItem['type']
  message: string | null
  sealed: ArrayBuffer
  arrival: number
}

/** One person: the devices, and what waits for each of them. Content is stored only sealed. */
export class Person extends DurableObject<Env> {
  readonly sql = this.ctx.storage.sql
  readonly messages = new Messages(this)
  readonly calls = new Calls(this, this.ctx, this.env)
  readonly phone: Phone = new Demo(this.calls, this.messages, this.ctx.storage.kv, work => this.background(work))
  private working: Promise<unknown> = Promise.resolve()

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env)
    this.sql.exec(`
      CREATE TABLE IF NOT EXISTS device (
        id TEXT PRIMARY KEY, public_key TEXT NOT NULL, key_since INTEGER NOT NULL,
        token TEXT, token_end INTEGER NOT NULL DEFAULT 0, previous TEXT, previous_end INTEGER NOT NULL DEFAULT 0,
        fid TEXT, last INTEGER NOT NULL DEFAULT 0, contact INTEGER NOT NULL
      ) STRICT;
      CREATE TABLE IF NOT EXISTS entry (
        device TEXT NOT NULL REFERENCES device ON DELETE CASCADE, number INTEGER NOT NULL, previous INTEGER NOT NULL,
        key_id TEXT NOT NULL, kind TEXT NOT NULL, message TEXT, sealed BLOB NOT NULL, arrival INTEGER NOT NULL,
        PRIMARY KEY (device, number)
      ) STRICT, WITHOUT ROWID;
      CREATE TABLE IF NOT EXISTS message (
        id TEXT PRIMARY KEY, attempt INTEGER NOT NULL, status TEXT NOT NULL, handed INTEGER NOT NULL, time INTEGER NOT NULL
      ) STRICT;
      CREATE TABLE IF NOT EXISTS adopted (
        device TEXT NOT NULL REFERENCES device ON DELETE CASCADE, other TEXT NOT NULL REFERENCES device ON DELETE CASCADE,
        PRIMARY KEY (device, other)
      ) STRICT, WITHOUT ROWID;
    `)
    this.calls.resume()
  }

  /** For a user whom Google vouches for. */
  signIn(deviceId: string, publicKey: string): Promise<Response> {
    return answer(() => this.exclusive(async () => {
      const token = tokens.newToken(this.ctx.id.toString())
      const parsed = (await tokens.parse(token))!
      const known = this.device(deviceId)
      if (publicKey !== known?.public_key) await checkKey(publicKey)
      const first = known ? null : await sealEntry(publicKey, { type: 'lines', lines } satisfies QueueItem)
      const now = Date.now()
      this.ctx.storage.transactionSync(() => {
        if (first) {
          this.sql.exec('INSERT INTO device (id, public_key, key_since, contact) VALUES (?, ?, ?, ?)', deviceId, publicKey, now, now)
          this.append(deviceId, 'lines', null, first, now)
        }
        this.saveKey(deviceId, publicKey)
        tokens.start(this.sql, deviceId, parsed, now)
      })
      await this.schedule()
      return Response.json({ token })
    }))
  }

  override fetch(request: Request): Promise<Response> {
    return answer(async () => {
      const path = new URL(request.url).pathname
      const token = await tokens.parse(request.headers.get('Authorization')?.replace('Bearer ', '') ?? '')
      if (!token) throw unauthorized()
      if (request.method === 'POST' && path === '/v1/auth/renew') {
        const next = await tokens.parse(text(await readJson(request), 'nextToken'))
        tokens.renew(this.sql, token, next, Date.now())
        return new Response(null, { status: 204 })
      }
      const caller = tokens.authorize(this.sql, token, Date.now())
      const messageId = path.match(/^\/v1\/messages\/([^/]+)$/)?.[1]
      if (request.method === 'PUT' && messageId) {
        if (request.headers.get('Content-Type')?.startsWith('multipart/')) throw notSupported('Attachments')
        return Response.json(await this.messages.send(caller.id, messageId, await readJson(request)))
      }
      const [, callId, action] = path.match(/^\/v1\/calls\/([^/]+)(\/.+)?$/) ?? []
      if (callId) return this.call(request, caller.id, callId, action)
      switch (`${request.method} ${path}`) {
        case 'POST /v1/auth/logout':
          tokens.end(this.sql, caller.id)
          this.sql.exec('UPDATE device SET fid = NULL WHERE id = ?', caller.id)
          return new Response(null, { status: 204 })
        case 'POST /v1/queue': return Response.json(await this.readQueue(caller, await readJson(request)))
        case 'POST /v1/queue/confirm': return Response.json(await this.confirm(caller.id, await readJson(request)))
        case 'POST /v1/queue/adopt':
          await this.adopt(caller.id, texts(await readJson(request), 'deviceIds', UUID))
          return new Response(null, { status: 204 })
        case 'POST /v1/messages/read': {
          const messageIds = texts(await readJson(request), 'messageIds', ID, 1, 200)
          return Response.json(await this.exclusive(() => this.change([{ type: 'read', messageIds }], caller.id)))
        }
      }
      throw new Failure(404, 'not_found', 'There is nothing here.')
    })
  }

  private async call(request: Request, deviceId: string, id: string, action = ''): Promise<Response> {
    if (!ID.test(id)) throw invalid('callId')
    switch (`${request.method} ${action}`) {
      case 'PUT ': return Response.json({ sdpAnswer: await this.calls.place(deviceId, id, await readJson(request)) })
      case 'POST /answer': return Response.json({ sdpAnswer: await this.calls.answer(deviceId, id, await readJson(request)) })
      case 'POST /media/answer':
        await this.calls.answerMedia(deviceId, id, await readJson(request))
        return new Response(null, { status: 204 })
      case 'POST /hangup': {
        const { reason } = await readJson(request)
        if (![undefined, 'declined', 'busy', 'failed'].includes(reason as string)) throw invalid('reason')
        await this.calls.hangUp(deviceId, id, reason as HangupReason | undefined)
        return new Response(null, { status: 204 })
      }
      case 'POST /dtmf': throw notSupported('Keypad tones')
      case 'GET /events':
        if (request.headers.get('Upgrade') !== 'websocket') throw invalid('Upgrade')
        return this.calls.listen(deviceId, id)
    }
    throw new Failure(404, 'not_found', 'There is nothing here.')
  }

  override webSocketClose(socket: WebSocket) {
    this.calls.closed(socket)
  }

  /** The limits of the calls, and deletes what is 30 days old. */
  override async alarm() {
    await this.calls.expire()
    const old = Date.now() - KEPT
    this.sql.exec('DELETE FROM device WHERE contact <= ?', old)
    this.sql.exec('DELETE FROM entry WHERE arrival <= ?', old)
    this.sql.exec('DELETE FROM message WHERE time <= ?', old)
    await this.schedule()
  }

  /** Sets the alarm to what is due first. */
  async schedule() {
    const { due } = this.sql.exec<{ due: number | null }>(`SELECT min(time) AS due FROM (
      SELECT contact + ?1 AS time FROM device UNION ALL SELECT arrival + ?1 FROM entry UNION ALL SELECT time + ?1 FROM message
      UNION ALL SELECT due FROM call)`, KEPT).one()
    if (due !== null) await this.ctx.storage.setAlarm(due)
  }

  /**
   * Everything that adds entries, keys or devices runs one after the other, because sealing waits. Requests to
   * other servers must not be made in here.
   */
  exclusive<T>(work: () => Promise<T>): Promise<T> {
    const result = this.working.then(work)
    this.working = result.catch(() => {})
    return result
  }

  /**
   * The one way to change what the app stores: seals [items] for every device, puts them into the queues together
   * with what [write] does, and pushes the last one. The device [author] gets it as the reply instead. Only within
   * [exclusive].
   */
  async change(items: [...QueueItem[], QueueItem], author?: string, write?: () => void): Promise<Receipt> {
    const devices = this.sql.exec<Device>('SELECT * FROM device').toArray()
    const sealed = await Promise.all(devices.map(device => Promise.all(items.map(item => sealEntry(device.public_key, item)))))
    const now = Date.now()
    const entries = this.ctx.storage.transactionSync(() => {
      write?.()
      return devices.map((device, i) => items.map((item, j) =>
        this.append(device.id, item.type, item.type === 'message' ? item.message.id : null, sealed[i]![j]!, now)).at(-1)!)
    })
    const item = items.at(-1)!
    let receipt: Receipt = {}
    devices.forEach((device, i) => {
      if (device.id === author) receipt = { entry: entries[i]! }
      else this.push(device.id, entries[i]!, item)
    })
    return receipt
  }

  /** The entry of the latest attempt to send a message, if the device has not confirmed it. */
  receipt(deviceId: string, messageId: string): Receipt {
    const [entry] = this.sql.exec<Entry>(
      'SELECT * FROM entry WHERE device = ? AND message = ? ORDER BY number DESC LIMIT 1', deviceId, messageId)
    return entry ? { entry: wire(entry) } : {}
  }

  private device(id: string): Device | undefined {
    return this.sql.exec<Device>('SELECT * FROM device WHERE id = ?', id).toArray()[0]
  }

  private append(deviceId: string, kind: QueueItem['type'], message: string | null, { keyId, bytes }: Sealed, arrival: number): QueueEntry {
    const { last } = this.sql.exec<{ last: number }>('SELECT last FROM device WHERE id = ?', deviceId).one()
    const number = Math.max(Date.now(), last + 1)
    this.sql.exec('UPDATE device SET last = ? WHERE id = ?', number, deviceId)
    this.sql.exec('INSERT INTO entry VALUES (?, ?, ?, ?, ?, ?, ?, ?)', deviceId, number, last, keyId, kind, message, bytes, arrival)
    return { number, previous: last, keyId, payload: bytes.toBase64() }
  }

  /** A changed key starts its 7 days. */
  private saveKey(deviceId: string, publicKey: string) {
    this.sql.exec('UPDATE device SET public_key = ?1, key_since = ?2 WHERE id = ?3 AND public_key <> ?1', publicKey, Date.now(), deviceId)
  }

  private async readQueue(caller: { id: string; renew: boolean }, body: Record<string, unknown>): Promise<QueuePage> {
    const after = whole(body, 'after', 0)
    const publicKey = text(body, 'publicKey')
    const fid = body.installationId === undefined ? null : text(body, 'installationId')
    await this.exclusive(async () => {
      const device = this.device(caller.id)!
      if (publicKey !== device.public_key) await checkKey(publicKey)
      const withoutLines = after === 0 &&
        this.sql.exec("SELECT 1 FROM entry WHERE device = ? AND kind = 'lines' LIMIT 1", caller.id).toArray().length === 0
      const added = withoutLines ? await sealEntry(publicKey, { type: 'lines', lines } satisfies QueueItem) : null
      this.ctx.storage.transactionSync(() => {
        this.saveKey(caller.id, publicKey)
        if (fid) {
          this.sql.exec('UPDATE device SET fid = NULL WHERE fid = ? AND id <> ?', fid, caller.id)
          this.sql.exec('UPDATE device SET fid = ? WHERE id = ?', fid, caller.id)
        }
        if (added) this.append(caller.id, 'lines', null, added, Date.now())
      })
    })
    const entries: QueueEntry[] = []
    let bytes = 0
    for (const row of this.sql.exec<Entry>('SELECT * FROM entry WHERE device = ? AND number > ? ORDER BY number', caller.id, after)) {
      if (entries.length === PAGE || bytes > PAGE_BYTES) return { entries, more: true, renew: caller.renew }
      const entry = wire(row)
      entries.push(entry)
      bytes += entry.payload.length
    }
    return { entries, more: false, renew: caller.renew }
  }

  private async confirm(deviceId: string, body: Record<string, unknown>): Promise<ConfirmReply> {
    const number = whole(body, 'number', 0)
    const publicKey = text(body, 'publicKey')
    return this.exclusive(async () => {
      if (publicKey !== this.device(deviceId)!.public_key) await checkKey(publicKey)
      this.saveKey(deviceId, publicKey)
      this.sql.exec('DELETE FROM entry WHERE device = ? AND number <= ?', deviceId, number)
      return { rotate: Date.now() - this.device(deviceId)!.key_since > KEY_AGE }
    })
  }

  private adopt(deviceId: string, others: string[]) {
    return this.exclusive(async () => this.ctx.storage.transactionSync(() => {
      for (const other of others) {
        if (other === deviceId || !this.device(other)) continue
        if (this.sql.exec('INSERT OR IGNORE INTO adopted VALUES (?, ?)', deviceId, other).rowsWritten === 0) continue
        // Without what both have adopted from a third device: otherwise every new device could double the queues.
        const missing = this.sql.exec<Entry>(`SELECT * FROM entry WHERE device = ? AND sealed NOT IN
          (SELECT sealed FROM entry WHERE device = ?) ORDER BY number`, other, deviceId).toArray()
        for (const entry of missing) {
          this.append(deviceId, entry.kind, entry.message, { keyId: entry.key_id, bytes: new Uint8Array(entry.sealed) }, entry.arrival)
        }
      }
    }))
  }

  private push(deviceId: string, entry: QueueEntry, item: QueueItem) {
    const { fid, token_end } = this.device(deviceId)!
    if (!fid) return
    const rings = item.type === 'call_started' && item.direction === 'inbound'
    const wanted = () => !rings || this.calls.rings(item.callId)
    this.background(send(this.env, fid, pushData(deviceId, entry), urgency(item, token_end > Date.now()), wanted).then(registered => {
      if (!registered) this.sql.exec('UPDATE device SET fid = NULL WHERE fid = ?', fid)
    }))
  }

  /** Work that no request waits for. */
  background(work: Promise<void>) {
    this.ctx.waitUntil(work.catch(e => console.error(e)))
  }
}

const wire = ({ number, previous, key_id, sealed }: Entry): QueueEntry =>
  ({ number, previous, keyId: key_id, payload: new Uint8Array(sealed).toBase64() })

/** Some keys only turn out to be damaged when something is sealed, and then no change would go through any more. */
async function checkKey(publicKey: string) {
  try {
    await sealEntry(publicKey, {})
  } catch {
    throw invalid('publicKey')
  }
}
