import type { CallEndReason, Message, MessageStatus } from './api'
import type { Track } from './sfu'

/** A telephone company. A call has the id that the app knows. */
export interface Phone {
  /** Calls [to], which is stored nowhere. What comes of it is reported: `answered` or `ended`. */
  dial(callId: string, lineId: string, to: string): void
  /** Once a call is answered: gives the other party the microphone and returns its sound. */
  connect(callId: string, mic: Track): Promise<Track>
  /** Our side has ended the call. */
  hangUp(callId: string, reason: CallEndReason): Promise<void>
  /**
   * Throws if it did not work this time: the app then repeats its request. A refusal for good is reported
   * as the status `failed`.
   */
  send(message: Message): Promise<void>
}

/** What it reports about calls. */
export interface CallEvents {
  /** [from] is empty if the caller withholds the number. */
  incoming(lineId: string, from: string): Promise<void>
  /** The called party has answered. */
  answered(callId: string): Promise<void>
  /** The other party or the network has ended the call. */
  ended(callId: string, reason: CallEndReason): Promise<void>
}

/** [text] is empty if there is none. */
export type Received = Pick<Message, 'lineId' | 'from' | 'participants'> & { text: string }

/** What it reports about messages. */
export interface MessageEvents {
  received(message: Received): Promise<void>
  status(messageId: string, attempt: number, status: MessageStatus): Promise<void>
}
