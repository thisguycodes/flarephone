# Backend API guide

Companion to [`backend-api.yaml`](backend-api.yaml). The YAML is normative for the wire format;
this document explains how the pieces fit together and what the backend is expected to do behind
each endpoint. The backend is not part of this repository.

Labels used below:

- **[CF-doc]**: stated by Cloudflare's documentation (URL given). Read on 2026-12-18; the SIP
  feature was announced as a beta on 2026-12-17.
- **[inferred]**: a design choice of this project. Not a documented Cloudflare or provider recipe
  and not tested against a real backend.
- **[app]**: behaviour of this app, defined by the code in `app/`.

## 1. Purpose and shape

The app is a phone for a number that lives at a telephony provider (Telnyx is the target; Twilio
is a possible second; see section 8).
Voice reaches the app through Cloudflare Realtime SFU SIP dial-in; texting goes through the
provider's HTTP messaging API. The backend sits between the app and both.

```mermaid
flowchart LR
    PSTN((PSTN)) <--> Provider[Telephony provider]
    Provider -- "SIP INVITE over TLS, G.711 RTP" --> CF[Cloudflare Realtime SFU]
    CF -- "signed webhooks" --> Backend
    Backend -- "SIP + sessions API (App Secret)" --> CF
    Backend <-- "messaging + call-control HTTP API, webhooks" --> Provider
    Backend -- "FCM data messages" --> App[Android app]
    App -- "REST + WebSocket /v1" --> Backend
    App <-- "WebRTC audio" --> CF
```

Why the backend is in every path:

- The SFU API is authenticated with the App Secret, which must stay out of client code, so every
  SFU session and track call is proxied. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
- Cloudflare's SIP leg only receives calls: it does not provide phone numbers or dial out.
  **[CF-doc]** <https://developers.cloudflare.com/realtime/sfu/features/sip/index.md>
  It also does not register phones or expose keypad events. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>
- Cloudflare documents nothing for waking a mobile device and nothing for SIP MESSAGE, SMS or MMS;
  push and texting are entirely this API. **[inferred]** from the absence in the SIP pages
  (<https://developers.cloudflare.com/realtime/sfu/features/sip/index.md>).

On the phone, the calls are self-managed Telecom calls (`androidx.core.telecom`). The app has its
own dial pad, incoming and in-call screens, call notification and call history; Telecom
arbitrates with other calls and routes the audio. **[app]** (`telecom/`)

The app holds at most one call at a time. **[app]**

## 2. App-facing surface in one table

| Area | Operations (`operationId`) |
|---|---|
| Auth | `login`, `logout` |
| Account and device | `getAccount`, `registerDevice`, `getIceServers` |
| Call control | `placeCall`, `getCall`, `answerCall`, `declineCall`, `hangupCall`, `sendDtmf` |
| Call media signalling | `offerMedia`, `renegotiateMedia`, `callEvents` (WebSocket) |
| Change feed | `getChanges` (messages, conversations, ended calls) |
| Messaging | `sendMessage`, `markRead`, `uploadMedia`, `downloadMedia` |
| Push (FCM data) | `incoming_call`, `message` |

### Ids and repeated requests

The app names what it creates. `PUT /calls/{callId}` and `PUT /messages/{messageId}` carry a new
random UUID (version 4, lower case, hyphens), so the app knows the final id before the first request
and there is no separate idempotency key.

- The first `PUT` that arrives creates; every later one with that id creates nothing. `placeCall`
  answers a repeat with the call as it is now, `sendMessage` with `204`.
- `hangupCall` for an id the backend does not know is answered `204` and remembered for at least one
  hour. A `placeCall` that arrives later with that id gets `409 call_gone` and does not dial.
- A user who sends a failed message again creates a new message with a new id and
  `replaces: <failed id>`:

  | What the backend knows about the replaced id | Reaction |
  |---|---|
  | `failed` | Delete it, report it in `deletedMessageIds`, send the new message |
  | Nothing | Send the new message, remember the replaced id for an hour: a late `PUT` for it gets `409 replaced` |
  | Any other status | `409 already_sent`, send nothing: the first message did go out |

- Inbound calls and messages, and media, get their ids from the backend. Provider and Cloudflare ids
  never reach the app; the backend keeps the mapping. A call UUID fits the alphabet of
  Cloudflare's `destination` (section 3.2).

### Conversation key

Both sides compute the id of a conversation, so a thread can be opened before the backend knows it:

1. The remote parties, without the line's own number, as they appear on the wire: E.164, a short code
   as bare digits, or an inbound alphanumeric sender id (trimmed, commas removed).
2. Remove duplicates, sort ascending by UTF-8 bytes (`+` before digits before letters).
3. `lineId` + `:` + the strings joined with `,`.

Line `line_1` (+12025550100) receives a group MMS from +12025550142 to +12025550100 and +12025550123.
The remote parties are +12025550142 and +12025550123, and the key is
`line_1:+12025550123,+12025550142`. A reply from the app to those two has the same key.

Numbers are compared as strings. The backend must therefore hand out inbound numbers in E.164, and must
not rewrite what the app sends. Where a provider reports a sender in another form than the one people
dial, the two forms make two conversations.

### Phone numbers

`Line.countryIso` is the country of the line's number. The app converts what the user enters with
Android's `PhoneNumberUtils.formatNumberToE164` in that country. One rule comes before it: 3 to 6
digits without a `+` are a short code and are sent unchanged. What Android does not accept as a number is
reported to the user as invalid and never sent. **[app]**

### Token

`login` returns one opaque token per device. It does not expire on a schedule and there is no refresh;
it ends with `logout` or when the backend revokes it. `401` on any other operation, including the
WebSocket upgrade, means signed out: the app deletes the user's local data and shows the login screen.
The backend must not answer `401` for any other reason.

### Error codes

Every failure has the body `{"code": "...", "message": "..."}`; the full table is in the YAML header.
What the app does with them **[app]**:

| Answer | Reaction |
|---|---|
| `401 unauthorized` | Sign out (on `login`: wrong credentials) |
| No answer, `408`, `429`, `5xx` except `501` | Temporary: the request may have been applied. Repeat it where this guide says so |
| `409 call_gone` | The call is over, or another device answered it: end it here without `hangupCall`, read `getCall` for the reason. A keypad digit is just lost |
| `409 line_busy` | The outgoing call ends as busy |
| `409 already_sent` | Drop the new message, read `/changes` |
| `410 cursor_expired` | Forget the cursor, read `/changes` from the start |
| `501 not_supported` | Keypad disabled for the call; for a message: failed |
| Any other | Definite failure: the call or message has failed |

### Media sessions

A call's media is one or more WebRTC PeerConnections, each named by an opaque `session` key
(`media/MediaEngine.kt`). **[app]**

- `publish`: created by the app. One send-only Opus audio transceiver (the microphone). Offer goes
  out with `offerMedia`, the answer comes back in the response.
- Any other key (this document uses `subscribe`): created by the backend through a `media_offer`
  event. It carries the remote party's audio. The app answers with `renegotiateMedia`.

Each session is offered once and answered once; nothing is renegotiated during a call. An offer that
has not been answered yet is sent again, unchanged, when the event stream reconnects. The app then
sends the same answer again, and it also repeats `renegotiateMedia` once after a temporary failure. The
backend treats a repeated identical answer as success and does not forward it: Cloudflare says that "a
repeated answer can fail after the first succeeds". **[CF-doc]**
<https://developers.cloudflare.com/realtime/sfu/concepts/negotiation/> A session that cannot be set up
fails the call. **[app]**

Network changes **[app]**: the app gathers ICE candidates continually and moves the call between
Wi-Fi and mobile data without any signalling. It never signals ICE candidates and its SDP usually
contains none, so the media server must have publicly reachable candidates in its own SDP and must accept connectivity checks
from addresses it has not been told about, also in the middle of a call. Cloudflare's echo example
sends its offer without candidates **[CF-doc]**
<https://github.com/cloudflare/realtime-examples/blob/main/echo/index.html>; whether the SFU
follows a client to a new address during a call is not documented and untested **[inferred]**. There
is no ICE restart: the call ends as `failed` when media stays unconnected for 20 s.

The caller's audio arrives as G.711, and a subscribing client must allow PCMA and PCMU if it
filters codecs. Tracks mixed to the caller may be Opus, PCMA or PCMU. **[CF-doc]**
<https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>,
<https://developers.cloudflare.com/realtime/sfu/features/sip/receive-a-call/index.md>

### Call event stream

`GET /calls/{callId}/events` upgrades to a WebSocket. The server sends JSON text frames; the
`type` property selects the variant.

```json
{"type": "state", "state": "connected"}
{"type": "state", "state": "ended", "endReason": "remote_hangup"}
{"type": "media_offer", "session": "subscribe", "sdpOffer": "v=0\r\n..."}
```

The first frame after every connect is a `state` event with the current state, including `ended`. So the
stream alone tells the app where the call stands, at the start and after a reconnect, and a push that was
late for a call that is already over stops ringing at once. After `ended` the server closes the socket.
It accepts connects for an ended call for at least one hour; only an unknown call is a `404`. Frames
with an unknown `type` are ignored. **[app]** (`backend/CallEventsSocket.kt`)

The app opens the stream when an inbound call starts ringing, not only once it is answered. A
`state: ended` event is what stops the ringing when the caller cancels, the window passes or another
device answers. No push does this. While the call rings, a stream that cannot be opened is retried
quietly and does not end the call: such a phone rings until `ttlMs` has passed. Once answered, the call is
given up when the stream has been down for 15 s. **[app]** (`telecom/CallSession.kt`)

### Change feed

`GET /changes?since=<cursor>` is the only way the app reads messages, conversations and call history.
`message` pushes and `sendMessage` do not carry the result; they only make the app read the feed.

What the backend keeps: one increasing sequence per user. When a message, conversation or ended call is
created or changed, its row gets the next number. That is a column on the row, not a log: a row is
returned once, in its current state. A deleted message leaves an entry with its id.

```sql
-- one page, for each of the tables; merged by seq, cut at 200 entries
SELECT * FROM messages WHERE user_id = :user AND seq > :since ORDER BY seq LIMIT 201;
```

- **Order.** Entries come in sequence order. Commit order must match it: number N must not become visible
  while a transaction holding a number below N is still open. Taking the number under a lock on the
  user's row does that. Otherwise the app stores a cursor past a change it never saw.
- **Page.** `messages`, `conversations`, `calls`, `deletedMessageIds`, `cursor`, `hasMore`. The app
  writes a page and its cursor in one transaction and continues while `hasMore`. Each page also contains
  the current conversation row for every message in it, so the app never holds a message without its
  conversation.
- **First sync.** No `since`: everything the backend keeps, in the same pages. No notifications.
- **Later syncs.** The app posts a notification for each inbound message it did not have before, unless
  its conversation has no unread messages or is open on the screen. A conversation that arrives with
  `unreadCount` 0 removes its notification: it was read on another device. **[app]**
- **Expired cursor.** Entries for deleted messages are kept at least 30 days. For an older or unreadable
  cursor the answer is `410 cursor_expired`; the app starts again without `since` and overwrites what it
  has. The only thing it can miss that way is a deletion.
- **Lost pushes.** Nothing depends on a single push: the next read brings everything that is missing.
  The app also reads the feed when FCM calls `onDeletedMessages`, after `markRead`, at app start and on pull
  to refresh.

Calls in the feed have ended; a call in progress is known only through its event stream. The record is the
user's, not the device's: a call answered on another device appears as an answered call.

### FCM data messages

Data messages only. The data map has one key, `payload`; its value is the JSON text of a `PushPayload`
(`backend/PushPayloads.kt`), decoded with the same rules as every other JSON of this API. Because the
fields are inside the JSON, FCM's reserved data keys (such as `from`) do not matter. The backend addresses
a device by its Firebase installation id, in the field `fid` of the message.
<https://firebase.google.com/docs/reference/fcm/rest/v1/projects.messages>

```json
{
  "message": {
    "fid": "<installationId from registerDevice>",
    "android": {"priority": "HIGH", "ttl": "0s"},
    "data": {
      "payload": "{\"type\":\"incoming_call\",\"callId\":\"c_01JFD3\",\"userId\":\"u_1\",\"lineId\":\"line_1\",\"from\":\"+12025550123\",\"displayName\":\"Ada Lovelace\",\"ttlMs\":27000}"
    }
  }
}
```

| `type` | Properties | FCM | App reaction |
|---|---|---|---|
| `incoming_call` | `callId`, `userId` (who is called), `lineId`, `from` (empty if withheld), `displayName` (optional), `ttlMs` (ms the call can still be answered, measured at send time) | `HIGH`, `ttl` 0 | Register the call with Telecom, ring, open the event stream; stop ringing locally `ttlMs` after the push arrived |
| `message` | `messageId` | `HIGH` for a new inbound message, `NORMAL` for a status change; default `ttl` | Enqueue the one job that reads `/changes` |

`incoming_call` must be sent with high priority. Ringing needs a foreground
service, and receiving a high-priority FCM message is a documented exemption that lets a background
app start one; the system can downgrade the priority.
<https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start>
With `ttl` 0 FCM delivers the push at once or drops it, so a phone that was offline does not ring for a
call that is long over.

Calls that cannot be presented **[app]**: when the calling setup is incomplete, Android refuses the
foreground service (for example after a downgraded push), Telecom refuses the call, or another call
is up, the app sends `declineCall` (`busy` for another call, otherwise `failed`), records the call
as missed and posts one missed-call notification. With several devices on one account, a backend
that applies the first decline to the whole call stops the other devices too; whether one device's
decline should do that is the backend's choice.

Clocks **[app]**: the ring time is taken from `ttlMs`, a duration, and counted on the device's
monotonic clock from the moment the push arrives. The push carries no absolute expiry time: compared
with the device clock it would make a phone whose clock runs 30 s fast report every call as missed
without ringing. A push without a positive `ttlMs` is ignored, like any payload with a missing required
property. The ring time is capped at 60 s.

Order and duplicates **[app]**: FCM guarantees neither. A repeated `incoming_call` is ignored while the call
is on, and afterwards because the call is in the history. A late one for a call this phone knows nothing of
may ring for the moment it takes to open the event stream, whose first frame ends it. For `message` pushes neither matters.

Account **[app]**: pushes are only handled while a user is signed in, and `incoming_call` only if its
`userId` is that user. The `lineId` is not checked: the line may have been added since the app last read the
account. `logout` is best effort (it fails offline), so the app also unregisters from FCM
when it signs out, and FCM then reports the installation as `UNREGISTERED`; the backend should drop the
registration. The installation id stays the same when the next user signs in, which is why it belongs to
the last token that registered it.

Execution window **[app]**: `onMessageReceived` does no network request for `message`. It enqueues one
expedited WorkManager job, unique for the app, that waits for connectivity, reads `/changes` and retries
with backoff. <https://firebase.google.com/docs/cloud-messaging/android/receive>

## 3. Sequences

In the diagrams, `CF` is the Cloudflare Realtime SFU, addressed by the backend at
`https://rtc.live.cloudflare.com/v1/apps/{appId}`; `cfCallId` is Cloudflare's call id from the
webhook. The app-facing `callId` is the app's UUID for an outbound call and the backend's own id for an
inbound one; the backend maps it to `cfCallId`.

### 3.1 Inbound call, answered

```mermaid
sequenceDiagram
    autonumber
    participant Caller as Caller (PSTN)
    participant Prov as Provider
    participant CF as Cloudflare SFU
    participant BE as Backend
    participant FCM
    participant App

    Caller->>Prov: call to the user's number
    Prov->>CF: INVITE (TLS, digest auth) to the dial-in sipUri
    Note over CF: call is PENDING, 30 s decision window starts
    CF->>BE: webhook sip.incoming_call (signed)
    BE-->>CF: 204 (acknowledges only, does not answer)
    BE->>CF: GET /sip/calls/{cfCallId}
    CF-->>BE: sipFrom, sipTo, status
    BE->>FCM: incoming_call (high priority, ttl 0)
    FCM->>App: incoming_call {callId, userId, lineId, from, ttlMs}
    Note over App: start call service, Telecom addCall (incoming), then ring
    App->>BE: GET /rtc/ice-servers
    App->>BE: GET /calls/{callId}/events (WebSocket)
    BE-->>App: state ringing (first frame: the current state)
    Note over App: user answers on the app's screen or notification
    App->>BE: POST /calls/{callId}/media {session publish, sdpOffer}
    BE->>CF: create session, publish the mic as a local track
    CF-->>BE: SDP answer, sessionId, trackName
    BE-->>App: {session publish, sdpAnswer}
    App->>BE: POST /calls/{callId}/answer
    BE->>CF: POST /sip/calls/{cfCallId}/accept with initialMixConfig = mic track
    CF-->>BE: call state (ACCEPTED or CONNECTED)
    BE-->>App: 200 CallInfo (connecting)
    CF->>Prov: 200 OK
    Prov->>CF: ACK, caller audio as G.711 RTP
    CF->>BE: webhook sip.call_connected
    BE-->>App: event state connected
    BE->>CF: GET /sip/calls/{cfCallId}
    CF-->>BE: status CONNECTED, callsIngress {sessionId, trackName}
    BE->>CF: POST /sessions/new
    BE->>CF: POST /sessions/{subId}/tracks/new (remote callsIngress track)
    CF-->>BE: SDP offer
    BE-->>App: event media_offer {session subscribe, sdpOffer}
    App->>BE: POST /calls/{callId}/media/renegotiate {session subscribe, sdpAnswer}
    BE->>CF: PUT /sessions/{subId}/renegotiate (answer)
    Note over App: two-way audio
```

Notes:

- Steps 4 to 7: webhooks omit `sipFrom`, `sipTo` and `callsIngress`, so the backend reads the call
  state before it can push the caller's number. Returning `204` only acknowledges delivery.
  **[CF-doc]** <https://developers.cloudflare.com/realtime/sfu/features/sip/webhooks/index.md>
- Steps 14 to 17: the microphone is published only when the user answers, because a published
  track without media is garbage-collected after 30 s. **[CF-doc]** for the limit
  (<https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>), **[inferred]** for
  the ordering.
- Step 19: the two audio directions are set up separately. Putting the mic in `initialMixConfig`
  makes the caller hear the app; subscribing to `callsIngress` makes the app hear the caller.
  **[CF-doc]** <https://developers.cloudflare.com/realtime/sfu/features/sip/index.md>
- `callsIngress` is documented for a call in `SIP_CALL_STATUS_CONNECTED` ("use `callsIngress` to
  subscribe to the caller's audio"; the field appears "only when available") and is absent from
  webhooks. Nothing says it exists while the call is only `ACCEPTED`, so the backend reads it from
  `GET /sip/calls/{callId}` once the call is connected (after `sip.call_connected`, or by polling)
  and sends `media_offer` then. The accept response may already carry it when the call went
  straight to connected, but that cannot be relied on. **[CF-doc]** for where the field is
  documented, **[inferred]** for the ordering; its availability before CONNECTED is unverified.
  <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
- The app handles both orders of `state connected` and `media_offer`. **[app]**
- The subscribe steps: `POST /sessions/new`, `POST /sessions/{id}/tracks/new` with
  `{tracks:[{location:"remote", sessionId, trackName}]}`, then
  `PUT /sessions/{id}/renegotiate` with `{sessionDescription:{type:"answer", sdp}}`. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/receive-a-call/index.md>
- `sip.call_connected` can arrive before the provider's ACK, and a call can go from pending
  straight to connected. **[CF-doc]** (webhooks and API pages above)
- If several devices are registered, all of them ring. The first `answerCall` wins; the others get
  `409 call_gone` and a `state: ended` event with `answered_elsewhere`. **[inferred]** Cloudflare's
  own rule is that the first accept or reject wins and a conflicting one returns `409`.
  **[CF-doc]** <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>

### 3.2 Outbound call

Cloudflare does not dial out, so this flow is **[inferred]** end to end. The backend has the
provider originate the PSTN leg and bridge it to the dial-in address with a `destination`
parameter that identifies the app-side call. Cloudflare sees an ordinary inbound INVITE; the
backend accepts it at once with the app's microphone track. The app-side contract after
`placeCall` is the same as for an inbound call.

```mermaid
sequenceDiagram
    autonumber
    participant App
    participant BE as Backend
    participant Prov as Provider
    participant CF as Cloudflare SFU
    participant Callee as Callee (PSTN)

    Note over App: start call service, Telecom addCall (outgoing), then local ringback
    Note over App: callId is a new UUID
    App->>BE: PUT /calls/{callId} {lineId, to}
    BE-->>App: 200 CallInfo (dialing)
    App->>BE: GET /calls/{callId}/events (WebSocket)
    App->>BE: POST /calls/{callId}/media {session publish, sdpOffer}
    BE->>CF: create session, publish the mic as a local track
    BE-->>App: {session publish, sdpAnswer}
    BE->>Prov: originate call to the callee, bridge to sipUri with destination = callId
    Prov->>Callee: ring
    Prov->>CF: INVITE to sipUri with destination = callId
    CF->>BE: webhook sip.incoming_call (destination = callId)
    BE->>CF: POST /sip/calls/{cfCallId}/accept with initialMixConfig = mic track
    BE->>CF: subscribe a new session to callsIngress
    BE-->>App: event media_offer {session subscribe, sdpOffer}
    App->>BE: POST /calls/{callId}/media/renegotiate
    Callee-->>Prov: answers
    Prov-->>BE: provider call-status callback (answered)
    BE-->>App: event state connected
    Note over App: Telecom setActive, ringback stops
```

Notes:

- `;destination=<value>` on the `sipUri` is the documented way to route one dial-in address to many
  targets. The value is 1 to 256 characters of letters, digits and `._~-`, Cloudflare echoes it in
  webhooks and call state, and the backend must check it against the values it issued (it is not
  proof of anything by itself). **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
  The app's `callId` is a UUID and fits that alphabet, so it can be the destination as it is.
- When the provider sends the INVITE (before or after the callee answers), and whether the app
  hears provider ringback or early media, depends on the provider. **[inferred]** The app plays
  local ringback until `state: connected`. **[app]**
- If the call service cannot start or Telecom refuses the call, the call ends as `failed` in the app
  and `placeCall` is never sent. **[app]**
- The 30 s accept window and the 30 s idle-track limit both apply: the backend should accept as
  soon as the INVITE arrives and the mic is published, and the app publishes right after
  `placeCall`.
- `409 line_busy` on `placeCall` when the line already has a call.
- The app repeats a `placeCall` without a definite answer up to three times. When it gives up, the
  answer is any other failure than `line_busy`, or the user hangs up first, it sends `hangupCall` for the
  same id; whichever of the two requests arrives
  first, no call stays up. **[app]**

### 3.3 Caller cancels, or nobody answers

```mermaid
sequenceDiagram
    participant Prov as Provider
    participant CF as Cloudflare SFU
    participant BE as Backend
    participant App

    Note over App: ringing (after 3.1 step 10)
    alt caller hangs up first
        Prov->>CF: CANCEL
        CF->>BE: webhook sip.call_ended (reason caller_cancelled)
        BE-->>App: event state ended, endReason caller_cancelled
    else decision window passes
        CF->>BE: webhook sip.call_ended (reason pending_timeout)
        BE-->>App: event state ended, endReason timeout
    end
    Note over App: stop ringing, Telecom disconnect (missed), missed-call entry and notification
    opt user taps Answer at the same moment
        App->>BE: POST /calls/{callId}/answer
        BE-->>App: 409 call_gone
        App->>BE: GET /calls/{callId} (for the endReason)
    end
```

- The provider can CANCEL while the call rings; Cloudflare answers `200` to the CANCEL and `487`
  to the INVITE. Documented end reasons are `caller_bye`, `pending_timeout`, `ack_timeout`,
  `caller_cancelled` and `setup_failed`. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/providers/index.md>,
  <https://developers.cloudflare.com/realtime/sfu/observability/sip/index.md>
- The app also stops ringing by itself when `ttlMs` from the push has passed, in case the
  socket cannot be opened. **[app]**

Suggested mapping from Cloudflare's reason to `CallEndReason` **[inferred]**:

| Cloudflare `reason` / situation | `endReason` |
|---|---|
| `caller_cancelled` | `caller_cancelled` |
| `pending_timeout` | `timeout` |
| `caller_bye` | `remote_hangup` |
| `ack_timeout`, `setup_failed` | `failed` |
| backend terminated after `hangupCall` | `local_hangup` |
| backend rejected after `declineCall` | `declined`, `busy` or `failed`, as sent |
| another device answered | `answered_elsewhere` (for the devices that did not answer) |

### 3.4 Decline

```mermaid
sequenceDiagram
    participant App
    participant BE as Backend
    participant CF as Cloudflare SFU
    participant Prov as Provider

    App->>BE: POST /calls/{callId}/decline {reason declined | busy | failed}
    BE->>CF: POST /sip/calls/{cfCallId}/reject {statusCode, reason}
    CF->>Prov: SIP error response
    BE-->>App: 204
    BE-->>App: event state ended, endReason declined | busy | failed
```

`reject` takes `statusCode` (400 to 699) and a single-line `reason`, both required; `486 Busy
Here` is Cloudflare's example. **[CF-doc]**
<https://developers.cloudflare.com/realtime/static/realtime-api-2024-05-21.yaml>
Using `603` for `declined`, `486` for `busy` and `480` for `failed` is this project's choice. **[inferred]** The app
sends `busy` by itself when a second call arrives while one is in progress. **[app]**

### 3.5 Hangup

```mermaid
sequenceDiagram
    participant Remote as Remote party
    participant Prov as Provider
    participant CF as Cloudflare SFU
    participant BE as Backend
    participant App

    alt app hangs up
        App->>BE: POST /calls/{callId}/hangup
        BE->>CF: POST /sip/calls/{cfCallId}/terminate {reason}
        CF->>Prov: BYE
        BE-->>App: 204
        BE-->>App: event state ended, endReason local_hangup
    else remote party hangs up
        Remote->>Prov: hang up
        Prov->>CF: BYE
        CF->>BE: webhook sip.call_ended (reason caller_bye)
        BE-->>App: event state ended, endReason remote_hangup
    end
    Note over App: close PeerConnections, Telecom disconnect, stop service
```

- `terminate` requires a `reason` and returns `409` on a call that is still pending; a pending
  call must be rejected instead. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/static/realtime-api-2024-05-21.yaml>
- For an outbound call that is still `dialing`, `hangupCall` cancels the provider leg (and
  terminates or rejects the Cloudflare call if it already exists). **[inferred]**
- The app sends `hangupCall` for an inbound call it has started to answer, also when
  `answerCall` has not reached the backend yet (the user hung up during media setup, the
  microphone could not be opened, `offerMedia` failed). The Cloudflare call is still pending
  then, so the backend must `reject` it; `hangupCall` on a pending inbound call is defined as a
  decline in the YAML. Otherwise the caller would hear ringback until the 30 s window ends.
  **[app]**
- `hangupCall` for a call the backend does not know yet is remembered, so that a `placeCall` that is
  still on its way does not dial (section 2).
- The backend should also close the SFU sessions it created for the call. **[inferred]**
- `hangupCall` is sent once and gets lost when the phone has no network or the app was stopped. The backend
  therefore ends a dialing or answered call by itself, with `failed`, when it has had neither a ping nor a
  connect on the call's event stream for 90 s: it releases both legs and frees the line. Otherwise the other
  party would stay connected to silence and the line would stay busy. The exact rule is at `callEvents` in the
  YAML. **[inferred]**

### 3.6 Hold and resume

Hold is local to the phone; the backend is not told. The app silences its microphone and turns off the
remote audio, whether the user pressed Hold or Telecom asked for it (for example because a SIM call was
answered). The other party hears silence. **[app]**

- Telecom requires the app to stop using the microphone and stop playing incoming media when
  `onSetInactive` returns, so nothing here may wait for a network.
  <https://developer.android.com/reference/kotlin/androidx/core/telecom/CallsManager>
- A hold that Telecom requests while the call is still being set up is remembered: the call then
  connects held. **[app]**
- While held or muted the app must keep sending RTP that encodes silence, because Cloudflare discards a
  track without incoming media packets after 30 s (section 5) and nothing would publish it again. The app
  therefore mutes inside the recorder (`JavaAudioDeviceModule.setMicrophoneMute`), which keeps recording
  and sends zeros. Disabling the WebRTC track is not enough: the libwebrtc build in use stops the recorder
  when every track is disabled, and no packets are sent. **[app]** That Cloudflare keeps a track that only
  carries encoded silence is untested. **[inferred]**
- SIP hold, re-INVITE and hold music are not documented by Cloudflare. Hold music would need a new
  operation and a provider feature or an extra published track.

### 3.7 DTMF

```mermaid
sequenceDiagram
    participant App
    participant BE as Backend
    participant Prov as Provider

    App->>BE: POST /calls/{callId}/dtmf {digits}
    alt provider can play digits on the PSTN leg
        BE->>Prov: provider call-control API (send digits)
        BE-->>App: 204
    else
        BE-->>App: 501 not_supported
        Note over App: keypad disabled for this call
    end
```

Cloudflare does not expose keypad events and answers SIP `INFO` with `405`. Its docs do not say
whether RFC 4733 telephone-events or in-band tones pass through in either direction. **[CF-doc]**
<https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>
The app sends one request per key press, in order. **[app]**
Digits from the app can only be injected by the provider on the PSTN leg **[inferred]**, and
digits pressed by the remote party never reach the app.

### 3.8 Inbound SMS/MMS

```mermaid
sequenceDiagram
    participant Sender as Sender (PSTN)
    participant Prov as Provider
    participant BE as Backend
    participant FCM
    participant App

    Sender->>Prov: SMS or MMS to the user's number
    Prov->>BE: messaging webhook (HTTP)
    Note over BE: verify signature, store message, fetch media
    BE->>FCM: message (high priority)
    FCM->>App: message {messageId}
    Note over App: enqueue the sync job
    App->>BE: GET /changes?since={cursor}
    BE-->>App: message, its conversation, new cursor
    Note over App: store in Room, show notification
    opt the user opens the thread
        App->>BE: GET /media/{mediaId} (attachments)
        App->>BE: POST /messages/{messageId}/read
    end
```

Provider side, for orientation (not part of this contract):

- Twilio posts a form-encoded webhook (`MessageSid`, `From`, `To`, `Body`, `NumMedia`,
  `MediaUrl{N}`, `MediaContentType{N}`).
  <https://www.twilio.com/docs/messaging/guides/webhook-request.md>
- Telnyx posts JSON with `event_type` `message.received`, `payload.type` `SMS` or `MMS`, and
  `payload.media[]` with `url` and `content_type`.
  <https://developers.telnyx.com/docs/messaging/messages/receive-message.md>

The push carries the message id only. The app holds no SMS permission and is not the default SMS app; these
messages never touch the device's SIM or SMS provider. **[app]**

### 3.9 Outbound SMS/MMS

```mermaid
sequenceDiagram
    participant App
    participant BE as Backend
    participant Prov as Provider
    participant FCM

    Note over App: message stored as queued under a new UUID, WorkManager job enqueued
    opt attachments
        App->>BE: POST /media (multipart, part "file")
        BE-->>App: 201 MediaRef {id}
    end
    App->>BE: PUT /messages/{messageId} {lineId, to[], text, mediaIds[]}
    BE->>Prov: provider messaging API (send)
    BE-->>App: 204
    App->>BE: GET /changes?since={cursor}
    Prov-->>BE: status callback (sent, delivered or failed)
    BE->>FCM: message (normal priority)
    FCM->>App: message {messageId}
    App->>BE: GET /changes?since={cursor}
```

- The app repeats `sendMessage` with the same id after a temporary failure, with backoff, until it gives
  up and shows the message as failed. Messages of one conversation are sent one after the other, in the
  order they were written. **[app]**
- `sendMessage` returns no message: the server's copy, its time and its status come through the feed, so
  there is one source for them and no race between a response and a status push.
- Sending a failed message again: a new id with `replaces`, see section 2.
- Twilio: `POST https://api.twilio.com/2010-04-01/Accounts/{AccountSid}/Messages.json` with `To`,
  a sender and `Body` or `MediaUrl`; status changes go to `StatusCallback`.
  <https://www.twilio.com/docs/messaging/api/message-resource.md>
- Telnyx: `POST https://api.telnyx.com/v2/messages` with `from`, `to`, `text`, and `media_urls`
  for MMS (needs an MMS-enabled number).
  <https://developers.telnyx.com/docs/messaging/messages/send-message.md>
- Both providers take media by URL, so `POST /media` has to produce something the provider can
  fetch. **[inferred]**

## 4. Endpoint to Cloudflare mapping (informative)

SIP API base: `https://rtc.live.cloudflare.com/v1/apps/{appId}/sip`, with
`Authorization: Bearer <APP_SECRET>`. **[CF-doc]**
<https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
The session paths (`/sessions/...`) are quoted from the receive-a-call page
(<https://developers.cloudflare.com/realtime/sfu/features/sip/receive-a-call/index.md>).

One-time setup, outside the app-facing API **[CF-doc]**:

- `POST /sip/configs` with `name` and `webhook {url, signingSecret}` returns `sipUri`
  (`sips:<username>@sip.rtc.live.cloudflare.com`), `username` and a one-time `password`.
- The provider routes the number to that URI with digest credentials. Cloudflare's Twilio guide
  uses a TwiML Bin with `<Dial answerOnBridge="true"><Sip username=... password=...>`;
  `answerOnBridge` keeps the PSTN caller hearing ringing until Cloudflare answers.
  <https://developers.cloudflare.com/realtime/sfu/features/sip/twilio/index.md>

| App-facing operation | Backend action at Cloudflare / provider | Status |
|---|---|---|
| `login`, `logout`, `getAccount`, `registerDevice` | None. Backend's own user, line and device store. | n/a |
| `getIceServers` | Backend's choice of STUN/TURN source; not covered by the research for this project. | **[inferred]** |
| FCM `incoming_call` | Triggered by webhook `sip.incoming_call`; `GET /sip/calls/{callId}` for `sipFrom` / `sipTo`; map `sipTo` or `destination` to a user and line. | **[CF-doc]** for the calls, **[inferred]** for the push |
| `offerMedia` (`publish`) | Create an SFU session and publish the app's offer as a local audio track; keep `sessionId` and `trackName`. The receive-a-call page says to publish the mic as a local track and save both; the exact request is in the general SFU API reference. | **[CF-doc]** |
| `answerCall` | `POST /sip/calls/{callId}/accept` with `{initialMixConfig:{inputs:[{sessionId, trackName}]}}`. A conflicting earlier decision returns `409`, which maps to `409 call_gone`. | **[CF-doc]** |
| event `media_offer` | Once the call is CONNECTED (`sip.call_connected`, or polling), read `callsIngress {sessionId, trackName}` from `GET /sip/calls/{callId}`; `POST /sessions/new`; `POST /sessions/{subId}/tracks/new` with `{tracks:[{location:"remote", sessionId, trackName}]}`; forward the returned offer. | **[CF-doc]** |
| `renegotiateMedia` | `PUT /sessions/{subId}/renegotiate` with `{sessionDescription:{type:"answer", sdp}}`, once per session; a repeated answer from the app is not forwarded. | **[CF-doc]** |
| `declineCall` | `POST /sip/calls/{callId}/reject` with `{statusCode, reason}`. | **[CF-doc]**; the 603/486 choice is **[inferred]** |
| `hangupCall` | `POST /sip/calls/{callId}/terminate` with `{reason}` (connected call); `reject` if still pending (the app does send `hangupCall` for a pending inbound call it began to answer); cancel the provider leg for an outbound call that has not reached Cloudflare. | **[CF-doc]** for terminate/reject, **[inferred]** for the provider leg |
| `sendDtmf` | Provider call-control API on the PSTN leg, or `501`. Nothing at Cloudflare. | **[inferred]** |
| `placeCall` | Provider originates the PSTN leg and bridges it to `sipUri;destination=<callId>`; then as inbound with immediate accept. | **[inferred]**; `destination` itself is **[CF-doc]** |
| `getCall`, calls in `getChanges` | Backend's own call records, reconciled with `GET /sip/calls/{callId}` (`status`, `answeredAtMs`, `connectedAtMs`, `terminatedAtMs`, `terminatedReason`). | **[CF-doc]** for the fields |
| event `state` | Webhooks `sip.call_connected` and `sip.call_ended` (optional `reason`), plus provider call-status callbacks for the PSTN leg of outbound calls. | **[CF-doc]** for webhooks, **[inferred]** for provider callbacks |
| messaging and media operations | Provider messaging HTTP API and webhooks only. Cloudflare is not involved. | provider docs, section 3.8 and 3.9 |

Cloudflare call status to `CallState` **[inferred]** (statuses are **[CF-doc]**):

| Cloudflare `status` | `CallState` |
|---|---|
| `SIP_CALL_STATUS_PENDING` | `ringing` (inbound) or `dialing` (outbound, auto-accepted) |
| `SIP_CALL_STATUS_ACCEPTED` | `connecting` |
| `SIP_CALL_STATUS_CONNECTED` | `connected` for inbound; for outbound only once the provider reports that the callee answered |
| `SIP_CALL_STATUS_TERMINATED` | `ended` |

Backend error handling toward Cloudflare **[CF-doc]**: SIP API errors are
`{errorCode, errorDescription}`. If `accept`, `reject` or `terminate` times out or returns `503`,
read `GET /sip/calls/{callId}` before retrying; the first decision wins.
<https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>

## 5. Timing budget

| Budget | Value | Source |
|---|---|---|
| Accept or reject a pending call | 30 s "by default"; the docs show no way to change it; ends sooner if the caller hangs up | <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md> |
| Provider ACK after answer | 32 s, else the call ends with `ack_timeout` | same page and <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md> |
| Published track with no media packets | garbage-collected after 30 s | <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md> |
| SFU API rate | 50 requests per second per session | same page |
| Webhook delivery | up to 3 attempts within 20 s of event creation, 5 s timeout each; retried on network error, timeout, 408, 429, 5xx; not on 3xx or other 4xx | <https://developers.cloudflare.com/realtime/sfu/features/sip/webhooks/index.md> |
| Webhook retry and the decision window | a retry does not restart the 30 s window; `sip.incoming_call` retries stop once the call is decided or the caller hangs up | same page |
| Webhook timestamp tolerance | Cloudflare's sample verifier rejects timestamps more than 300 s off | same page |
| Call without a sign of life from the app | ended by the backend after 90 s. The app pings every 20 s, notices a dead stream within 40 s and gives up 15 s later | this contract, section 3.5 |
| Telecom `addCall` to CallStyle notification | 5 s | <https://developer.android.com/develop/connectivity/telecom/voip-app/telecom> |
| Telecom callbacks (`onAnswer`, `onDisconnect`, `onSetActive`, `onSetInactive`) | 5 s each | <https://developer.android.com/reference/kotlin/androidx/core/telecom/CallsManager> |

Consequences for the contract:

- The 30 s window is the whole budget for webhook delivery, the call-state lookup, FCM delivery,
  device wake-up, the start of the call service, ringing, the user's reaction, `offerMedia` and
  `answerCall`. The backend sets `ttlMs` in `incoming_call` to the time left in the window when
  it sends the push, minus its own safety margin for the accept round trip.
  **[inferred]**
- The app publishes the microphone at answer time, not at ring time, to stay clear of the idle
  track limit. The cost is that `offerMedia` plus `answerCall` happen after the user's tap, inside
  the same window.
- The backend must answer the webhook quickly (5 s timeout) and do the FCM send without blocking
  the acknowledgement.

## 6. Security notes

- **App Secret**: lives only in the backend. The app never talks to the SFU HTTP API; it only
  exchanges SDP through `offerMedia` / `renegotiateMedia`. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
- **Webhook authenticity**: verify every Cloudflare webhook. HMAC-SHA256 over
  `<Webhook-Id>.<Webhook-Timestamp>.` followed by the raw body; the key is the UTF-8 text of the
  64-character `webhook.signingSecret` (do not hex-decode the key); the header is
  `Webhook-Signature: v1=<64 lowercase hex>`. `Webhook-Id` is stable across retries, so it also
  serves for deduplication. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/webhooks/index.md>
- **`destination` is not authentication**: check it against values the backend issued before it
  selects a user or a track. **[CF-doc]** (API page)
- **SIP leg media is not encrypted**: signalling is TLS with digest auth, media between provider
  and Cloudflare is plain RTP/AVP; a provider that requires SRTP cannot connect. The WebRTC leg
  between app and SFU is ordinary WebRTC. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/providers/index.md>
- **Caller identity** is only the raw SIP `From` and `To` headers. No display name,
  P-Asserted-Identity or STIR/SHAKEN data is documented, so `from` and `displayName` in this API
  are only as trustworthy as the provider's headers and the backend's own lookup. **[CF-doc]**
  for the absence.
- **App token**: one opaque token per device, revocable on its own; store only a hash of it on the
  server. A `401` on any operation signs the user out: the app shows the login screen and deletes the
  user's messages, call history, media files and queued sends; entries in the system call log belong to
  the system and stay. Nothing else signs the user out: `403`, `404`, `408`, `429` and `5xx` keep the
  session. Data left behind by a session that ended without a completed logout is deleted at the next
  start, and at the latest before the next login, which fails if that is not possible. **[app]** The WebSocket is authenticated with
  the same header on the upgrade request, not with a token in the URL.
- **Conversation ids** contain phone numbers. They appear in response bodies only, never in a URL or a
  push; treat them like numbers in logs.
- **Push content**: `message` pushes carry the message id only: no text, and no conversation id, because
  that contains the other party's number. `incoming_call` carries the caller's
  number because the app must ring without a round trip.
- **Provider webhooks** (messaging, call status) need the provider's own signature check. The
  schemes were not verified for this project.
- **Client-chosen ids** are scoped to the user: an id that belongs to somebody else is refused with
  `400`, and reveals nothing about that call or message.

## 7. Known limits

From Cloudflare's documentation:

- Beta. During the beta an SFU upgrade can interrupt an active SIP call and the caller must dial
  again. <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>
- Inbound only: no dial-out, no phone registration (REGISTER), no phone numbers. Outbound calls in
  this design depend on the provider (section 3.2).
- No keypad events; SIP `INFO` (DTMF) and `REFER` (transfer) return `405`.
- SIP leg codecs: one `sendrecv` audio stream, G.711 PCMA or PCMU at 8 kHz; no video; a public
  IPv4 media endpoint is required.
  <https://developers.cloudflare.com/realtime/sfu/features/sip/providers/index.md>
- 10 dial-in addresses per SFU app by default; the caller's mix takes at most 32 tracks, all from
  the same SFU app as the call.
- SIP hold, re-INVITE, session timers, early media and custom ringback are not documented.
- SIP MESSAGE, SMS and MMS are not mentioned anywhere in the SIP documentation.
- Only Twilio has a setup guide; Telnyx is named in the announcement.
  <https://developers.cloudflare.com/changelog/post/2026-12-16-sip-dial-in/index.md>

Of this design:

- Outbound calling, DTMF through the provider, multi-device ringing and the
  reason mappings are inferred and untested against a real backend.
- Hold is silence for the other party; there is no hold music. `sendDtmf` may answer `501`; the keypad
  is then disabled for the call.
- A phone that receives the push but cannot open the event stream rings until `ttlMs` has passed, also
  when the caller has given up.
- Emergency calls are not supported. The app refuses the numbers Android reports as emergency
  numbers and never sends them to `placeCall`. A device without telephony reports none, so the
  backend should reject emergency numbers as well.
- One call at a time per app instance. A second inbound call is declined as `busy` and shown as
  missed; a second outgoing call is not placed.
- Voicemail, call transfer, conference calls, group-MMS semantics beyond a participant list, and
  RCS are out of scope.
- The app is a self-managed Telecom app: it is not a calling account in the stock Phone app, not the
  default Phone app and not the default SMS app. It needs Android 17 or later. See
  [`DEVICE_TEST.md`](../android/docs/DEVICE_TEST.md) for what has to be checked on hardware.

## 8. Provider notes (informative)

Target provider: **Telnyx**. Twilio is a possible second provider. Nothing here changes the
app-facing contract; it describes how a backend can satisfy it. Neither Telnyx nor Cloudflare
documents this pairing, so everything in this section needs a live test. **[inferred]** marks
steps that combine documented pieces in a way no document describes.

### 8.1 Telnyx: inbound, parked at the provider

Parking the call at Telnyx moves ringing off Cloudflare, so the 30 s Cloudflare decision window
(section 5) only has to cover the accept round trip after the user has already answered.

1. The number is assigned to a Telnyx Voice API (Call Control) application. Telnyx sends
   `call.initiated` (`direction: incoming`, `state: parked`) to the backend before the call is
   answered. <https://developers.telnyx.com/docs/voice/programmable-voice/voice-api-webhooks.md>
2. The backend issues no command yet. "The caller hears ringback, and the call waits for a Call
   Control command from your back end."
   <https://developers.telnyx.com/docs/voice/webrtc/guides/server-call-control.md>
3. The backend creates the call record and sends the `incoming_call` push with caller ID taken
   from the Telnyx webhook. `ttlMs` is the backend's own ring policy, not
   Cloudflare's window. **[inferred]**
4. The app answers: `POST /calls/{callId}/media`, then `POST /calls/{callId}/answer`.
5. On `answer`, the backend issues Telnyx `transfer` on the parked leg to the SFU `sipUri` with
   `;destination=<callId>`. Parameters: `sip_auth_username`, `sip_auth_password`,
   `sip_transport_protocol: "TLS"`, `media_encryption: "disabled"`,
   `preferred_codecs: "PCMU,PCMA"`, `timeout_secs`.
   <https://developers.telnyx.com/api-reference/call-commands/transfer-call>
6. Cloudflare posts `sip.incoming_call` with that `destination`; the backend accepts at once with
   the app's microphone track in `initialMixConfig`, then sends `media_offer` as in section 3.1.
   **[inferred]**
7. `answer` returns once the accept succeeded. If the Telnyx leg is gone (`call.hangup` before
   step 5), `answer` returns `409 call_gone`.
8. Decline or timeout: the backend hangs up or rejects the parked Telnyx leg; Cloudflare never
   sees the call. Caller hangs up while parked: Telnyx `call.hangup` → `state: ended` event with
   `caller_cancelled`.

Without parking, the number can instead be routed straight to the SFU `sipUri` and the flow is
exactly section 3.1, bounded by the 30 s window.

### 8.2 Telnyx: outbound, DTMF, messaging

- **Outbound** (`PUT /calls/{callId}`): Telnyx `Dial` (`POST /v2/calls`) to the PSTN number; on
  `call.answered`, `transfer` that leg to the SFU `sipUri;destination=<callId>` with the
  parameters from 8.1 step 5, and auto-accept the resulting `sip.incoming_call`. The app plays
  local ringback until the `connected` state event. **[inferred]**
  <https://developers.telnyx.com/api-reference/call-commands/dial>
- **DTMF** (`POST /calls/{callId}/dtmf`): Telnyx `send_dtmf` with `digits`; `duration_millis`
  is 100–500, default 250. "Sends DTMF tones from this leg. DTMF tones will be heard by the other
  end of the call." Which `call_control_id` reaches the PSTN party on a transferred call is not
  documented. <https://developers.telnyx.com/api-reference/call-commands/send-dtmf>
- **Line country**: Telnyx returns `country_iso_alpha2` for each number; it is `Line.countryIso`.
  <https://developers.telnyx.com/api-reference/phone-number-configurations/list-phone-numbers.md>
- **SMS/MMS**: `message.received` webhook in, `POST /v2/messages` out (sections 3.8, 3.9). The
  number needs a messaging profile in addition to the voice application.

### 8.3 Telnyx: not documented, test first

- How long a parked, unanswered inbound call keeps ringing before Telnyx or the originating
  carrier ends it. Telnyx's own guide lists this as open. Related application settings:
  `first_command_timeout` (default `false`), `first_command_timeout_secs` (default 30).
  <https://developers.telnyx.com/api-reference/call-control-applications/create-a-call-control-application>
- Whether Telnyx's TLS handshake sends SNI `sip.rtc.live.cloudflare.com`. Cloudflare records a
  failure of this kind with another provider.
  <https://developers.cloudflare.com/realtime/sfu/features/sip/providers/index.md>
- Whether `to` accepts a `sips:` URI, or needs `sip:` with `sip_transport_protocol: "TLS"`.
- Whether the Telnyx media endpoint offered to Cloudflare is a public IPv4 address with plain
  `RTP/AVP`, as Cloudflare requires.
- `send_dtmf` on a transferred (bridged) leg.

### 8.4 Twilio as second provider

- **Routing**: Cloudflare's guide uses a TwiML `<Dial answerOnBridge="true"><Sip username=…
  password=…>sip:…@sip.rtc.live.cloudflare.com;transport=tls</Sip></Dial>`; a paid account is
  required. <https://developers.cloudflare.com/realtime/sfu/features/sip/twilio/index.md>
- **No parking equivalent found**: Twilio caps call webhooks at 15 s, so the backend cannot hold
  the caller while the app wakes by delaying TwiML. Use the direct flow (section 3.1) and its
  30 s window. <https://www.twilio.com/docs/usage/webhooks/webhooks-connection-overrides>
- **DTMF**: no documented API to send digits into an in-progress `<Dial>` bridge. A Twilio
  backend should answer `501 not_supported` on `/dtmf` unless it uses a different call topology.
- **SMS/MMS**: as in sections 3.8 and 3.9.
