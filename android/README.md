# Flarephone for Android

An Android softphone for phone numbers that live at a telephony provider. Calls reach the app through
[Cloudflare Realtime SFU SIP dial-in](https://developers.cloudflare.com/realtime/sfu/features/sip/index.md)
(beta) and plain WebRTC; SMS and MMS are relayed by a backend over REST and FCM. The app has its own
call screens and is integrated with Android Telecom (`TelecomManager.addCall`). It runs on Android 17
(API 37) and later only.

The API of the backend is defined by [`../docs/backend-api.yaml`](../docs/backend-api.yaml);
[`../docs/backend-api.md`](../docs/backend-api.md) has the call flows, timing and limits.

**Status:** the published app talks to the backend at api.flarephone.app, which has a demo in place of the phone
network ([what it does](../backend/README.md)): no call or text reaches a real phone yet. Ringing, answering and the
microphone were checked on one phone with an earlier build of the mock flavor. The app's own network code is tested
against the backend. Google's sign-in, Drive, pushes and the sound of a call are still to be tried on a phone:
[`docs/DEVICE_TEST.md`](docs/DEVICE_TEST.md).

## What it is not

- **Not a calling account in the stock Phone app**, and not the default Phone app. Numbers dialled there
  go out over the SIM, unless the user has the app [offer itself](#calls-from-the-phone-app). Android gives `ACTION_DIAL` to the default Phone app; only a `tel:` link opened
  with `ACTION_VIEW` can offer this one.
- **Not the default SMS app.** It requests no SMS permission and no `ROLE_SMS`, and never sees the SIM's
  messages. Only `sms:` and `smsto:` links opened with `ACTION_VIEW` can offer it.
- **Not for emergency calls.** It hands an emergency number to Android, which places no call for this app but
  opens the phone's own dialer with the number filled in. That takes the phone permission; if it is refused, the
  app shows a message.
- **Not the RealtimeKit SDK.** Only the SFU's SIP path keeps an inbound call pending while the phone rings.
  The app uses a prebuilt libwebrtc (`io.github.webrtc-sdk:android`, BSD 3-Clause).

## Build and run

Requirements: JDK 21, and the Android SDK with platform `android-37.2` (`ANDROID_HOME`, or `sdk.dir` in
`local.properties`).

| Build | Application id | Backend |
|---|---|---|
| `mockDebug` | `codes.thisguy.apps.flarephone.mock` | in-process fake with scripted calls and messages and loopback audio |
| `prodDebug` | `codes.thisguy.apps.flarephone` | [`../backend`](../backend/README.md) at api.flarephone.app |
| `mockRelease`, `prodRelease` | `codes.thisguy.apps.flarephone.internal` | as above; the second is what `main` publishes |

After the sign-in the app asks for the microphone, notifications and the phone permission. Without the first two
it places no calls, and declines incoming ones with a missed-call notification. Recents and Messages offer to show names from the
contacts, and ask for that permission only then.

When the backend refuses the token (`401` for `/auth/renew`), nothing is
erased: a bar at the top asks for a new sign-in, and until then there are no calls and no texts.

### Contact card

From Android 17 QPR2 on, the app is a
[People Directory](https://developer.android.com/identity/providers/people-directory): Android asks it which numbers it can
call and text, and a contacts or phone app that supports this can then offer "Voice call" and "Message" with Flarephone.

- The app gets the numbers from Android with the question. It does not read the contacts for this, and needs no permission.
  It answers for every number that is valid on the selected line. That says nothing about whether somebody is there.
- Other apps cannot ask the app, or start a call in it, directly. **But an app that Android lets use the People Directory can
  have Android start a call to a number it chooses, and that call is placed without a question.** Android's documentation does
  not say which permission that app needs for it.
- Android keeps the answers and asks when it sees fit, perhaps only while the phone is idle and charging. The app requests a
  refresh whenever the number or country of the selected line changes, also by the first sync, a sign-in or a sign-out.

Not tried on a phone yet. Not known: which contacts apps show it, and whether they do for an app in the work profile.

### Calls from the Phone app

Settings > Offer Flarephone: whenever a call is about to go out over the SIM, a question comes up over the Phone app, with
"Flarephone", "SIM" and "Always use Flarephone". Going back places no call. It is off at first, and takes Android's role
"Call redirecting app", which only one app can have. To turn it off, choose another one, or none, in Android's settings; an
app cannot give the role back itself. "Always use Flarephone" can also be changed in the app's settings. Signing out forgets
it, but not the role.

- **Emergency calls are never affected**: Android does not ask the app about them.
- It asks about every other call over the SIM, also one started in another app. The call stays with the SIM,
  without a question, if Flarephone could not place it: nobody is signed in, there is no line, a permission is missing, a call
  of the app is going on, or the number is a short or service code. The same while the phone is locked or its screen is off,
  because the app gets the microphone only with its call screen in front.
- A number without a country code is read in the country of the mobile network, as for the SIM, and not in that of the line.
  Flarephone shows and calls it with that country code.
- In the car (Android's car mode) Android allows no question. The call goes out with Flarephone if that is to be used always,
  otherwise over the SIM.
- Android waits only 5 seconds for an answer. So the app cancels the call, asks, and with "SIM" has Android place it again on
  the same SIM. **Three things of the first call get lost, because Android does not tell the app about them: digits after a
  pause (`,` or `;`), that it was a video call, and that it was to start on the loudspeaker.** To dial such a number over the
  SIM, turn the offer off.
- **It works only in the personal profile, not in the work profile or private space.** For a call from the personal
  Phone app, Android takes the app chosen in the personal profile. For one from a Phone app in another profile it takes the
  one chosen there, but then looks for it in the personal profile. Outside the personal profile the switch is disabled.

Not tried on a phone yet: above all, whether the question stays in front of the Phone app's own call screen.

### Backup

Texts, pictures and calls are kept on the phone and, encrypted, in a hidden folder of the user's Google Drive.
The backend keeps what is new, encrypted for the phone, only until it is in there, for 30 days at most.

- The backup runs while the phone is charging, typically at night. If something is in its way, a bar at the top
  says so: no passkey, no permission for Drive, or four days without a backup.
- The key is in the files of the app, and in Drive, encrypted with the secret that a **passkey** of the user yields
  (WebAuthn's extension "prf"). The backend never has it. Right after the sign-in the app asks for the passkey, or
  creates the first one. **Without a passkey there is no backup.** Calls and texts work all the same, and the bar at
  the top tries again.
- **On a new phone, sign in and use the passkey.** The password manager brings it along. Without it there are two
  ways, both offered when it fails: get the key from a phone that has it (below), or start a new backup. In that case the
  old one stays in Drive, locked.
- **Two backups with two passkeys can be joined later**, also on one phone: Settings > Get messages from another phone >
  Use a passkey instead. The name of a passkey has the time it was made, to tell it from others.
- The passkey is only for the backup, not for the sign-in. **If it is deleted in the password manager, the app cannot
  notice** until the sign-out: the backup goes on, but only a phone that is still signed in can hand on its key.
- Not every password manager has the secret. The app finds out right after creating the passkey, and says so.
- **To leave a phone, sign out in the app; do not clear its storage.** Signing out backs up, asks for the passkey to
  see that it opens the backup, deletes the messages and the key from the phone and closes the app; after the next sign-in the
  passkey brings them back. If the passkey does not open it, the app warns first. Clearing the
  storage deletes them without a last backup.
- "Disconnect from Drive" or "Delete hidden app data" in the settings of Google Drive deletes the backup.

**The key from another phone.** The new phone shows a QR code (Settings > Get messages from another phone), the
other one scans it (Settings > Set up another phone, or any camera app) and sends the key once the user agrees. Both
must use the same Google account.

- The new phone puts a public key into Drive. The code has the hash of that key and a secret that never gets to Drive.
  The other phone encrypts the backup key for both. So neither Drive nor a picture of the code is enough to get it.
- The code is valid for one answer. It ends after 5 minutes, or earlier when the user goes back. Its screen cannot be
  captured.
- From then on both phones use the same key. What the new phone had backed up before stays readable for both. A
  phone that has already restored does not fetch it, though; it shows after the next sign-in.
- The backup then deletes the passkey files of the replaced key, which would lead to only a part. Another phone that still
  uses that key stops backing up. Its bar opens the screen with the code, where it can get the new key in both ways.
- If somebody can write to the user's Drive and shows a code of their own, only the question before sending stops them.
- Somebody who has a picture of the code and can also write to the user's Drive within the 5 minutes can answer first,
  with a key of their own. They can then read what the new phone has backed up, and what it backs up from then on. Two
  signs: the other phone says that the code is not valid, and no old messages appear.
- The scanner is part of Google Play services, so the app needs no camera permission. The images stay on the phone.
  Google does get [usage data](https://developers.google.com/ml-kit/android-data-disclosure): phone model, Android and
  app version, an identifier, speed, errors, and how the scanner zoomed. The data safety form in the Play Console has
  to say so.
- The code is a link to `flarephone.app`, which opens the app once Android has checked the
  [website](../web/README.md); before that, it opens a page that points to the scanner in the app. A camera app of
  the personal profile opens that page, too, if Flarephone is in the work profile.

Not tried on a phone yet: the passkey, and whether the password manager of a **work profile** has one with a secret.
(Android's Block Store, used before, keeps no end-to-end encrypted copy for a work profile.) Other things to know
about a work profile: while it is paused, the app does not ring; after a restart it rings only once the work lock has
been entered; do not install the app in both profiles, or both ring.

### Mock

```sh
./gradlew :app:installMockDebug
```

The sign-in button needs no Google account here, and the passkey is made up and asks nothing. A folder of the app stands
in for Drive. The first sign-in finds a backup there with some calls and texts. Signing out deletes this folder, too, so
what you add does not come back.

"Set up another phone" opens no camera here: the mock plays the new phone and answers with its code. "Get messages from
another phone" shows a real code, but nothing can answer it, because two phones with the mock share no Drive.

Scripted numbers:

| Dial or text | What happens |
|---|---|
| any other valid number | answers after about 3 s; a text is delivered and gets a reply |
| `+12025550101` | answers, then calls you back about 5 s after you hang up |
| `+12025550102` | busy |
| `+12025550103` | no answer (30 s) |
| `+12025550104` (text) | delivery fails |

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

### Prod

```sh
./gradlew :app:installProdDebug
```

Another backend: `-PbackendBaseUrl=https://<host>/v1/`, the API root **including** `/v1/`.

**Sign in with Google.** Only accounts of certain Google Workspace domains can sign in ([which ones](../backend/README.md#who-may-sign-in)). These OAuth
clients are registered in one Google Cloud project (Google Auth Platform > Clients). None of the ids is a secret.

- One of type **Web application**, without any address. Its id is `GOOGLE_CLIENT_ID` in `app/build.gradle.kts` and the
  `aud` that the backend checks (`backend/wrangler.jsonc`).
- One of type **Android** for each build that signs in, with its application id and the SHA-1 of its
  signing key. Installs from Google Play: `codes.thisguy.apps.flarephone.internal` and the _app signing_ key
  shown in the Play Console, not the upload key. Play has three of them, and each needs its own client. On
  Android 17, too, the sign-in failed until the original one was registered. Debug builds: `codes.thisguy.apps.flarephone` and the key
  that `./gradlew :app:signingReport` shows. With one missing, the
  sign-in screen says "[16] Account reauth failed".

**Backup.** Enable the Google Drive API in the same project, and add the scope `drive.appdata` to its consent
screen (Google Auth Platform > Data Access). The app asks for the permission during the sign-in, and does not sign in
without it. Always keep this project: the folder in Drive belongs to it. Always keep `flarephone.app`, too: the
passkeys belong to it, and its `assetlinks.json` has to name the application id and the signing key. A debug build is
not in there, so it has no passkey and no backup.

**Play Integrity.** If the backend asks for it, the sign-in works only in an app installed from Google Play. Link the
project in the Play Console (App integrity). The app takes the project's number from the beginning
of `GOOGLE_CLIENT_ID`.

**Push.** Incoming calls and messages are announced by FCM. The published build has its Firebase app in
`app/src/prodRelease/google-services.json`. The API key in there is no secret: it works only for apps signed with the
keys of Google Play. For a debug build, add an Android app with its id to the Firebase project and put the file at
`app/src/prodDebug/`. Without it everything builds and runs, but the phone does not ring, and new
messages only come in when the app is opened, when a message is sent, or one hour after the last contact.

### Checks

```sh
./gradlew :app:testMockDebugUnitTest :app:testProdDebugUnitTest :app:lintMockDebug :app:lintProdDebug
npx @redocly/cli lint ../docs/backend-api.yaml
```

The app's own network code against the backend on this computer (`npm run dev` in `../backend`), with an invented Google and
media server: sign-in, texts, backup, tokens and calls, without the sound:

```sh
LOCAL_BACKEND=http://localhost:8787 ./gradlew :app:testMockDebugUnitTest --rerun --tests '*.LocalBackendTest'
```

GitHub Actions runs all of it side by side ([`android.yml`](../.github/workflows/android.yml)): on pull
requests against the debug build, on `main` against the release build it then publishes
(`-PtestBuildType=release`).

## Calls on Android

**Microphone.** Android gives an app that was started by a push no microphone in the background, and
Telecom's foreground-service delegation does not change that. So every call, incoming or outgoing, takes one
path: the call service runs with the type `phoneCall`, and adds the type `microphone` while the call screen
is on screen (resumed). After that the microphone keeps working when the user leaves the screen. Nothing is
published or answered before it. An answer on the notification, a headset, a watch or a car therefore opens
the call screen. On a locked phone, the Answer button of the notification asks for the unlock first; the one
on the call screen does not.

**Ringtone.** The system rings, not the app: the notification channel for incoming calls has the default
ringtone and a vibration, so silent mode, Do Not Disturb and the user's channel settings apply. The ringing
notification is posted exactly once, because a second post can stop the ring. Two known limits:

- The power key does not silence the ring; a volume key does.
- Calls within about 10 s of each other may ring quietly or not at all, because of Android's notification
  cooldown. `android-17.0.0_r1` has it; `android-17.0.0_r2` exempts call notifications.

**No fallbacks.** One call at a time; a second incoming one is declined as busy. If the call service cannot
start, Telecom refuses, the microphone does not come within 5 s, or media stays unconnected for 20 s, the call
ends as failed. If the backend says that a call is gone, it ends on this phone only: another device may have it.

To follow a call, use `adb logcat -s FlareCall`. It has no numbers, tokens or SDP.

## Publishing

Every push to `main` that passes the checks, those of the backend included, is published as a private Google Play
app of the `thisguy.codes` Workspace, `codes.thisguy.apps.flarephone.internal`; phones update from Google Play. The
version is the number of the workflow run. Private apps can never become public, which is why it has an id of its own.

**Before going public:** change the application id from `codes.thisguy.apps.flarephone` to `app.flarephone`, after
the domain flarephone.app. It can never change once the app is published. The id is also registered with Google
sign-in, Firebase, the Android OAuth clients and the website's `assetlinks.json`, which then need the new one.

The store listing is in [`store/`](store), one folder per language: name, descriptions, icon and banner. The
screenshots are taken in each run, on an emulator, of the mock flavor of the same commit: nobody can sign in with
Google there. [`store/screenshots.py`](store/screenshots.py) names the screens. It then sends the backup key to a new
phone that the mock plays. After that the bundle that is published is installed over the mock: it has to start and show
the sign-in, which proves the shrunk build only up to there. The listing is published together with the app,
and overwrites changes made in the Play Console. Category, tags and contact details can only be set there.

The workflow signs the bundle with the upload key in the secrets `UPLOAD_KEYSTORE` and
`UPLOAD_KEYSTORE_PASSWORD`; if it is lost, Google can reset it. It signs in to Google Play without a stored
key, through the variables `PLAY_IDENTITY_PROVIDER` and `PLAY_SERVICE_ACCOUNT`. The script that created all of
this is in the git history: `git show 82f2957:android/scripts/setup-publishing.sh`.
