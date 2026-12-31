# Flarephone for Android

An Android softphone for a phone number that lives at a telephony provider. Calls reach the app
through [Cloudflare Realtime SFU SIP dial-in](https://developers.cloudflare.com/realtime/sfu/features/sip/index.md)
(beta) and plain WebRTC; SMS and MMS are relayed by a backend over REST and FCM. The app has its own
call screens and is integrated with Android Telecom (`TelecomManager.addCall`).

This directory contains the Android app. The specification of the backend it talks to is in
[`../docs`](../docs).

**Status:** ringing, answering and the microphone were checked on one phone with the mock flavor
(Pixel 11, Android 17, 2026-12-22). Everything else on a device, the current WebRTC library, and
anything against a real backend is untested. Results and open rows: [`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md).

## What it is

- A phone with its own dial pad, call history, incoming and in-call screens (Kotlin, Jetpack
  Compose). Names come from the phone's contacts; numbers are chosen with the system's contact picker.
- A self-managed Telecom app: calls are arbitrated against SIM calls and other calling apps, and
  Telecom owns audio routing (earpiece, speaker, wired, Bluetooth). Calls can
  appear in the system call log.
- A messenger for the provider number: conversations, SMS, MMS attachments, delivery status, an
  offline send queue.
- A client of one small, documented backend API ([`../docs/backend-api.yaml`](../docs/backend-api.yaml)).
  The backend holds the Cloudflare App Secret and the provider credentials; the app holds neither.
- Runnable without any server: the `mock` flavor ships an in-process fake backend with loopback
  audio.

## What it is not

- **Not a calling account in the stock Phone app**, and not the default Phone app. Numbers dialled in
  the stock Phone app go out over the SIM. Android gives a dial request (`ACTION_DIAL`) to the default
  Phone app; only a `tel:` link that an app opens with `ACTION_VIEW` can offer this one.
- **Not for emergency calls.** For an emergency number the app opens the phone's own dialer with the
  number filled in. On a phone without one it shows a message.
- **Not the RealtimeKit SDK.** The media path is Realtime SFU SIP, because only that path keeps an
  inbound call pending while the phone rings. The app uses a prebuilt libwebrtc
  (`io.github.webrtc-sdk:android`, WebRTC M150, BSD 3-Clause) against SFU sessions that the backend
  proxies.
- **Not the default SMS app.** It requests no SMS permission and no `ROLE_SMS`. It never sees the
  SIM's messages, and its messages never appear in the system SMS app. As with calls, only `sms:` and
  `smsto:` links opened with `ACTION_VIEW` can offer this app.
- **Not a SIP client.** Cloudflare does not accept phone registrations; the provider sends calls
  to Cloudflare and the app only speaks HTTPS, WebSocket and WebRTC.
- **Not a backend.** Outbound calling and DTMF depend on what the backend and its provider implement.
  Hold is local to the phone: the other party hears silence.

## Build and run

Requirements: JDK 21, Android SDK with platform `android-37.2` (the build uses AGP 9.5.3 with
built-in Kotlin), and `sdk.dir` in `local.properties` or `ANDROID_HOME` set. The
app runs on Android 17 (API 37) and later only.

### Flavors

| Flavor | Application id | Backend | Needs |
|---|---|---|---|
| `mock` | `codes.thisguy.apps.flarephone.mock` | `FakeBackendApi`, in-process: scripted calls and messages, loopback audio through a second local PeerConnection | nothing |
| `prod` | `codes.thisguy.apps.flarephone` | A server implementing `../docs/backend-api.yaml` | backend URL; `google-services.json` for push |

Both can be installed side by side.

### Mock

```sh
./gradlew :app:installMockDebug
```

Sign in with any user name and password, then do the [calling setup](#calling-setup). Scripted numbers:

| Dial or text | What happens |
|---|---|
| any other valid number | answers after about 3 s |
| `+12025550101` | answers, then calls you back about 5 s after you hang up |
| `+12025550102` | busy |
| `+12025550103` | no answer (30 s) |
| `+12025550104` (text) | delivery fails |

Texts to any other number are delivered and get an automatic reply.

Signing out erases the app's data, as "Clear storage" in the system settings does: the app closes, and
the permissions have to be given again. The same happens when the backend refuses the token (`401`).

Simulate an incoming call from Settings > Developer, or from adb, also when the app is not running:

```sh
adb shell am broadcast -n codes.thisguy.apps.flarephone.mock/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver \
    --es number +12025550123
```

With the app in the background, Android may refuse the call service for a broadcast, unlike for a
high-priority push; the call is then declined. This grants the same allowance for 10 s (untested):

```sh
adb shell cmd deviceidle tempwhitelist -d 10000 codes.thisguy.apps.flarephone.mock
```

The receiver requires `android.permission.DUMP`, which adb shell has and other apps do not. It
needs the sign-in and calling setup to have been done once. The walkthrough is section 2 of
[`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md).

### Prod

```sh
./gradlew :app:installProdDebug -PbackendBaseUrl=https://phone.example.com/v1/
```

- `-PbackendBaseUrl` is the API root **including** `/v1/` and the trailing slash. Without the
  property the build uses `https://phone.example.com/v1/`. It can also be set in
  `~/.gradle/gradle.properties` as `backendBaseUrl=...`.
- The WebSocket for call events uses the same host and the same bearer token.

### Firebase (`google-services.json`)

Incoming calls and incoming messages are delivered by FCM data messages, encrypted with a key that the
backend gives the app at sign-in. A lost push is made up for by reading the change feed: whenever the app
is opened, and one hour after the last read.

1. Create a Firebase project and add an Android app for each application id you install
   (`codes.thisguy.apps.flarephone`, and `codes.thisguy.apps.flarephone.mock` if you want the mock flavor to
   initialise Firebase too).
2. Put the downloaded file at `app/google-services.json`. It is git-ignored.
3. Give the backend the matching FCM server credentials.

Without that file the build prints a warning and everything still builds and runs. Push registration
is skipped, so a `prod` build can place calls and sync on demand but will not ring or receive message
pushes.

### Calling setup

After sign-in the app shows a checklist. It is also under Settings > Calls. Each step opens the
matching system prompt:

1. **Microphone**
2. **Notifications**

This is one gate: while one of them is missing, or nobody is signed in, the app places no calls, and
an incoming call is declined with a missed-call notification.

Two permissions are not part of it:

- **Contacts**, used only to show names instead of numbers. The call history asks for it once.
- **Full-screen notifications**, which Android grants a calling app by default. Without it a locked phone
  shows the call as a notification with buttons instead of the call screen.

### Checks

```sh
./gradlew :app:assembleMockDebug :app:lintMockDebug :app:testMockDebugUnitTest
npx @redocly/cli lint ../docs/backend-api.yaml
```

GitHub Actions runs the same checks side by side ([`android.yml`](../.github/workflows/android.yml)):
on pull requests against the debug build, on `main` against the build it then publishes
(`-PtestBuildType=internal`). They use the `mock` flavor; `prod` differs from it by two small files and
only has to compile.

The unit tests run on the JVM. Telecom, real audio, Bluetooth, FCM wake-up and
everything involving Cloudflare need a device and a backend; those cases are listed in
[`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md).

## Layout

```
README.md
docs/
  DEVICE_TEST.md     Manual device test matrix
  PLAN.md            Original plan and research notes
app/                 The app, package codes.thisguy.apps.flarephone
  src/main/java/codes/thisguy/apps/flarephone/
    backend/         BackendApi + wire models (mirror of backend-api.yaml), Retrofit/OkHttp client,
                     call-event WebSocket, encrypted pushes, token store
    telecom/         CallManager (one call at a time), call state machine (CallSession), TelecomCall
                     (Android Telecom), CallService (foreground service), call notification (rings),
                     setup check (CallingSetup)
    media/           WebRTC engine (one PeerConnection per direction), loopback peer for the mock
    push/            FCM service, push registration, notifications, the job that sends and syncs
    data/            Room database, messages, change feed, session, contact names, phone numbers
    ui/              Compose screens: login, calling setup, dial pad, recents, call,
                     conversations, settings
  src/mock/          FakeBackendApi, adb receiver for incoming calls, developer tools
  src/prod/          Wiring for the real backend
  src/test/          JVM unit tests
gradle/libs.versions.toml   Dependency versions
```

## How a call works, in short

Inbound: the provider sends a SIP INVITE to Cloudflare; Cloudflare holds the call pending (30 s by
default) and notifies the backend by webhook; the backend pushes `incoming_call` to the app; the
app starts its call service, whose notification rings, and registers the call with Telecom
(`TelecomManager.addCall`). When the user answers, the ringing stops, the call screen opens, and the
call service takes the microphone. Only then does the app offer it with `POST /calls/{id}/answer`; the
backend accepts the SIP call with the microphone track and offers the caller's audio back over the
call's WebSocket.

Outbound: the user dials in the app, which opens the call screen and registers the call with
Telecom. Once Telecom has accepted it and the call service has the microphone, the app sends
`PUT /calls/{id}` with an id of its own and the microphone's offer; the backend has the provider originate the PSTN leg and
bridge it into the same Cloudflare dial-in address. The backend part is a design inference, not a
documented Cloudflare recipe.

There is one way to do each step and no fallback:

- If the call service cannot start or Telecom refuses the call, an outgoing call ends as failed. An
  incoming call is rejected at the backend, with one missed-call notification.
- If the call service does not get the microphone within 5 s of the answer (or of Telecom accepting
  an outgoing call), the call ends as failed and the backend is told.
- One call at a time. A second incoming call is declined as busy and recorded as missed.
- If media stays unconnected for 20 s, the call ends as failed.
- If the backend says that a call is gone, it ends on this phone only: another device may have it.

## Telecom, microphone and ringtone

**Microphone.** Android gives an app that was started by a push no microphone in the background, and
Telecom's foreground-service delegation does not change that. So every call, incoming or outgoing,
takes one path: the call service runs with the type `phoneCall`, and adds the type `microphone` while
the call screen is on screen (resumed). After that the microphone keeps working when the user leaves
the screen. Nothing is published or answered before it.

- Answer on the call screen: the screen is already there.
- Answer on the notification: the button opens the call screen, which answers. The intent names the
  call, so a stale one does nothing.
- Answer on a headset, watch or car: Telecom calls `onAnswer`, and the app opens the call screen from
  there, which Android allows from the background for that moment.

The screen shows over the lock screen, and its Answer button does not need an unlock. The Answer button
of the notification does: on a locked phone Android asks for the unlock first, because the button opens
a screen. Tapping the notification itself opens the call screen without an unlock.

**Ringtone.** The system rings, not the app: the notification channel for incoming calls has the
default ringtone and a vibration, repeated until the call is answered, declined or over. Silent mode,
Do Not Disturb (with its exceptions for contacts) and the user's channel settings therefore apply.
A volume key silences it, and so does opening the notification shade. Two known limits:

- **The power key does not silence the ring.** Android uses it to silence Telecom's own ringer and does
  not tell the app.
- **Calls within about 10 s of each other may ring quietly or not at all.** This is Android's
  notification cooldown. The first Android 17 release (`android-17.0.0_r1`) has it; `android-17.0.0_r2`
  exempts call notifications. The app does not work around it.

**Ringback** of an outgoing call is played by the app, once it has the microphone state. Android 17
would mute it before that.

What has been checked on a device is listed at the top of
[`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md).

To follow a call, use `adb logcat -s FlareCall`. It shows the phases, `call screen resumed`,
`microphone foreground ok` or `refused`, and `answered from screen`, `notification` or `telecom`. The
log has no numbers, tokens or SDP.

Details, diagrams and sources: [`../docs/backend-api.md`](../docs/backend-api.md).

## Documentation

- [`../docs/backend-api.yaml`](../docs/backend-api.yaml): the API to implement on the server.
- [`../docs/backend-api.md`](../docs/backend-api.md): flows, Cloudflare mapping, timing budget,
  security notes, known limits.
- [`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md): what to verify on physical devices.
- [`docs/PUBLISHING.md`](docs/PUBLISHING.md): how the app reaches phones, and the one-time setup.
- [`docs/PLAN.md`](docs/PLAN.md): original plan and research notes. Where it differs, this file
  and the YAML win.
