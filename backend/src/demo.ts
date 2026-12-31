import type { Line, Message } from './api'
import type { CallEvents, MessageEvents, Phone } from './phone'
import type { Track } from './sfu'

/** Everybody has the same two invented numbers. */
export const lines: Line[] = [
  { id: 'line-1', number: '+12025550100', countryIso: 'US', label: 'Personal' },
  { id: 'line-2', number: '+12025550199', countryIso: 'US', label: 'Work' },
]

/** Calls back after a call. */
const CALLS_BACK = '+12025550101'
const BUSY = '+12025550102'
const NEVER_ANSWERS = '+12025550103'
const UNDELIVERABLE = '+12025550104'

/**
 * Invents the other party: on the phone it is an echo. What it does within the next seconds is only in memory: a
 * restart costs a reply, or a call that was still ringing.
 */
export class Demo implements Phone {
  constructor(
    private calls: CallEvents, private messages: MessageEvents,
    /** The lines to call back, by call: the object sleeps during a call and forgets everything else. */
    private callBacks: SyncKvStorage,
    private background: (work: Promise<void>) => void,
  ) {}

  dial(callId: string, lineId: string, to: string) {
    if (to === CALLS_BACK) this.callBacks.put(callId, lineId)
    this.background(this.pickUp(callId, to))
  }

  async connect(_: string, mic: Track) {
    return mic
  }

  async hangUp(callId: string) {
    const lineId = this.callBacks.get<string>(callId)
    if (lineId && this.callBacks.delete(callId)) this.background(this.ring(lineId, CALLS_BACK))
  }

  async send(message: Message) {
    this.background(this.reply(message))
  }

  private async pickUp(callId: string, to: string) {
    if (to === NEVER_ANSWERS) {
      await scheduler.wait(30_000)
      return this.calls.ended(callId, 'timeout')
    }
    await scheduler.wait(3_000)
    await (to === BUSY ? this.calls.ended(callId, 'busy') : this.calls.answered(callId))
  }

  /** Leaves time to lock the phone. */
  private async ring(lineId: string, from: string) {
    await scheduler.wait(10_000)
    await this.calls.incoming(lineId, from)
  }

  private async reply({ id, attempt, lineId, participants, text }: Message) {
    const from = participants[0]!
    await scheduler.wait(2_000)
    if (participants.includes(UNDELIVERABLE)) return this.messages.status(id, attempt, 'failed')
    await this.messages.status(id, attempt, 'delivered')
    if (text?.trim().toLowerCase() === 'call me') return this.ring(lineId, from)
    await scheduler.wait(3_000)
    await this.messages.received({ lineId, from, participants, text: `You said: "${text}"` })
  }
}
