# Android softphone on Cloudflare Realtime SFU SIP dial-in

> The original plan, updated to the current design. The app is described in
> [`../README.md`](../README.md); the API is defined by [`backend-api.yaml`](../../docs/backend-api.yaml), which
> wins where the two differ.

## Context

Goal: an Android app that behaves as a full phone (calls in/out, texting) on top of Cloudflare's new
SIP dial-in (beta, 2026-12-17), integrated with Android Telecom via `androidx.core.telecom`. No
server is built; the app-facing backend API is specified.

Research findings that shape the design (all from the Cloudflare / Android docs, read 2026-12-18):

| Fact | Source |
|---|---|
| RealtimeKit SIP auto-answers, has no ring/accept step, rejects with 480 if nobody is in the meeting | `realtime/realtimekit/sip-dial-in/` |
| Realtime SFU SIP has a pending state: `sip.incoming_call` webhook, then backend `accept`/`reject` within 30 s; caller ID via `GET /sip/calls/{callId}` (`sipFrom`/`sipTo`) | `realtime/sfu/features/sip/api/`, `/webhooks/` |
| SIP is inbound-only: no dial-out, no REGISTER, no DTMF events (INFO → 405), no REFER, G.711 only | `realtime/sfu/platform/limits/` |
| No SIP MESSAGE / SMS anywhere in the docs; Twilio and Telnyx do SMS/MMS over HTTP APIs only | SIP pages, provider docs |
| SFU API needs the App Secret, so all SFU session/track calls must be proxied by the backend | `sfu/features/sip/receive-a-call/` |
| A published track with no media for 30 s is garbage-collected | `sfu/platform/limits/` |
| `core-telecom` 1.1.0 (stable) registers a **self-managed** account only; stock dialer will not offer it as a calling account | `reference/android/telecom/PhoneAccount`, CallsManager source |
| Telecom owns audio routing; app must not call `setCommunicationDevice` / `startBluetoothSco` | `develop/connectivity/telecom/voip-app/telecom` |
| System call log for VoIP on API 36.1+ via `android.telecom.action.CALL_BACK` activity | `develop/connectivity/telecom/call-log-integration` |

Decisions (user):
- **Media path: Realtime SFU SIP**, not the RealtimeKit SDK. Consequence: the app uses plain WebRTC
  against backend-proxied SFU sessions; the RealtimeKit Android SDK is not a dependency.
- **Texting: backend-relayed SMS/MMS** (REST + FCM). No SMS permissions, no `ROLE_SMS`.
- **Telecom depth: core-telecom self-managed + own dialer UI**, `tel:` intent filters, call-log integration on 36.1+.

Inferred (not a documented Cloudflare recipe): outbound calls. The backend has the provider
originate the PSTN leg and bridge it to the SFU `sipUri;destination=<callId>`; Cloudflare sees an
inbound INVITE, the backend auto-accepts it with the app's mic track. The app-side contract is the
same as for inbound.

## Deliverables

```
flarephone/
  docs/backend-api.yaml     OpenAPI 3.1: the app-facing backend contract (the "clearly defined API")
  docs/backend-api.md       Sequences, FCM payloads, event stream, and the Cloudflare/provider calls the backend is expected to make (informative)
  docs/DEVICE_TEST.md       Manual device test matrix
  app/                      Single Gradle module, Kotlin + Compose
```

## Backend API contract (`docs/backend-api.yaml`)

Base `https://{host}/v1`, `Authorization: Bearer <device token>`, JSON, E.164 numbers. The app chooses the
ids of calls and messages (UUIDs), so repeating a `PUT` is safe.

Account / device
- `POST /auth/login`: one opaque token per device, revocable; `401` means signed out. `POST /auth/logout`
- `GET /account`: `lines[{id, number, countryIso, label, capabilities{voice,sms,mms}}]`
- `PUT /devices/{installationId}` `{platform, appVersion}`: push registration by Firebase installation id
- `GET /rtc/ice-servers`: short-lived STUN/TURN credentials

Calls
- `PUT /calls/{id}` `{lineId, to}` (outbound), `GET /calls/{id}`
- `POST /calls/{id}/media` `{sdpOffer}` → `{sdpAnswer}`: backend creates the SFU session and publishes the mic track. Each session is offered once
- `POST /calls/{id}/answer` → 200, or 409 `call_gone` (caller cancelled / 30 s window passed). Backend calls SFU `accept` with `initialMixConfig` = app mic track
- `POST /calls/{id}/media/renegotiate` `{sdpAnswer}`: reply to a `media_offer` event (subscription to the caller's `callsIngress` track, PCMA/PCMU)
- `POST /calls/{id}/decline` `{reason: "declined"|"busy"}` (SFU `reject` 603/486)
- `POST /calls/{id}/hangup`: also for an id the backend does not know yet; a late `PUT` then does not dial
- `POST /calls/{id}/dtmf` `{digits}`: provider-side on the PSTN leg; 501 allowed
- `GET /calls/{id}/events` (WebSocket): the current state first, then `state` and `media_offer{sdp}`

Messaging and history
- `GET /changes?since=<cursor>`: messages, conversations and ended calls that changed
- `PUT /messages/{id}` `{lineId, to[], text?, mediaIds[], replaces?}`; `POST /messages/{id}/read`
- `POST /media` (multipart) → `{mediaId}`; `GET /media/{id}`
- Conversation id = `lineId` plus the sorted remote numbers, computed the same on both sides

FCM (data messages, one JSON value)
- `incoming_call {callId, userId, lineId, from, displayName?, ttlMs}`, high priority, `ttl` 0
- `message {messageId}`: the app then reads `/changes`

Two media sessions per call stay, as Cloudflare documents them. Hold is local to the phone.

## App design

Stack: Kotlin, Jetpack Compose, coroutines/Flow, Room, Retrofit + OkHttp (REST and WebSocket),
kotlinx.serialization, FCM, `androidx.core:core-telecom:1.1.0`, a prebuilt libwebrtc artifact
(`io.github.webrtc-sdk:android`).
minSdk 34 (the platform path of core-telecom), targetSdk 37. Manual DI via an `AppContainer`.

Packages under `app/src/main/java/codes/thisguy/apps/flarephone/`:

- `backend/`: `BackendApi` interface (mirrors the YAML), `RetrofitBackendApi`, `CallEventsSocket`, DTOs, token store. `FakeBackendApi` in the `mock` product flavor (scripted incoming calls/messages, loopback media through a second local `PeerConnection`) so the app runs with no server.
- `telecom/`:
  - `CallManager`: `CallsManager.registerAppWithTelecom(CAPABILITY_BASELINE)` once at app start; entry point for the UI, pushes and notification actions.
  - `CallingSetup`: the one gate for calls: signed in, microphone, notifications. Also hands emergency numbers to the phone's own dialer.
  - `CallService`: foreground service, type `phoneCall` while ringing; adds `microphone` while the call screen is resumed, for every call, within 5 s of the answer or the call fails (Telecom's delegation gives a background app no microphone). Hosts `CallsManager.addCall(...)` for the call's lifetime; posts `CallStyle` notification within 5 s under a stable ID, updates incoming → ongoing in place. The incoming channel rings and vibrates (played by the system); the ringing notification is posted once per call, because Android mutes a second alert within 1 s and stops the ring. The ongoing channel is silent. Ringback is played by the app once it has the microphone state.
  - `CallSession`: state machine (Ringing/Dialing → Connecting → Active ⇄ Held → Ended) bridging `CallControlScope` (`answer`, `setActive`, `setInactive`, `disconnect`, `requestEndpointChange`, `isMuted`, `availableEndpoints`) with `backend` and `media`.
- `media/`: `WebRtcMediaEngine` with one `PeerConnection` per media session: mic publish at answer time (avoids 30 s track GC), handles `media_offer`, mute (in the recorder, so silence keeps being sent), hold (mic muted + remote track disabled). The audio module keeps its defaults; ICE candidates are gathered continually, no ICE restart; 20 s without media ends the call. **No** AudioManager routing calls, routing goes through Telecom endpoints only.
- `push/`: `PhoneMessagingService` (FCM). `incoming_call` → start `CallService`; if the service or Telecom refuses the call: decline plus one missed-call notification. `message` → one expedited WorkManager job reads `/changes`. A job registers with FCM at sign-in and repeats that until it works.
- `messaging/`: `MessageRepository` (Room), one WorkManager send chain per conversation, read positions through WorkManager too, MMS attachment upload/download.
- `data/`: Room entities `Call`, `Conversation`, `Message`, `Attachment`; the change feed; contact names (`PhoneLookup`); numbers through Android's `PhoneNumberUtils` in the country of the line.
- `ui/`: Compose screens: dial pad, recents, calling setup, in-call (mute, speaker/Bluetooth endpoint picker, hold, keypad → `/dtmf`), full-screen incoming call, conversations, thread with attachments, settings/login/line picker. Numbers are chosen with the system's contact picker; `READ_CONTACTS` only serves to show names. Handles the system call log's `CALL_BACK` (36.1+).

Manifest: `MANAGE_OWN_CALLS`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_PHONE_CALL`, `RECORD_AUDIO`,
`FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `USE_FULL_SCREEN_INTENT`, `INTERNET`, `READ_CONTACTS`.
Intent filters: `ACTION_DIAL`/`ACTION_VIEW` `tel:` on the dial pad; `ACTION_SENDTO` `sms:`/`smsto:` on
compose; `CALL_BACK`, which fills the dial pad. No SMS permissions.

Call flows
- Incoming: FCM → `CallService` → CallStyle notification rings, full-screen intent → `addCall(DIRECTION_INCOMING)` → user answers (screen, notification, or Telecom `onAnswer`, which opens the call screen) → call screen resumed → microphone foreground state → `answer()` (not after `onAnswer`) → `POST media` → `POST answer` → `media_offer` → `renegotiate` → Active. Local ring timeout after `ttlMs`. The end of the call arrives on the socket → `disconnect(MISSED|REMOTE)`.
- Outgoing: call screen, `addCall(DIRECTION_OUTGOING)` → microphone foreground state → `PUT /calls/{id}` → `POST media` → local ringback until `state:connected` → `setActive()`.
- Hold: Telecom `onSetInactive` (e.g. SIM call answered) → mute mic, disable remote track. The backend is not told.

Firebase: `google-services.json` is user-supplied; without it the Gradle plugin only warns, and the
app builds and runs without push.

## Known limits and risks (documented in `docs/backend-api.md`)

- Not a calling account in the stock dialer and not the default SMS app (by decision).
- 30 s Cloudflare accept window is the whole budget for push + ring + answer.
- DTMF, outbound and voicemail depend on the provider behind the backend.
- Who sets `MODE_IN_COMMUNICATION` on the transactional path is undocumented; needs a device test.
- SIP leg audio is unencrypted RTP between provider and Cloudflare; beta SFU upgrades can drop calls.

## Verification

- `./gradlew :app:assembleMockDebug :app:lintMockDebug :app:testMockDebugUnitTest`
- Unit tests: `CallSession` state machine (incoming answer/decline/cancel/timeout, outgoing, hold), change feed, message send queue, DTO ↔ `backend-api.yaml` schema round-trip, FCM payload decoding.
- OpenAPI lint of `docs/backend-api.yaml`.
- Not covered by these: real audio, Telecom routing, Bluetooth, FCM wake-up, and anything against Cloudflare. `docs/DEVICE_TEST.md` lists those cases for a physical device (API 34+, 36.1+ call log) and what has been checked so far.
