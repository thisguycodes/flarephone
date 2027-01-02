import { Failure, invalid, PHONE_NUMBER, text, texts, UUID, whole, type Message, type MessageStatus, type Receipt } from './api'
import { lines } from './demo'
import type { Person } from './person'
import type { MessageEvents } from './phone'

type Sent = { attempt: number; status: MessageStatus; handed: number }

export class Messages implements MessageEvents {
  /** Being handed to the provider right now, by id. */
  private readonly handing = new Map<string, Promise<void>>()

  constructor(private person: Person) {}

  async send(deviceId: string, id: string, body: Record<string, unknown>): Promise<Receipt> {
    const message = this.outgoing(id, body)
    const receipt = await this.person.exclusive(async () => {
      const sent = this.sent(id)
      if (sent && message.attempt <= sent.attempt) {
        // Without the entry, the device may have signed in after it, with a copy of the text that another one has sent.
        return this.person.receipt(deviceId, id) ??
          this.person.change([{ type: 'status', messageId: id, attempt: sent.attempt, status: sent.status }], deviceId)
      }
      return this.person.change([{ type: 'message', message }], deviceId, () => this.person.sql.exec(
        'INSERT OR REPLACE INTO message VALUES (?, ?, ?, 0, ?)', id, message.attempt, message.status, message.sentAt))
    })
    const running = this.handing.get(id)
    if (running) await running
    // Not handed over yet: this is a new attempt, or the first request for it broke off.
    const sent = this.sent(id)
    if (sent?.attempt === message.attempt && !sent.handed) {
      const handing = this.hand(message).finally(() => this.handing.delete(id))
      this.handing.set(id, handing)
      await handing
    }
    return receipt
  }

  async status(messageId: string, attempt: number, status: MessageStatus) {
    await this.person.exclusive(async () => {
      const sent = this.sent(messageId)
      if (sent?.attempt !== attempt || sent.status === status) return
      await this.person.change([{ type: 'status', messageId, attempt, status }], undefined, () =>
        this.person.sql.exec('UPDATE message SET status = ? WHERE id = ?', status, messageId))
    })
  }

  async received(message: Pick<Message, 'lineId' | 'from' | 'participants' | 'text'>) {
    await this.person.exclusive(() => this.person.change([{
      type: 'message',
      message: {
        id: crypto.randomUUID(), direction: 'inbound', status: 'received', attempt: 1, media: [], sentAt: Date.now(), ...message,
      },
    }]))
  }

  private async hand(message: Message) {
    await this.person.phone.send(message)
    this.person.sql.exec('UPDATE message SET handed = 1 WHERE id = ? AND attempt = ?', message.id, message.attempt)
  }

  private sent(id: string): Sent | undefined {
    return this.person.sql.exec<Sent>('SELECT attempt, status, handed FROM message WHERE id = ?', id).toArray()[0]
  }

  private outgoing(id: string, body: Record<string, unknown>): Message {
    if (!UUID.test(id)) throw invalid('messageId')
    const attempt = whole(body, 'attempt', 1)
    const participants = texts(body, 'to', PHONE_NUMBER, 1).sort()
    const content = text(body, 'text')
    const line = lines.find(({ id }) => id === text(body, 'lineId'))
    if (!line) throw new Failure(404, 'not_found', 'No such line.')
    if (participants.includes(line.number)) throw invalid('to')
    return {
      id, lineId: line.id, direction: 'outbound', from: line.number, participants, text: content, media: [], status: 'sent', attempt,
      sentAt: Date.now(),
    }
  }
}
