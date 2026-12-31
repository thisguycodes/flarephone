import {
  E164, Failure, invalid, text, UUID, type CallEndReason, type CallEvent, type HangupReason, type QueueItem,
} from './api'
import { lines } from './demo'
import type { Person } from './person'
import type { CallEvents } from './phone'
import { accept, publish, pull } from './sfu'

const RINGING = 30_000
const DIALING = 90_000
/** From the answer of either side until both can talk. */
const CONNECTING = 20_000
/** The app sends a `ping` every 20 s. */
const SILENCE = 90_000
const CHECK = 30_000
const REMEMBERED = 3_600_000

type Call = {
  id: string
  line: string | null
  state: 'ringing' | 'dialing' | 'connecting' | 'connected' | 'ended'
  end_reason: CallEndReason | null
  answered: number | null
  /** The last sign of life of the app. */
  seen: number
  /** The device that placed or answered the call: only it can control it. */
  device: string | null
  /** The devices that cannot take the ringing call, as JSON. */
  unable: string
  mic_session: string | null
  mic_track: string | null
  /** The media server's answer to the microphone, and its offer of the other party's sound. */
  sdp_answer: string | null
  offer_session: string | null
  sdp_offer: string | null
  /** SHA-256 of the app's answer to the offer. */
  accepted: string | null
  /** When the alarm has to look at it. */
  due: number
}

/**
 * The states and limits of a call. It has no number and nobody's name. Everything a call needs is in its row, so it
 * outlives a restart; the sound never comes through here.
 */
export class Calls implements CallEvents {
  /** Microphones being published right now, by call: a repeated request waits for the first. */
  private readonly publishing = new Map<string, Promise<string>>()

  constructor(private person: Person, private state: DurableObjectState, private env: Env) {
    person.sql.exec(`
      CREATE TABLE IF NOT EXISTS call (
        id TEXT PRIMARY KEY, line TEXT, state TEXT NOT NULL, end_reason TEXT, answered INTEGER, seen INTEGER NOT NULL DEFAULT 0,
        device TEXT, unable TEXT NOT NULL DEFAULT '[]', mic_session TEXT, mic_track TEXT, sdp_answer TEXT, offer_session TEXT,
        sdp_offer TEXT, accepted TEXT, due INTEGER NOT NULL
      ) STRICT`)
    state.setWebSocketAutoResponse(new WebSocketRequestResponsePair('ping', 'pong'))
  }

  /** After a restart: connects the calls that were about to be. */
  resume() {
    for (const { id } of this.person.sql.exec<Call>(
      "SELECT * FROM call WHERE state IN ('dialing', 'connecting') AND answered IS NOT NULL AND mic_track IS NOT NULL")) {
      this.person.background(this.connect(id))
    }
  }

  // ---- Requests of the app ----

  async place(deviceId: string, id: string, body: Record<string, unknown>): Promise<string> {
    if (!UUID.test(id)) throw invalid('callId')
    const lineId = text(body, 'lineId')
    const to = text(body, 'to', E164)
    const sdpOffer = text(body, 'sdpOffer')
    if (!lines.some(line => line.id === lineId)) throw new Failure(404, 'not_found', 'No such line.')
    await this.person.exclusive(async () => {
      if (this.find(id)) return
      if (this.busy(lineId)) throw new Failure(409, 'line_busy', 'The line already has a call.')
      const now = Date.now()
      await this.person.change(
        [{ type: 'call_started', callId: id, lineId, direction: 'outbound', remoteNumber: to, startedAt: now }], undefined,
        () => this.person.sql.exec(
          "INSERT INTO call (id, line, state, seen, device, due) VALUES (?, ?, 'dialing', ?, ?, ?)", id, lineId, now, deviceId, now + DIALING))
      await this.person.schedule()
    })
    return this.publish(deviceId, id, sdpOffer, () => this.person.phone.dial(id, lineId, to))
  }

  async answer(deviceId: string, id: string, body: Record<string, unknown>): Promise<string> {
    const sdpOffer = text(body, 'sdpOffer')
    await this.person.exclusive(async () => {
      if (this.existing(id).state !== 'ringing') return
      const now = Date.now()
      this.person.sql.exec("UPDATE call SET state = 'connecting', device = ?1, answered = ?2, seen = ?2, due = ?3 WHERE id = ?4",
        deviceId, now, now + CONNECTING, id)
      await this.person.schedule()
      this.report(id)
    })
    return this.publish(deviceId, id, sdpOffer, () => this.person.background(this.connect(id)))
  }

  async answerMedia(deviceId: string, id: string, body: Record<string, unknown>) {
    const sdpAnswer = text(body, 'sdpAnswer')
    const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode(sdpAnswer))).toHex()
    const call = this.own(deviceId, id)
    if (!call.offer_session || (call.accepted && call.accepted !== hash)) throw invalid('sdpAnswer')
    if (call.accepted) return
    // Noted first: if this breaks off, the media server has most likely got it.
    this.person.sql.exec('UPDATE call SET accepted = ? WHERE id = ?', hash, id)
    try {
      await accept(this.env, call.offer_session, sdpAnswer)
    } catch (e) {
      this.person.sql.exec('UPDATE call SET accepted = NULL WHERE id = ?', id)
      throw e
    }
  }

  async hangUp(deviceId: string, id: string, reason: HangupReason | undefined) {
    await this.person.exclusive(async () => {
      const call = this.find(id)
      if (!call) {
        // Its `placeCall` may still be on the way.
        this.person.sql.exec("INSERT INTO call (id, state, end_reason, due) VALUES (?, 'ended', ?, ?)",
          id, reason ?? 'local_hangup', Date.now() + REMEMBERED)
        await this.person.schedule()
      }
      if (!call || call.state === 'ended') return
      if (call.state === 'ringing') {
        if ((reason === 'busy' || reason === 'failed') && this.othersCanAnswer(call, deviceId)) return
        await this.end(call, reason ?? 'declined')
      } else if (call.device === deviceId) {
        await this.end(call, reason ?? 'local_hangup')
      }
    })
  }

  /** The event stream. The socket sleeps with the object, and the runtime answers each `ping`. */
  listen(deviceId: string, id: string): Response {
    const { device } = this.existing(id)
    if (device === deviceId) this.person.sql.exec('UPDATE call SET seen = ? WHERE id = ?', Date.now(), id)
    const { 0: client, 1: server } = new WebSocketPair()
    this.state.acceptWebSocket(server, [id, deviceId])
    this.tell(server, this.existing(id))
    return new Response(null, { status: 101, webSocket: client })
  }

  /** A stream is gone, and with it the time of its last `ping`. */
  closed(socket: WebSocket) {
    this.person.sql.exec('UPDATE call SET seen = max(seen, ?) WHERE id = ?', this.pinged(socket), this.state.getTags(socket)[0]!)
  }

  // ---- Reports of the provider ----

  async incoming(lineId: string, from: string) {
    await this.person.exclusive(async () => {
      const id = crypto.randomUUID()
      const now = Date.now()
      const started: QueueItem = { type: 'call_started', callId: id, lineId, direction: 'inbound', remoteNumber: from, startedAt: now }
      if (this.busy(lineId)) {
        await this.person.change([started, { type: 'call_ended', callId: id, endReason: 'busy', endedAt: now }], undefined, () =>
          this.person.sql.exec("INSERT INTO call (id, state, end_reason, due) VALUES (?, 'ended', 'busy', ?)", id, now + REMEMBERED))
        this.person.background(this.person.phone.hangUp(id, 'busy'))
      } else {
        await this.person.change([started], undefined, () =>
          this.person.sql.exec("INSERT INTO call (id, line, state, due) VALUES (?, ?, 'ringing', ?)", id, lineId, now + RINGING))
      }
      await this.person.schedule()
    })
  }

  async answered(id: string) {
    const connects = await this.person.exclusive(async () => {
      const call = this.find(id)
      if (call?.state !== 'dialing' || call.answered) return false
      const now = Date.now()
      this.person.sql.exec('UPDATE call SET answered = ?, due = ? WHERE id = ?', now, now + CONNECTING, id)
      await this.person.schedule()
      return true
    })
    if (connects) await this.connect(id)
  }

  async ended(id: string, reason: CallEndReason) {
    await this.person.exclusive(async () => {
      const call = this.find(id)
      if (call && call.state !== 'ended') await this.end(call, reason, false)
    })
  }

  // ---- Limits ----

  /** Of the alarm. */
  async expire() {
    await this.person.exclusive(async () => {
      const now = Date.now()
      for (const call of this.person.sql.exec<Call>('SELECT * FROM call WHERE due <= ?', now).toArray()) {
        if (call.state === 'ended') this.person.sql.exec('DELETE FROM call WHERE id = ?', call.id)
        else if (call.state === 'ringing') await this.end(call, 'timeout')
        else if (call.state !== 'connected') await this.end(call, 'failed')
        else await this.check(call, now)
      }
    })
  }

  rings = (id: string) => this.find(id)?.state === 'ringing'

  private async check(call: Call, now: number) {
    // Only the device that has the call can have a stream still.
    const seen = Math.max(call.seen, ...this.state.getWebSockets(call.id).map(socket => this.pinged(socket)))
    if (now - seen >= SILENCE) return this.end(call, 'failed')
    this.person.sql.exec('UPDATE call SET seen = ?, due = ? WHERE id = ?', seen, Math.min(now + CHECK, seen + SILENCE), call.id)
  }

  // ---- Steps ----

  /** Publishes the microphone once, whatever happens to the first request. [done] follows at once. */
  private async publish(deviceId: string, id: string, sdpOffer: string, done: () => void): Promise<string> {
    const { sdp_answer } = this.own(deviceId, id)
    if (sdp_answer) return sdp_answer
    let publishing = this.publishing.get(id)
    if (!publishing) {
      publishing = publish(this.env, sdpOffer).then(({ mic, sdpAnswer }) => {
        this.own(deviceId, id)
        this.person.sql.exec('UPDATE call SET mic_session = ?, mic_track = ?, sdp_answer = ? WHERE id = ?',
          mic.sessionId, mic.trackName, sdpAnswer, id)
        done()
        return sdpAnswer
      }).finally(() => this.publishing.delete(id))
      this.publishing.set(id, publishing)
    }
    return publishing
  }

  /** Both sides have answered: brings the sound of the other party to the app. */
  private async connect(id: string) {
    const waiting = () => ['dialing', 'connecting'].includes(this.find(id)?.state ?? '')
    try {
      const { mic_session, mic_track } = this.existing(id)
      const offer = await pull(
        this.env, await this.person.phone.connect(id, { sessionId: mic_session!, trackName: mic_track! }), waiting)
      await this.person.exclusive(async () => {
        if (!offer || !waiting()) return
        this.person.sql.exec("UPDATE call SET state = 'connected', offer_session = ?, sdp_offer = ?, due = ? WHERE id = ?",
          offer.sessionId, offer.sdpOffer, Date.now() + CHECK, id)
        await this.person.schedule()
        this.report(id)
      })
    } catch (e) {
      await this.person.exclusive(async () => {
        if (waiting()) await this.end(this.existing(id), 'failed')
      })
      if (!(e instanceof Failure)) throw e
    }
  }

  /** Only within [Person.exclusive], for a call that has not ended. */
  private async end({ id, answered }: Call, reason: CallEndReason, tellPhone = true) {
    const now = Date.now()
    await this.person.change(
      [{ type: 'call_ended', callId: id, endReason: reason, ...(answered && { answeredAt: answered }), endedAt: now }], undefined,
      () => this.person.sql.exec(
        "UPDATE call SET state = 'ended', end_reason = ?, sdp_answer = NULL, sdp_offer = NULL, due = ? WHERE id = ?", reason, now + REMEMBERED, id))
    await this.person.schedule()
    this.report(id)
    if (tellPhone) this.person.background(this.person.phone.hangUp(id, reason))
  }

  // ---- Event streams ----

  private report(id: string) {
    const call = this.existing(id)
    for (const socket of this.state.getWebSockets(id)) this.tell(socket, call)
  }

  private tell(socket: WebSocket, call: Call) {
    if (socket.readyState !== WebSocket.OPEN) return
    const send = (event: CallEvent) => socket.send(JSON.stringify(event))
    const elsewhere = call.device !== null && call.device !== this.state.getTags(socket)[1]
    if (elsewhere || call.state === 'ended') {
      send({ type: 'state', state: 'ended', endReason: elsewhere ? 'answered_elsewhere' : call.end_reason! })
      return socket.close(1000)
    }
    send({ type: 'state', state: call.state })
    if (call.sdp_offer && !call.accepted) send({ type: 'media_offer', sdpOffer: call.sdp_offer })
  }

  // ---- Helpers ----

  pinged = (socket: WebSocket) => this.state.getWebSocketAutoResponseTimestamp(socket)?.getTime() ?? 0

  private find(id: string): Call | undefined {
    return this.person.sql.exec<Call>('SELECT * FROM call WHERE id = ?', id).toArray()[0]
  }

  private existing(id: string): Call {
    const call = this.find(id)
    if (!call) throw new Failure(404, 'not_found', 'No such call.')
    return call
  }

  /** A call that is going on, and is this device's. */
  private own(deviceId: string, id: string): Call {
    const call = this.existing(id)
    if (call.state === 'ended' || call.device !== deviceId) throw new Failure(409, 'call_gone', 'The call has ended, or is on another device.')
    return call
  }

  private busy(lineId: string): boolean {
    return this.person.sql.exec("SELECT 1 FROM call WHERE line = ? AND state <> 'ended'", lineId).toArray().length > 0
  }

  private othersCanAnswer({ id }: Call, deviceId: string): boolean {
    this.person.sql.exec("UPDATE call SET unable = json_insert(unable, '$[#]', ?) WHERE id = ?", deviceId, id)
    return this.person.sql.exec(`
      SELECT 1 FROM device WHERE fid IS NOT NULL AND token_end > ?
      AND id NOT IN (SELECT value FROM call, json_each(call.unable) WHERE call.id = ?)`, Date.now(), id).toArray().length > 0
  }
}
