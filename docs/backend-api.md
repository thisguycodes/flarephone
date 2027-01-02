# Backend API guide

Companion to [`backend-api.yaml`](backend-api.yaml), which is the whole contract: endpoints, ids,
repeated requests, errors, event stream, queue, sealing and pushes are defined there and not repeated
here. This document has what the YAML cannot say: how a call runs across all parties, what the
backend is expected to do at Cloudflare and at the phone provider, and which limits it must meet.
The backend is in [`backend/`](../backend/README.md). For now it has a demo in place of the phone provider: what
is said here about Telnyx and Cloudflare's SIP feature describes the plan.

- **[CF-doc]**: stated by Cloudflare's documentation (URL given). Read on 2026-12-18; the SIP
  feature was announced as a beta on 2026-12-17.
- **[inferred]**: a design choice of this project. Not a documented Cloudflare or provider recipe
  and not tested against a real backend.
- **[app]**: behaviour of this app.

## 1. Shape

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
- Cloudflare's SIP leg only receives calls. It does not provide numbers, dial out, register phones or
  expose keypad events, and its SIP pages mention neither waking a phone nor SMS or MMS. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/index.md>,
  <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>

The app holds at most one call at a time: a second inbound call is declined as `busy`. **[app]**

## 2. Rules for media and pushes

- **Two sessions.** The app offers the one with the microphone in `placeCall` or `answerCall`; the backend
  offers the other one, with the caller's audio, through a `media_offer` event. Cloudflare documents the two
  directions as separate sessions.
- **Repeated requests.** The backend keeps the SDP answer of `placeCall` and `answerCall` and returns it to a
  repeat. It must not forward a repeated `answerMedia`: "a repeated answer can
  fail after the first succeeds". **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/concepts/negotiation/>
- **Addresses.** The app signals no ICE candidates and uses no STUN or TURN server, so the media server
  must have publicly reachable candidates in its own SDP and accept connectivity checks from addresses it
  has not been told about. Cloudflare's echo example sends its offer without candidates **[CF-doc]**
  <https://github.com/cloudflare/realtime-examples/blob/main/echo/index.html>. On a network that blocks
  UDP a call fails after 20 s without media. **[app]**
- **Change of network.** WebRTC moves the call between Wi-Fi and mobile data without signalling, also in
  the middle of a call. Whether the SFU follows is not documented and untested. **[inferred]** There is no
  ICE restart.
- **Codecs.** A telephone caller's audio arrives as G.711 (PCMA or PCMU), that of the demo as Opus; tracks
  mixed to the caller may be Opus, PCMA or PCMU. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/receive-a-call/index.md>
- **Silence must keep flowing.** Cloudflare discards a track without incoming media packets after 30 s, and
  nothing would publish it again. While muted or on hold the app therefore keeps sending RTP that encodes
  silence, by muting inside the recorder: with every track disabled, the libwebrtc build in use would stop
  recording and send nothing. **[app]** That Cloudflare keeps a track that only carries silence is untested.
  **[inferred]**
- **Hold** is local to the phone and the backend is not told: the other party hears silence. SIP hold,
  re-INVITE and hold music are not documented by Cloudflare.
- **A call push needs high priority.** Ringing needs a foreground service, and a high-priority FCM message
  is what lets a background app start one.
  <https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start>
- **Several devices** on one account all ring. The first `answerCall` wins; the others get `409 call_gone` and
  a `state: ended` event with `answered_elsewhere`. The first *decline* ends the call for all of them. **[inferred]**

## 3. Sequences

`CF` is the Cloudflare Realtime SFU, addressed at `https://rtc.live.cloudflare.com/v1/apps/{appId}`;
`cfCallId` is its call id from the webhook. The app-facing `callId` is the app's UUID for an outbound call
and the backend's own id for an inbound one; the backend keeps the mapping, and provider or Cloudflare ids
never reach the app.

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
    Note over BE: seal call_started once per device, store and number it
    BE->>FCM: entry push (high priority, ttl 0)
    FCM->>App: call_started with the caller's number, sealed for this device
    Note over App: start call service, Telecom addCall (incoming), then ring
    App->>BE: GET /calls/{callId}/events (WebSocket)
    BE-->>App: state ringing (first frame: the current state)
    Note over App: user answers on the app's screen or notification
    App->>BE: POST /calls/{callId}/answer {sdpOffer}
    BE->>CF: create session, publish the mic as a local track
    CF-->>BE: SDP answer, sessionId, trackName
    BE->>CF: POST /sip/calls/{cfCallId}/accept with initialMixConfig = mic track
    CF-->>BE: call state (ACCEPTED or CONNECTED)
    BE-->>App: 200 {sdpAnswer}
    CF->>Prov: 200 OK
    Prov->>CF: ACK, caller audio as G.711 RTP
    CF->>BE: webhook sip.call_connected
    BE-->>App: event state connected
    BE->>CF: GET /sip/calls/{cfCallId}
    CF-->>BE: status CONNECTED, callsIngress {sessionId, trackName}
    BE->>CF: POST /sessions/new
    BE->>CF: POST /sessions/{subId}/tracks/new (remote callsIngress track)
    CF-->>BE: SDP offer
    BE-->>App: event media_offer {sdpOffer}
    App->>BE: POST /calls/{callId}/media/answer {sdpAnswer}
    BE->>CF: PUT /sessions/{subId}/renegotiate (answer)
    Note over App: two-way audio
    Note over BE: when it ends: call_ended into every queue
```

- Webhooks omit `sipFrom`, `sipTo` and `callsIngress`, so the backend reads the call state before it can
  push the caller's number. Returning `204` only acknowledges delivery. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/webhooks/index.md>
- The microphone is published only when the user answers, because of the 30 s limit for a silent track.
- Putting the mic in `initialMixConfig` makes the caller hear the app; subscribing to `callsIngress` makes
  the app hear the caller. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/index.md>
- `callsIngress` is documented for a call in `SIP_CALL_STATUS_CONNECTED` and absent from webhooks, so the
  backend reads it from `GET /sip/calls/{callId}` once the call is connected and sends `media_offer` then.
  The app handles both orders of `state connected` and `media_offer`. **[CF-doc]** for the field,
  **[inferred]** for the ordering. <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
- `sip.call_connected` can arrive before the provider's ACK, and a call can go from pending straight to
  connected. **[CF-doc]** (same pages)

### 3.2 Outbound call

Cloudflare does not dial out, so this flow is **[inferred]** end to end. The backend has the
provider originate the PSTN leg and bridge it to the dial-in address with a `destination`
parameter that identifies the app-side call. Cloudflare sees an ordinary inbound INVITE; the
backend accepts it at once with the app's microphone track.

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
    App->>BE: PUT /calls/{callId} {lineId, to, sdpOffer}
    BE->>CF: create session, publish the mic as a local track
    BE-->>App: 200 {sdpAnswer}
    Note over BE: call_started into every queue, pushed also to the calling phone
    App->>BE: GET /calls/{callId}/events (WebSocket)
    BE->>Prov: originate call to the callee, bridge to sipUri with destination = callId
    Prov->>Callee: ring
    Prov->>CF: INVITE to sipUri with destination = callId
    CF->>BE: webhook sip.incoming_call (destination = callId)
    BE->>CF: POST /sip/calls/{cfCallId}/accept with initialMixConfig = mic track
    BE->>CF: subscribe a new session to callsIngress
    BE-->>App: event media_offer {sdpOffer}
    App->>BE: POST /calls/{callId}/media/answer {sdpAnswer}
    Callee-->>Prov: answers
    Prov-->>BE: provider call-status callback (answered)
    BE-->>App: event state connected
    Note over App: Telecom setActive, ringback stops
```

- `;destination=<value>` on the `sipUri` routes one dial-in address to many targets: 1 to 256 characters of
  letters, digits and `._~-`, echoed in webhooks and call state. The app's `callId` fits as it is. The backend
  must check the value against those it issued; it proves nothing by itself. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/features/sip/api/index.md>
- When the provider sends the INVITE, before or after the callee answers, depends on the provider. The app
  plays its own ringback until `state: connected`. **[app]**
- The 30 s accept window and the 30 s idle-track limit both apply: accept as soon as the INVITE arrives and
  the mic is published.

### 3.3 How a call ends

| Cloudflare `reason` / situation | `endReason` |
|---|---|
| `caller_cancelled` | `caller_cancelled` |
| `pending_timeout` | `timeout` |
| `caller_bye` | `remote_hangup` |
| `ack_timeout`, `setup_failed` | `failed` |
| `hangupCall` with a `reason` | `declined`, `busy` or `failed`, as sent |
| `hangupCall` without one | `local_hangup`; `declined` if the call was still ringing |
| another device answered | `answered_elsewhere` (for the devices that did not answer) |

The mapping is **[inferred]**; the reasons are **[CF-doc]**
<https://developers.cloudflare.com/realtime/sfu/observability/sip/index.md>.

- **Decline**: `reject` takes `statusCode` (400 to 699) and a single-line `reason`, both required.
  **[CF-doc]** <https://developers.cloudflare.com/realtime/static/realtime-api-2024-05-21.yaml>
  This project uses `603` for `declined` (and without a reason), `486` for `busy` and `480` for `failed`.
  **[inferred]**
- **Hang up**: `terminate` requires a `reason` and answers `409` on a call that is still pending; that one must
  be rejected instead. **[CF-doc]** (same page) For an outbound call that is still `dialing`, `hangupCall`
  cancels the provider leg, and terminates or rejects the Cloudflare call if it exists. **[inferred]**
- The backend does not close the SFU sessions of a call: the app closes its connections, and Cloudflare drops a
  track without packets after 30 s. **[CF-doc]**
  <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>
- **Keypad**: Cloudflare answers SIP `INFO` with `405`, and does not say whether RFC 4733 events or in-band
  tones pass. Digits can only be injected by the provider on the PSTN leg; digits the remote party presses
  never reach the app. **[inferred]**

### 3.4 Messages and the queue

Nothing the app stores is kept readable at the backend. Each change is sealed for every device of the user
and waits in that device's queue until the device has stored it. A message is sealed in two parts, so that a locked phone can
tell who has written, but not show the text.

```mermaid
sequenceDiagram
    autonumber
    participant Prov as Provider
    participant BE as Backend
    participant FCM
    participant App

    Prov->>BE: webhook: message received
    Note over BE: verify, seal once per device, store sealed, number it
    BE-->>Prov: 200
    BE->>FCM: entry push with the same sealed entry
    FCM->>App: {number, previous, entry, content}
    alt previous is the last number the app has
        Note over App: open the entry, store, announce. The content waits until the phone is unlocked
    else something is missing
        App->>BE: POST /queue {after}
        BE-->>App: entries
    end
    Note over App: download the files, if there are any
    App->>BE: POST /queue/confirm {number}
    Note over BE: delete the entries up to number
```

- **Inbound**: verify the signature of the webhook, seal, store, answer it, push. A message with files is
  sealed at once. Its entry gets its number when all files are fetched and encrypted, or after one hour without
  the missing ones. Until then the backend keeps the address of each file only encrypted.
- **Outbound**: `PUT /messages/{messageId}` seals the message for every device and hands it to the provider
  within the request. The sending device gets its entry in the reply, the others by push. Each status report
  of the provider becomes a `status` entry with its attempt. So does a repeated request of a device that has no entry
  of the message, for example because Android has copied the waiting text to a new phone.
- **Calls** become an entry when they start and another one when they end. Only the first has the number, so the
  backend keeps no copy of it: the number goes to the provider within the request, and a repeated `placeCall`
  carries it again. **Read marks** become an entry when a device reports them, **lines** when they
  change, a queue is new, or a device reads from 0.
- **New phone**: its queue starts with the sign-in. The backend has no history to give; that comes from another
  phone of the user, in an encrypted file that the backend never sees. `login` says whether there is such a phone, and
  `publicKeys` has the key to encrypt for.
- Number and entry are written in one step for each device, so that entries appear in the order of their
  numbers.
- Telnyx posts JSON with `event_type` `message.received` and `payload.media[]` (`url`, `content_type`), and
  sends with `POST https://api.telnyx.com/v2/messages` (`from`, `to`, `text`, `media_urls`).
  <https://developers.telnyx.com/docs/messaging/messages/receive-message.md>,
  <https://developers.telnyx.com/docs/messaging/messages/send-message.md>
- It takes media by URL, so the files of an outgoing message must be readable for it for a short time.
  **[inferred]**

### 3.5 What the backend keeps, and for how long

| What | Readable for the backend | Until |
|---|---|---|
| Entry with its files | no; only its number, key ids, date, `type`, and the id of a message | the device confirms it, 30 days after its arrival at most |
| Id, attempt and status of a sent message | yes | 30 days |
| File of an outgoing message, for the provider | no; the one-time key is only in the address given to the provider | the final status, 2 hours at most |
| Call: id, line, state, times, the device that has it, ids at the SFU, SHA-256 of the app's media answer. No number | yes | 1 hour after its end, for a late `callEvents` |
| SDP that Cloudflare made for a call | yes | the call ends |
| Device: id, hashes of its tokens, public keys, push address, last number | yes | it signs out, 30 days after its last contact at most |
| User and lines | yes | the user is removed |

- Cloudflare can take the database of a person back to any point of the
  past 30 days **[CF-doc]** <https://developers.cloudflare.com/durable-objects/api/sqlite-storage-api/>. So a
  deleted entry, still sealed, can exist for up to 60 days after its arrival.
- The provider keeps its own records of messages and calls, which the sealing does not change.
- The running code sees every message for a moment, and so could whoever can change that code.

## 4. What the backend does at Cloudflare and the provider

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
| `login`, `renewToken`, `logout`, `publicKeys` | None. Google's public keys verify the ID token of `login`, and Google Play decodes its integrity token; the rest is the backend's own user and device store. | n/a |
| `readQueue`, `confirmQueue`, `downloadFile`, `markRead` | None. The backend's own store of sealed entries. | n/a |
| Push of an inbound `call_started` | Triggered by webhook `sip.incoming_call`; `GET /sip/calls/{callId}` for `sipFrom` / `sipTo`; map `sipTo` or `destination` to a user and line. | **[CF-doc]** for the calls, **[inferred]** for the push |
| `placeCall` and `answerCall`, first step | Create an SFU session and publish the app's offer as a local audio track; keep `sessionId` and `trackName`. The receive-a-call page says to publish the mic as a local track and save both; the exact request is in the general SFU API reference. | **[CF-doc]** |
| `answerCall`, second step | `POST /sip/calls/{callId}/accept` with `{initialMixConfig:{inputs:[{sessionId, trackName}]}}`. A conflicting earlier decision returns `409`, which maps to `409 call_gone`. | **[CF-doc]** |
| event `media_offer` | Once the call is CONNECTED (`sip.call_connected`, or polling), read `callsIngress {sessionId, trackName}` from `GET /sip/calls/{callId}`; `POST /sessions/new`; `POST /sessions/{subId}/tracks/new` with `{tracks:[{location:"remote", sessionId, trackName}]}`; forward the returned offer. | **[CF-doc]** |
| `answerMedia` | `PUT /sessions/{subId}/renegotiate` with `{sessionDescription:{type:"answer", sdp}}`, once per call; a repeated answer from the app is not forwarded. | **[CF-doc]** |
| `hangupCall` | Pending: `POST /sip/calls/{callId}/reject` with `{statusCode, reason}`. Connected: `POST /sip/calls/{callId}/terminate` with `{reason}`. An outbound call that has not reached Cloudflare: cancel the provider leg. | **[CF-doc]** for reject and terminate, **[inferred]** for the status codes and the provider leg |
| `sendDtmf` | Provider call-control API on the PSTN leg, or `501`. Nothing at Cloudflare. | **[inferred]** |
| `placeCall`, second step | Provider originates the PSTN leg and bridges it to `sipUri;destination=<callId>`; then as inbound with immediate accept. | **[inferred]**; `destination` itself is **[CF-doc]** |
| `call_started` and `call_ended` entries | Backend's own record of the live call, reconciled with `GET /sip/calls/{callId}` (`status`, `answeredAtMs`, `connectedAtMs`, `terminatedAtMs`, `terminatedReason`). | **[CF-doc]** for the fields |
| event `state` | Webhooks `sip.call_connected` and `sip.call_ended` (optional `reason`), plus provider call-status callbacks for the PSTN leg of outbound calls. | **[CF-doc]** for webhooks, **[inferred]** for provider callbacks |
| `sendMessage`, `message` and `status` entries | Provider messaging HTTP API and webhooks only. Cloudflare is not involved. | provider docs, section 3.4 |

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
| Call without a sign of life from the app | ended by the backend after 90 s. The app sends the text `ping` every 20 s, notices a dead stream within 40 s and gives up 15 s later | `callEvents` in the YAML |
| Unanswered outbound call | ended by the backend after 90 s, unless the provider reports `timeout` before | `placeCall` in the YAML |
| From the answer of either side until both are connected | 20 s, then `failed`; until then the backend asks the SFU for the sound every second | `answerCall` in the YAML |
| Telecom `addCall` to CallStyle notification | 5 s | <https://developer.android.com/develop/connectivity/telecom/voip-app/telecom> |
| Telecom callbacks (`onAnswer`, `onDisconnect`, `onSetActive`, `onSetInactive`) | 5 s each | <https://developer.android.com/reference/android/telecom/CallControlCallback> |

Consequences for the contract:

- The 30 s window is the whole budget for webhook delivery, the call-state lookup, FCM delivery,
  device wake-up, the start of the call service, ringing, the user's reaction and `answerCall`. The app
  rings for a fixed 30 s from the arrival of the push, so it can ring a little longer than Cloudflare waits;
  the `ended` event stops it. **[inferred]**
- The app publishes the microphone at answer time, not at ring time, to stay clear of the idle
  track limit. The cost is that creating the session happens after the user's tap, inside the same window.
- The backend must answer the webhook quickly (5 s timeout) and do the FCM send without blocking
  the acknowledgement.

## 6. Security notes

- **App Secret**: lives only in the backend. The app never talks to the SFU HTTP API; it only
  exchanges SDP through `placeCall`, `answerCall` and `answerMedia`. **[CF-doc]**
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
  P-Asserted-Identity or STIR/SHAKEN data is documented, so `from` in this API
  is only as trustworthy as the provider's headers and the backend's own lookup. **[CF-doc]**
  for the absence.
- **Sign-in** is only with Google. The checks of the ID token are in the YAML; the client id in `aud` is
  public, so the list of allowed domains is what keeps strangers out.
- **App token**: one chain per device, replaced about daily while the phone is in use, valid for 30 days
  otherwise. The app makes each next token itself, so a lost reply does no harm. Use of an old copy ends the
  chain. Store only hashes; check and write a renewal in one step.
- **Play Integrity** is asked for only at sign-in, where the user is present. At a renewal, an outage of
  Google Play would sign phones out in their sleep. The backend does not ask for it yet: until then the list of
  allowed users is the gate.
- **Sealing**: the backend holds only public keys, so its store cannot be read with what is in it. Every
  device has its own two key pairs and makes new ones after 7 days. Two seals for each message and device are pure
  CPU time: watch it once people have many devices. A Worker can seal with npm `hpke` 1.1.10 and the
  compatibility flag `webcrypto_modern_algorithms`; `sealing-vector.json` was made that way in the
  local Workers runtime. Not tested in a deployed Worker.
- **Phone numbers** are in request bodies and in sealed entries, which are also pushed, because the app must
  ring without a round trip. They are never in a URL, a log or, readable, in the database.
- **Provider webhooks** (messaging, call status) need the provider's own signature check. The
  schemes were not verified for this project.

## 7. Known limits

From Cloudflare's documentation:

- Beta. During the beta an SFU upgrade can interrupt an active SIP call and the caller must dial
  again. <https://developers.cloudflare.com/realtime/sfu/platform/limits/index.md>
- SIP leg: one `sendrecv` audio stream, G.711 at 8 kHz; no video; no `REFER` (transfer); a public
  IPv4 media endpoint is required.
  <https://developers.cloudflare.com/realtime/sfu/features/sip/providers/index.md>
- 10 dial-in addresses per SFU app by default; the caller's mix takes at most 32 tracks, all from
  the same SFU app as the call.
- SIP session timers, early media and custom ringback are not documented.

Of this design:

- Outbound calling, DTMF through the provider, ringing on several devices and the reason mappings are
  inferred and untested against a real backend.
- A phone that receives the push but cannot open the event stream rings for the whole 30 s, also when the
  caller has given up.
- Emergency calls are not supported. The app never sends the numbers Android reports as emergency numbers,
  but a device without telephony reports none, so the backend refuses them as well: `to` of a call must start with
  a `+`.
- Voicemail, call transfer, conference calls and RCS are out of scope.

## 8. Telnyx (informative)

Telnyx is the target provider. Neither Telnyx nor Cloudflare documents this pairing, so everything in this
section needs a live test.

### 8.1 Telnyx: inbound, parked at the provider

Parking the call at Telnyx moves ringing off Cloudflare, so the 30 s Cloudflare decision window
(section 5) only has to cover the accept round trip after the user has already answered.

1. The number is assigned to a Telnyx Voice API (Call Control) application. Telnyx sends
   `call.initiated` (`direction: incoming`, `state: parked`) to the backend before the call is
   answered. <https://developers.telnyx.com/docs/voice/programmable-voice/voice-api-webhooks.md>
2. The backend issues no command yet. "The caller hears ringback, and the call waits for a Call
   Control command from your back end."
   <https://developers.telnyx.com/docs/voice/webrtc/guides/server-call-control.md>
3. The backend creates the call record and pushes `call_started` with the caller ID
   from the Telnyx webhook, and ends the ringing itself after 30 s. **[inferred]**
4. The app answers: `POST /calls/{callId}/answer` with its SDP offer.
5. The backend publishes the microphone, then issues Telnyx `transfer` on the parked leg to the SFU `sipUri` with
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
- **SMS/MMS**: `message.received` webhook in, `POST /v2/messages` out (section 3.4). The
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
