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
against the backend. Google's sign-in, pushes and the sound of a call are still to be tried on a phone:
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

### Messages

Texts, pictures and calls are kept on the phone, and nowhere else. The backend has what is new, encrypted for each phone of
the user, until that phone has stored it, for 30 days at most.

- **There is no backup. Whoever loses every phone loses the history.** Several phones with the same account each have what
  has come since their sign-in, and what it got from another one.
- **A new phone gets the history from one that is signed in**, at any time; see [below](#messages-from-another-phone).
- **When Android sets up a new phone from the old one**, it copies the messages, too, if the user has it copy the apps. The
  app then opens with them and asks for the sign-in; until then they can only be read. The new phone is a device of its own:
  the token and the private keys are never copied. Texts that were still to be sent are sent from both phones, which the
  backend notices, so each goes out once. Those older than 30 days by then are marked "Not sent" instead. A picture
  that the old phone had not loaded yet is missing on the new one. Only the same account can sign in.
- **The old phone has to be unlocked while Android copies the app**, or nothing of it is copied; then use the code. The keys
  cannot leave the phone, so the texts and the list of calls go to the new phone unencrypted by this app, and lie on both in
  that form for a moment: on the old one while Android copies, on the new one until the app is first opened there.
- **What comes between Android's copy and the sign-in on the new phone is only on the old one**, and the app does not say so.
  [Get it from there](#messages-from-another-phone) before you reset the old phone.
- Android has no such copy for a **work profile**. It is not there either for a phone that is already set up. There, use
  the code.
- Nothing goes into Android's cloud backup.
- A text typed without a network goes out as soon as there is one, also while the phone is locked. After 30 days without
  one it is marked "Not sent".
- Signing out deletes the messages from the phone and closes the app. So does clearing its storage.
- Up to version 0.1.31 there was a backup in Google Drive, which the app no longer reads. To delete it: Google Drive on the
  web > Settings > Manage apps > Flarephone > Delete hidden app data.

Not tried on a phone yet: Android's copy. Other things to know about a work profile: while it is paused, the app does not
ring; after a restart it rings only once the work lock has been entered; do not install the app in both profiles, or both
ring.

### While the phone is locked

Messages and the history of calls are encrypted with a key that Android gives out only while the phone is unlocked. The app has no
lock of its own.

| Locked | |
|---|---|
| Calls | Ring and are answered as always, with the name of the caller |
| A new text | Is announced with its sender and "New message". After unlocking, its words take the place of that, at the latest when the app is opened |
| Everything else | Goes on: texts and pictures are received, those that waited for the network are sent, and the backend deletes what has arrived |

How: there are two keys in Android's Keystore, which cannot be read out. The *main key* works only while the phone is unlocked, and
protects `messages.db` and, through it, the pictures. The *push key* always works, and protects `phone.db`: whose phone this
is, its lines, its token, and what is on its way. The backend encrypts the words of a message and the keys of its pictures apart from
the rest, for a key pair whose private half is in `messages.db`. A locked phone stores them as they came. The databases are
[SQLCipher](https://www.zetetic.net/sqlcipher/) (BSD-style license, © ZETETIC LLC).

This is for a phone that somebody else has in their hands, locked. **It does not protect**

- a phone without a screen lock, or from anybody who can unlock it. With Smart Lock or the like, unlocked is what Android calls
  unlocked.
- against an attack on the running system of the locked phone. Until Android ends the app's process, the key of the database
  and texts shown last are still in its memory. What the push key protects is safe from copying the storage, but not from somebody
  who can run code as this app.
- notifications. One that came while the phone was unlocked shows its text on the lock screen, if Android's settings allow that.
  Android's notification history keeps them, if it is on.
- **Android's own call log**, which has the app's calls with number and time. Apps with the permission for the call log read it.
- who has written since the phone was locked, the calls of about the last day, texts that are still to be sent, the
  user's address and lines: all of that is under the push key.

Other things to know:

- Changing or removing the screen lock keeps the messages; they are protected again from the next locking on.
- If Android's Keystore loses the keys, which should not happen, the app stops when it is opened, and does not ring. Clear its storage,
  sign in, and get the messages from another phone.
- The recent apps show an empty card, because Android would store the picture of the app outside of this encryption.
  Screenshots are possible.
- The first start after the update from an unencrypted version takes the old data over, once the phone is unlocked. Calls and texts
  come in meanwhile. Until it is done the lists show that they are loading, and the old files stay as they were.
- In a **new work profile** Android refuses the key until the phone has been locked and unlocked once, or restarted. The
  sign-in waits for that and says so.
- In a work profile with its own lock, the lock of the profile counts. Android locks it after a time of its own, so for
  that long a text is still announced with its words although the phone is locked.

Not tried on a phone yet.

### Messages from another phone

After the sign-in on a new phone a QR code comes up by itself if another phone of the user is signed in and there are no messages here
yet; later it is in Settings > Get messages from another phone.

1. Point the **camera app** of the phone that has the messages at the code. The link opens Flarephone there, which asks
   whether to send, and then for the fingerprint, face or screen lock if the phone has one.
2. Android's share window opens with one encrypted file. Choose the new phone with Quick Share. Any other way to bring the file over
   is as good: nobody else can read it.
3. On the new phone, still on the screen with the code, tap "Choose the file".

- The code stays valid as long as its screen is there, and the file fits only this code. After going back, both are useless.
- The file adds texts, pictures and calls. Nothing on the new phone is replaced by something older, and doing it again
  changes nothing. If it stops halfway, what has come so far stays; choose the file again.
- Texts that are still to be sent are not in it. They arrive when the other phone has sent them.
- Both phones need the current version of the app. Otherwise the new one says that the file is incomplete.
- **How it is protected.** The code has the hash of the new phone's public key and a secret. The other phone gets that key
  from the backend, which gives out only those of the user's own signed-in phones, and checks it against the hash. It
  encrypts for the key and the secret together. So neither the backend, nor Quick Share, nor a picture of the code is
  enough to read the file. The history never goes through the backend.
- Somebody with a picture of the code who also knows the public key could make a file with invented messages. It would
  still have to be chosen on the new phone.
- The file stays in the cache of the sending phone for about a day, because Quick Share may read it late. On the new phone it
  stays in Downloads > Quick Share, where the file picker opens, until the user deletes it.
- If the camera app does not open Flarephone, Settings > Send messages to another phone scans the code, too. That scanner is
  part of Google Play services, so the app needs no camera permission. The images stay on the phone. Google does get
  [usage data](https://developers.google.com/ml-kit/android-data-disclosure): phone model, Android and app version, an identifier, speed,
  errors, and how the scanner zoomed. The data safety form in the Play Console has to say so.
- The link opens the app once Android has checked the [website](../web/README.md), which it does after the installation.
  Before that, and for the camera of the personal profile if Flarephone is only in the **work profile**, a page comes up that
  points to the scanner in the app.
- In a **work profile** the share window offers what the administrator allows. Without Quick Share or another way out
  of the profile, the history stays where it is.

Not tried with two phones yet.

### Mock

```sh
./gradlew :app:installMockDebug
```

The sign-in button needs no Google account here, and brings some calls and texts. Signing out deletes them, and what you add
does not come back.

The mock also plays the other phone. "Send messages to another phone" opens no camera: it has always just scanned the code
of a new phone. "Get messages from another phone" shows a real code, and a file for it is in Downloads > Quick Share at once, with one more
conversation.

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

With `--es text Hello` in the first command, it is a text from that number instead.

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

The unit tests have neither Android's Keystore nor SQLCipher, but a stand-in for both (`TestEncryption`). The real ones run on
the emulator, see [Publishing](#publishing).

The app's own network code against the backend on this computer (`npm run dev` in `../backend`), with an invented Google and
media server: sign-in, texts, the history for another phone, tokens and calls, without the sound:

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
ringtone and a vibration, so silent mode, Do Not Disturb and the user's channel settings apply. Calls and texts carry the
number, by which Android finds the contact: with its usual settings, starred contacts get through Do Not Disturb. It looks only in the
contacts of the profile that the app is in. The ringing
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
screenshots are taken in each run, on an emulator, of the mock flavor of the same commit: nobody can sign in
with Google there. [`store/screenshots.py`](store/screenshots.py) names the screens. It then goes
through the history for and from another phone, and a locked phone, with a look into the app's files. After that the bundle that
is published is installed over the mock: it has to start and show the sign-in, which proves the shrunk build
only up to there. The listing is published together with the app, and overwrites changes made in the Play
Console. Category, tags and contact details can only be set there.

The workflow signs the bundle with the upload key in the secrets `UPLOAD_KEYSTORE` and
`UPLOAD_KEYSTORE_PASSWORD`; if it is lost, Google can reset it. It signs in to Google Play without a stored
key, through the variables `PLAY_IDENTITY_PROVIDER` and `PLAY_SERVICE_ACCOUNT`. The script that created all of
this is in the git history: `git show 82f2957:android/scripts/setup-publishing.sh`.
