# Manual device test matrix

**Status: a few rows of section 2 have been run on one phone; nothing else has.** Real audio, Telecom
routing, Bluetooth, FCM wake-up and lock-screen behaviour can only be checked on a physical device.

### First run of the published app

With the app from Google Play and an invited Google account, on a phone with a screen lock. It talks to the backend, in
which a demo plays the other party.

| | Steps | Expected |
|---|---|---|
| 1 | Update from version 0.1.27 or earlier and open the app; no need to sign out before | The sign-in screen. Nothing of the invented calls and texts is left |
| 2 | Sign in with Google | Google's account picker. An account that is not invited: a message that says so, or Google itself refuses it |
| 3 | After it | Nothing is asked about Google Drive or a passkey, only microphone, notifications, phone; Settings shows two lines, "Personal" and "Work" |
| 4 | Call any number, **phone at the ear**, not on the loudspeaker | Answered after 3 s; you hear your own voice, a little late. A key on the keypad: "Keypad tones don't work in this call" |
| 5 | Text any number | Delivered after 2 s, an answer after 5 s |
| 6 | Text `call me`, **lock the phone** | It rings over the lock screen about 12 s later; answer without unlocking; you hear yourself |
| 7 | 6 again, with the app swiped away from the recent apps | The same |
| 8 | Send a picture | "Not sent", with the hint that pictures can't be sent yet |
| 9 | Second phone, same account: sign in | A QR code comes up by itself. Follow it: the first phone's camera, Quick Share, "Choose the file". All earlier calls and texts are there; what comes from now on is on both |
| 10 | 6 again with both phones | Both ring; answered on one, the other stops |

If the sign-in does nothing: `adb logcat -s GoogleAccount Login` has the reason. If the phone does not ring:
`adb logcat -s RegisterDeviceWorker FlareCall`.

### Results so far

Pixel 11, Android 17, mock flavor, 2026-12-22. "Live" means that the system reported the app's recording
as not silenced; it says nothing about the sound at the far end. **These runs used the build before the current WebRTC
library, change feed and contact picker, and before the app talked to Telecom without
`androidx.core.telecom`, so repeat them once, and with them all of sections 5 and 6.**

| Checked | Result | Related rows |
|---|---|---|
| Ring from a cold start | Rings for the full 30 s | 2.8, 2.11 |
| Answer on the notification, phone unlocked | Microphone live, and still live after leaving the call screen | 2.10, 2.22 |
| Answer through Telecom, unlocked and locked with a PIN | Microphone live | 2.23, 2.25 |
| Outgoing call from the dial pad | Microphone live | 2.2 |
| Volume key during the ring, with and without the call screen | Silences the ring | 2.32 |
| Calls within about 10 s of each other | Android's notification cooldown lowered or muted the ring (alert log: mute reason 32768) | 2.29 |

Most rows run on the **mock** flavor (no server; the far end is an in-process loopback peer).
Rows marked **prod** need the published app; those that involve a real phone at the other end also a phone provider at the
[backend](../../backend/README.md), which has only a demo so far.

**Start with the bold rows of section 2, then row 6.7.** The design rests on the call service getting the
microphone while the call screen is on screen, and keeping it after the user leaves the screen.

## 0. Devices and logs

The app needs Android 17. Aim for one Pixel and one Samsung. Record the device, Android version, app flavor, and for
Bluetooth rows the headset and its profiles (HFP only or LE Audio).

Keep a log of every run: `adb logcat -s FlareCall`. Besides the phases it shows:

| Line | Meaning |
|---|---|
| `answered from screen`, `notification` or `telecom` | Where the call was answered; `telecom` is a headset, watch or car. The first two may appear after the lines below |
| `call screen resumed` | The call screen is in front; only now can the service take the microphone |
| `microphone foreground ok` | The service has the microphone; media and the backend come after this |
| `microphone foreground refused` | Android refused; the call ends as failed |
| `accepted by Telecom` | Telecom has the call. `Telecom refused the call` ends it; `Telecom refused a request` names a code of `CallException` |

An answered call with no `microphone foreground` line ended because the call screen did not come up
within 5 s.

Result legend: P pass, F fail (link an issue), N/A.

## 1. Sign-in and permissions

| # | Steps | Expected |
|---|---|---|
| 1.1 | Fresh install, sign in | One system prompt after the other: microphone, notifications, phone. No contacts or SMS permission |
| 1.2 | Refuse the microphone or notifications, then place a call from the dial pad, recents and a conversation | No call; a message with a button that opens the app's page in the system settings. Allowed there, the call works |
| 1.3 | As 1.2, then send the adb call of section 2 | No ringing. The call is declined; one missed-call notification (none is visible while notifications are off) and a missed entry in recents |
| 1.4 | Open the app again after refusing once, then after refusing twice | Asked again; then not any more |
| 1.5 | "Allow" in the line above the list in Recents, then the same in Messages after a fresh install; allow it once, refuse it once | The line goes in both lists after either answer. Names replace numbers in recents, conversations, calls and notifications; refused, numbers are shown and everything else works |
| 1.6 | Default apps settings; calling accounts of the stock Phone app | Flarephone is not offered as Phone app or SMS app, and is not listed as a calling account |
| 1.7 | Turn off full-screen notifications for the app in the system settings, lock the phone, send the adb call of section 2 | The call rings as a notification with Answer and Decline; Answer works after unlocking. Outgoing calls are not affected |
| 1.8 | Contact button on the dial pad and in the new-message dialog, without the contacts permission | The system's contact picker opens; the chosen number is filled in |
| 1.9 | **prod: sign in with Google**, on a debug build and on an install from Google Play | Google's account picker opens; after the choice the app is signed in |
| 1.10 | prod: close the account picker; choose an account that the backend does not allow; airplane mode | Nothing happens; "not invited"; a connection message |
| 1.11 | prod: sign out, open the app, sign in | The picker offers every account again |
| 1.12 | prod: sign in on a phone without a Google account | Record what Google offers |
| 1.13 | The sign-in screen in light and dark mode | The button matches the mode and is readable |
| 1.14 | **Update from a version before the encryption while signed in, with many texts, pictures and calls: (a) with the app opened at once, (b) with the phone locked, then a call and a text before it is unlocked** | Still signed in, no bar at the top. (a) The lists may load for a moment, then everything is there. (b) It rings, and the text is announced without its words; after unlocking and opening the app everything is there |
| 1.15 | prod, backend asks for Play Integrity: sign in (a) with an install from Google Play, (b) with a build installed by cable, (c) after the login screen was open for a day | (a) and (c) Signed in. (b) "Install Flarephone from Google Play" |

## 2. Mock flavor walkthrough

Install `mockDebug`, sign in, allow everything. No network needed. The scripted numbers are in the
[README](../README.md#mock).

Incoming call from adb:

```sh
adb shell am broadcast -n codes.thisguy.apps.flarephone.mock/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver \
    --es number +12025550123
```

For a cold process, press Home and run `adb shell am kill codes.thisguy.apps.flarephone.mock` first. After a
force stop the broadcast needs `--include-stopped-packages`.

The broadcast is not an FCM push, so with the app in the background Android may refuse to start the
call service. The call is then declined with a missed-call notification; that is the designed outcome,
not a crash. For the background rows, first grant the allowance a high-priority push has, for 10 s
(untested):

```sh
adb shell cmd deviceidle tempwhitelist -d 10000 codes.thisguy.apps.flarephone.mock
```

If the service is still refused, record it and check those rows with prod and a real push (section 4).

| # | Steps | Expected |
|---|---|---|
| 2.1 | Sign in | Without another tap: two lines (Personal `+12025550100`, Work `+12025550199`), recents, and three conversations |
| 2.2 | Dial `+12025550142` | Call screen and ongoing-call notification; ringback; after about 3 s the call is active, the timer runs, and loopback audio is heard |
| 2.3 | During 2.2: mute, unmute, speaker on and off | The screen follows; audio follows |
| 2.4 | During 2.2: keypad digits, then hold and resume | Local key tones; hold stops the audio and resume brings it back |
| 2.5 | Hang up | Call screen closes; notification removed; entry in recents with a duration |
| 2.6 | Dial `+12025550102` | Busy; entry in recents; no notification left behind |
| 2.7 | Dial `+12025550103`, wait | Ringback for 30 s, then no answer. Hang up works earlier |
| 2.8 | App in the foreground, send the adb call; repeat in vibrate and silent mode | Heads-up notification; ringtone and vibration according to the ringer mode, repeated without a restart until the call is answered or the 30 s are over. The ring must not stop after a moment |
| 2.9 | Answer 2.8 | The ringing stops at once; the call screen opens; active within about a second; loopback audio both ways |
| 2.10 | **App in the background: send the adb call, listen, answer from the notification** | The ringtone is audible. The call screen opens; log: `answered from notification`, `call screen resumed`, `microphone foreground ok`. Loopback audio is heard |
| 2.11 | **2.10 from a cold process** | Same |
| 2.12 | **2.10 with the phone locked and the screen off, answered without unlocking** | The screen turns on with the incoming screen; log: `answered from screen`; audio as in 2.10; after hanging up the phone is still locked |
| 2.13 | Send the adb call, decline | Ringing stops; entry in recents, no missed-call notification |
| 2.14 | Send the adb call, do nothing | Ringing stops after 30 s; one missed-call notification and a missed entry in recents |
| 2.15 | Dial `+12025550101`, hang up once it is answered, press Home | It calls back after about 5 s |
| 2.16 | During a call, dial a second number | The second call is not placed; the first continues |
| 2.17 | Tap the call button in a conversation and an entry in recents | A call to that number on the selected line |
| 2.18 | Force-stop the app during a call | The notification goes; reopening shows no stuck call; the next call works |
| 2.19 | Send a text | A clock, one tick (the backend has it), two ticks (delivered); about 3 s later an auto-reply |
| 2.20 | Send a picture; then force-stop the app and open it again | It is delivered and still shown, also after the restart; an auto-reply arrives |
| 2.21 | Text `+12025550104` | Marked failed; retrying sends the same message again, which fails again; there is only one bubble |
| 2.22 | **During 2.10, after the answer: press Home, wait a minute, then turn the screen off for a minute** | Loopback audio continues both ways |
| 2.23 | **App in the background, phone unlocked, Bluetooth headset connected. Send the adb call, answer with the headset button** | The call screen opens by itself; log: `answered from telecom`, `call screen resumed`, `microphone foreground ok`; audio as in 2.10. Repeat with a watch or car if available |
| 2.25 | Headset answer with the phone locked: (a) incoming screen showing, (b) after the power button has turned the screen off during the ring | (a) As 2.12. (b) The screen turns on again and the call connects |
| 2.26 | Dial `+12025550142`, press Home during the ringback | Ringback continues; after the answer loopback audio is heard |
| 2.27 | Dial and press Home at once, before the call screen shows | The call connects, or ends as failed after 5 s; the log says which |
| 2.28 | Decline from the notification; let the caller's time run out; answer | Each time the ringing stops at once and does not start again, also not when the notification changes to ongoing |
| 2.29 | Send the adb call, decline it, send another one straight away; then wait a minute and send one more | Known limit: the second may ring quietly or not at all (Android's notification cooldown, about 10 s). The third rings normally. The sources of `android-17.0.0_r2` exempt an app that posts call notifications; those of `android-17.0.0_r1` do not. Record the build |
| 2.30 | Phone locked with a PIN. Send the adb call, leave the incoming screen with Back, tap Answer on the notification | Android asks for the PIN; then the call connects. Without the PIN the call keeps ringing until it is missed |
| 2.31 | Phone locked with a PIN, another app over the lock screen (camera, navigation). Send the adb call: (a) tap Answer on the notification, (b) tap the notification, then Answer on the screen | (a) As 2.30. (b) The call screen opens and answers without the PIN |
| 2.32 | Press a volume key while it rings, with the app in the background, on the call screen and on the lock screen; then the power key | The volume key silences the ring; the call can still be answered. Known limit: the power key does not silence it |
| 2.33 | **Mute for a minute, unmute; hold for a minute, resume** | Loopback audio returns each time. The mock cannot show whether silence is sent meanwhile; that is row 6.7 |
| 2.35 | Send two messages in one conversation, the first with airplane mode on, then off | They arrive in order. A message that fails does not hold up the next one |
| 2.36 | During a call, send the adb call | Nothing rings; one missed-call notification, which comes as a queue entry |
| 2.37 | Settings > Send messages to another phone, Send; then Settings > Get messages from another phone, "Choose the file" | With a screen lock, Android asks for it. The share window opens with "Flarephone messages" (the new phone is made up, so it need not go anywhere). The file picker has a file of the same name, which adds one conversation |

The mock sends no call push while a call is up; that case is row 4.10.

## 3. Outgoing calls (prod)

| # | Steps | Expected |
|---|---|---|
| 3.1 | Call a real phone, answer there | Ringback until the answer; two-way audio; the duration starts at the answer |
| 3.2 | The callee rejects | The call ends; no notification left behind |
| 3.3 | Hang up before the callee answers | The callee's phone stops ringing |
| 3.4 | Backend unreachable | The call fails after a few attempts and is not left dialing; the callee is not called once the backend is back |
| 3.5 | Open a `tel:` link in a browser (`ACTION_VIEW`); then an app that uses `ACTION_DIAL` | The first can offer Flarephone: the dial pad opens filled in, nothing is dialled automatically. The second goes to the default Phone app |
| 3.7 | Dial a national number, and one on a line from another country | Read in the numbering plan of the line, not of the phone |
| 3.8 | 10-minute call with the screen off | Continuous audio both ways |
| 3.9 | Press Home during ringback | Ringback continues; after the answer the callee hears you |

Do not press call for an emergency number, also not to check what the app does with it. The app hands the number to
Android, which is to open the phone's own dialer with the number filled in and to place no call. Try that on an
**emulator** first, then once on a phone without pressing call there, with and without a work profile. Without the
phone permission the app only shows a message.

## 4. Incoming calls (prod)

Call the provider number from a second phone. Run 4.1 to 4.3 with the app (a) in the foreground,
(b) in the background, (c) swiped away, (d) after 30 minutes idle with the screen off (Doze), and
(e) after a reboot without opening the app.

| # | Steps | Expected |
|---|---|---|
| 4.1 | Let it ring, phone unlocked | Heads-up notification with Answer and Decline within a few seconds; ringtone and vibration follow the ringer mode |
| 4.2 | Let it ring, phone locked | The incoming screen over the lock screen; Answer works without unlocking |
| 4.3 | Answer | Two-way audio within about 2 s, for the whole call; the notification changes to ongoing in place. Listen at the caller's end: a silenced microphone is only noticed there |
| 4.4 | Decline | The caller is rejected promptly; no missed-call notification |
| 4.5 | Let it ring out | Stops at about 30 s; one missed-call notification and a missed entry in recents |
| 4.6 | The caller hangs up after 5 s | Ringing stops within about 2 s; one missed-call notification |
| 4.7 | The caller hangs up as you answer | The call ends; it does not stay connecting |
| 4.8 | Answer at second 28 | Connects or ends; never an active call without audio |
| 4.9 | Phone offline for a minute while called | No ringing when it comes back; one missed-call notification with the time of the call, within an hour at most, and the call is in recents |
| 4.10 | Second incoming call during a call of this app | The caller gets busy; one missed-call notification |
| 4.11 | Push delivered with normal priority, app in the background | No crash. If Android refuses the service, the call is declined with one missed-call notification |
| 4.12 | Two devices on one account, answer on one | The other stops ringing, without a missed-call notification |
| 4.13 | Two devices, permissions missing on one | Record whether that device's decline also stops the other |
| 4.14 | Withheld caller ID | Shown as unknown caller |
| 4.15 | Do Not Disturb with calls allowed and not allowed; battery saver | No ringing when Do Not Disturb filters calls. Record the rest |
| 4.16 | Do Not Disturb with calls and messages allowed from starred contacts only: a call and a text from a starred contact, then from an unknown number. Once more with the app in the work profile | The first ring and sound, the second do not. Work profile: only contacts starred there count |
| 4.17 | Two devices on one account, the event stream blocked on the second. Answer on the first, then on the second while it still rings | The second shows the call as ended; the first stays connected |
| 4.18 | A call from a number in the contacts, and one from a number that is not | The first shows the contact's name in the notification, on the call screen and in recents |
| 4.19 | A push that arrives after the caller hung up | Rings for a moment at most, until the event stream reports the end |

## 5. Audio routing

Telecom owns routing. The app only asks for an endpoint; it never sets the audio mode or the
communication device.

| # | Steps | Expected |
|---|---|---|
| 5.1 | Answer with nothing connected | Earpiece |
| 5.2 | **Speaker on and off** | The route and the picker follow; no echo at the far end (new WebRTC library, first check) |
| 5.3 | Plug and unplug a wired headset during a call | Audio moves to it and back |
| 5.4 | **Bluetooth headset connected before, and during, a call** | The picker lists it by name; audio on the headset, including its microphone |
| 5.5 | Two Bluetooth devices connected | Both can be selected |
| 5.6 | Turn the headset off during a call | Back to the earpiece; the call survives |
| 5.7 | Answer and hang up with the headset button | Both work, and the microphone is live. For the answer see rows 2.23 to 2.25 |
| 5.8 | Mute in the app, then on the headset | The far end hears nothing while muted; the app shows the same state |
| 5.9 | Play music after a call | Volume and routing are normal; `adb shell dumpsys audio` shows the normal mode |
| 5.10 | Volume keys during a call | They change the call volume |
| 5.11 | Android Auto, car kit, watch, if available | Record the behaviour, including the microphone after answering there |
| 5.12 | Mute an app call, answer a SIM call, come back | The screen shows whether the microphone is really muted: Telecom may have ended the mute |
| 5.13 | Open the audio picker with a wired headset plugged in, and with two Bluetooth devices | Every device once, in a fixed order, and the one in use is marked |

## 6. SIM calls and other calling apps

| # | Steps | Expected |
|---|---|---|
| 6.1 | During an app call, answer a SIM call | The app call goes on hold: no audio in either direction |
| 6.2 | End the SIM call, resume | Audio returns both ways |
| 6.3 | During an app call, decline a SIM call | The app call continues |
| 6.4 | During a SIM call, receive an app call and answer it | The SIM call is held or ended; no mixed audio |
| 6.5 | During a SIM call, place an app call | The SIM call is held, or the app call fails; no mixed audio |
| 6.6 | Another VoIP app rings during an app call | As 6.1 and 6.3 |
| 6.7 | **prod: mute for 2 minutes, unmute and talk; hold for 2 minutes, resume and talk** | The caller hears you again each time. Cloudflare drops a track without media for 30 s, so the app must keep sending silence; if it fails, note the duration |

## 7. Hold and DTMF (prod)

| # | Steps | Expected |
|---|---|---|
| 7.1 | Hold and resume | The remote party hears silence, then audio again |
| 7.3 | Keypad against an IVR, digits typed quickly | Every digit arrives, in order |
| 7.4 | Backend answers `501` to DTMF | The keypad is disabled for the rest of the call and says why; the call continues |

## 8. Notifications, lifecycle and network

| # | Steps | Expected |
|---|---|---|
| 8.1 | Press Home during a call, tap the notification | Ongoing notification with Hang up; tapping it returns to the call |
| 8.2 | Hang up from the notification | The call ends; the notification goes |
| 8.3 | Rotate, switch dark mode, change the font scale during a call | The call survives |
| 8.4 | Swipe the app away during a call | The call continues with audio both ways |
| 8.5 | Tap a missed-call notification | Opens recents; calling back from there works |
| 8.6 | Wi-Fi to mobile data during a call | Audio continues after at most a short gap, with no new request to the backend. If the call ends after about 20 s, the SFU did not accept the new address |
| 8.7 | Airplane mode for 15 s during a call | As 8.6 |
| 8.8 | **Sign out, then call the number** | The app closes and is gone from the recent apps. This device does not ring; no notification of the app is left. Opened again, the app shows the login. Its permissions are still given |
| 8.14 | Settings > Sign out | The question says that the messages are deleted here, and that those that are not on another phone as well are lost. Cancel changes nothing |
| 8.12 | prod: sign out in airplane mode | After 3 s at most as 8.8 |
| 8.13 | After 8.8: `adb shell run-as codes.thisguy.apps.flarephone.mock find . -type f` | No database, preferences or messages |
| 8.9 | Open Settings during a call, and while a call rings; also with the sign-out question already open when the call comes in | Sign out is disabled until the call is over, in both places |
| 8.11 | prod: revoke the token at the backend, (a) with the app open, (b) in the background, (c) during a call | (a) and (b) A notification and a bar in the app ask for a new sign-in; the messages stay, and nothing can be called or sent. (c) The call ends here after about 15 s, and for the other party within about 90 s. After signing in again, texts that were waiting are sent |
| 8.10 | Force-stop the app during a call; repeat with the network off for good | The backend ends the call after about 90 s; the line can place calls again |

## 9. System call log

| # | Steps | Expected |
|---|---|---|
| 9.1 | Make and receive calls, open the stock Phone app's history | Record whether the app's calls are listed; the Phone app decides whether it shows them. The app's own recents are complete either way |
| 9.2 | If listed: tap the entry to call back | The app's dial pad opens with that number; nothing is dialled automatically |
| 9.3 | If listed: a missed call | Appears as missed |

### Contact card

Android 17 QPR2 or later, and a contacts app that supports the People Directory; record which one, and its version. If nothing
shows up, leave the phone on the charger overnight. `adb logcat -s PeopleDirectory` has whether Android accepted the refresh.

| # | Steps | Expected |
|---|---|---|
| 9.4 | **Sign in, open a contact with a phone number** | The card offers "Voice call" and "Message" with Flarephone, also if Flarephone may not read the contacts. Record how long it takes |
| 9.5 | Tap both | The call is placed at once, like with the call button; the conversation with that number opens |
| 9.6 | After a call from the card: go back out of the app, then open it from the recent apps; turn the phone during the call | No second call |
| 9.7 | Voice call without the microphone permission; during another call of the app | As rows 1.2 and 2.16 |
| 9.8 | A contact with an e-mail address only, one with a short code | Flarephone is not offered |
| 9.9 | Sign out, open the contact again; if Flarephone is still offered, tap "Voice call", then sign in | The sign-in screen. No call after it. Record when the offer goes away |
| 9.10 | 9.4 and 9.5 with Flarephone in the work profile: (a) a work contact, (b) a personal contact, (c) with the profile paused | Record all |
| 9.11 | `adb shell am start -n <application id>/codes.thisguy.apps.flarephone.ui.PeopleInteraction` | Refused: "Permission Denial". If adb itself has the permission: the app opens and nothing else happens |
| 9.13 | Select the other line in Settings; sign in with an account that has no line, and give it one later | `adb logcat -s PeopleDirectory` has a new request for a refresh each time |
| 9.12 | On a version before QPR2: sign in, call, text | All works; nothing on the contact card |

### Calls from the Phone app

With a SIM, in the personal profile. `adb logcat -s Telecom:I FlareCall` has what Android asked and was told.

| # | Steps | Expected |
|---|---|---|
| 9.14 | Settings > Offer Flarephone | Android asks whether Flarephone may be the call redirecting app. Agreed: the switch is on, and "Always use Flarephone" can be used. Refused: off, with a message. Refused with "Don't ask again", then tapped again: the message at once |
| 9.15 | 9.14 after refusing one of the phone, microphone and notifications permissions twice; take one away later | A message about the permissions; the switch stays off; it goes off. Allowed in Android's settings, it works |
| 9.16 | **Dial a number in the Phone app** | The question is in front and stays there, with the contact's name if Flarephone may read contacts. Record what is seen of the Phone app's call screen, whether there is a tone, and whether its history has an entry |
| 9.17 | **9.16 with Flarephone not running** (`adb shell am kill <application id>`) | The same. Record how long it takes; after 5 s Android cancels the call and says that the app did not respond |
| 9.18 | **"SIM"** | The call goes out over the SIM, and the question does not come again. With two SIMs: over the one chosen in the Phone app |
| 9.19 | "Flarephone" | As if dialled in the app; the call screen opens |
| 9.20 | Back; a tap beside the question; Home, then dial another number | No call; no call; a question about the new number only |
| 9.21 | **"Always use Flarephone", then dial again** | No question, the call screen of Flarephone opens. Turned off in the app's settings, it asks again |
| 9.22 | Dial the voicemail (hold 1), a short code, `*#06#`, and a code such as `*100#` | As without Flarephone |
| 9.23 | Dial during a call of Flarephone; during a SIM call; from a headset or watch with the phone locked, and with its screen off but not locked (screen lock "None") | Over the SIM; the question; over the SIM both times. Record what happens to the first call |
| 9.24 | In the car, or with `adb shell cmd uimode car yes`, without and with "Always use Flarephone" | Over the SIM; with Flarephone |
| 9.25 | Dial `<number>,123`; start a video call; "SIM" each time | Known limits: the digits are not sent; it is a call without video |
| 9.26 | Choose another call redirecting app, or none, in Android's settings; come back to the app | The switch is off, and nothing is asked any more |
| 9.27 | Sign out with the offer on, then dial; do the same with the sign-in refused (row 8.11) | Over the SIM, without a question |
| 9.28 | Flarephone in the work profile; in private space | The switch is disabled and says why |
| 9.29 | Abroad, or with a SIM of a country other than the line's: dial a local number without the country code | The question has the number with the country code of the network, and that one is called. "SIM" calls it as dialled |

Do not test emergency numbers.

## 10. Messaging

No SMS permission is requested and the system SMS app is not involved in any of these.

| # | Flavor | Steps | Expected |
|---|---|---|---|
| 10.1 | prod | **Send SMS** to a real phone | Arrives from the line's number; status goes from the clock to sent and delivered |
| 10.2 | prod | **Receive SMS**, app in background | Notification with the sender's contact name (or number) and the text within a few seconds; tapping opens the thread; unread badge clears when the thread is read |
| 10.3 | prod | Receive SMS, app swiped away, device in Doze | Notification still arrives (high-priority push) |
| 10.4 | prod | **Send MMS** with a photo from the picker | The recipient gets the picture; a large photo is accepted, or the message is marked failed (413) |
| 10.5 | prod | **Receive MMS** with a picture, then one with an unsupported type (for example a vCard) | The picture shows in the conversation; other types show as a file name (the app cannot open them) |
| 10.6 | both | **Retry**: airplane mode on, send two texts, airplane mode off | Messages stay queued, then send automatically in order, exactly once each |
| 10.7 | both | Send, then force-stop the app before it is sent, reopen | The message is still queued and is sent once (WorkManager, and an id chosen by the app); no duplicate at the recipient |
| 10.8 | prod | Backend returns an error for a send (invalid number) | Marked failed; Retry is offered; Retry sends the same message (same id) again |
| 10.9 | prod | Take a line away from the account that has a conversation; then take away the last line | The conversation can be read but not answered, with a message that says why. Without any line, calls and new messages are refused with a message |
| 10.10 | both | Group message to two numbers | One conversation with both participants |
| 10.11 | all | Open an `sms:` link in a browser (`ACTION_VIEW`); then an app that uses `ACTION_SENDTO` | The first can offer the app next to the system SMS app; the second goes to the default SMS app. In this app the composer opens with the recipient (and body) filled; nothing is sent automatically. Record chooser behaviour per OEM |
| 10.12 | prod | Receive a text during an active call | Notification arrives; call audio is unaffected |
| 10.13 | prod | Two devices on one account: read a thread on one | The unread count and the notification go on the other one, too |
| 10.15 | prod | Receive three texts in one conversation without opening it | One notification that lists all three |
| 10.17 | both | Send a text, then `adb shell dumpsys jobscheduler codes.thisguy.apps.flarephone.mock` (or the prod id) | The job of `hourly-sync` is due an hour after the last sync or push; opening the app and receiving a text move it |
| 10.18 | prod | Block FCM (its hosts), receive a text and miss a call, then wait an hour, or open the app | Each is announced once, as if it had been pushed |

### Where messages are kept (prod)

| # | Steps | Expected |
|---|---|---|
| 10.20 | **Receive a text and a picture, with the app closed** | The backend gets `POST /queue/confirm` within seconds, for the picture after its download, and its queue for this device is empty |
| 10.21 | 10.20 with the second phone of the account switched off for some days | It gets everything once it is on again |
| 10.28 | Pause the work profile for a weekend | Missed calls and texts appear by themselves after it; no new sign-in |

### Locked phone (prod, on a phone with a PIN and a fingerprint)

Lock it with the power button and wait 10 seconds. `adb shell dumpsys trust` shows `deviceLocked=1`.

| # | Steps | Expected |
|---|---|---|
| 10.50 | **Locked: receive a text. Repeat with the app swiped away from the recent apps before** | Sender and "New message", no words |
| 10.51 | **Unlock with the fingerprint, with the face, with the PIN; tap the notification** | The conversation with the text, each time. Record how long it takes until the notification itself has the words, if it gets them at all |
| 10.52 | **Locked, process gone: receive a call; answer without unlocking; talk; hang up** | As always. Record the time from the start of the process to the ringing and compare it with the version before: `adb logcat -v time -s ActivityManager:I FlareCall:I \| grep -E 'Start proc .*flarephone\|phase=RINGING'` |
| 10.53 | Locked: let a call ring out; then read a new text on the second phone of the account | One missed call with the name; the notification of the text goes |
| 10.54 | Write a text and send a picture to a number in airplane mode, lock the phone, network back on | Both go out while it is locked (pictures: once the backend takes them) |
| 10.55 | Press the power button while it rings, and during a call | The call goes on, its entry is in Recents after unlocking |
| 10.56 | Restart the phone; receive a text and a call before the first unlocking; unlock | Nothing before it. Then the text arrives, and the call as missed |
| 10.57 | Change the PIN; remove the screen lock; set one again. Open the app after each | Everything is there |
| 10.58 | Leave the phone locked for more than a week, with texts arriving. Unlock, open the app, receive another text | All texts with their words. The keys change only after the unlocking |
| 10.59 | App in a work profile with its own lock: lock the phone, receive a text at once, and again after the profile has locked | The first may come with its words, the second without |
| 10.60 | Recent apps; a screenshot of a conversation | An empty card; the screenshot works |
| 10.61 | Smart Lock (trusted place or device), phone locked there | Record whether the words are shown |

### Android's copy to a new phone

The script `test_d2d.sh` from [Android's guide](https://developer.android.com/identity/data/testingbackup) plays it on
one phone: it copies, uninstalls, installs again and copies back. **It deletes the app's data**, so use an account
without messages that matter. `adb logcat -s BackupManagerService PFTBT BackupXmlParserLogging` shows what happens.

| # | Steps | Expected |
|---|---|---|
| 10.22 | **mock, then prod: `test_d2d.sh <application id>`, open the app** | All texts, pictures and calls are there and can be read. The bar at the top asks for the sign-in; no text can be sent before it |
| 10.62 | **10.22 with a text that came while the phone was locked and was not opened since; then once more with the phone locked when the copy starts** | The text is there, with its words. Locked: the app opens with the sign-in and no messages, and after it the code comes up |
| 10.63 | `adb shell run-as <application id> ls databases` after the script, before and after opening the app (debug build) | `copy.db` before; `messages.db` and `phone.db` after, and nothing else |
| 10.23 | **10.22 (prod), sign in with the same account** | Calls and texts work. Nothing is announced a second time, and no notification says that something is missing |
| 10.24 | Before the script: send a text in airplane mode, and read one. Airplane mode off only after it, then sign in | The text goes out once. On another phone of the account the other one is read |
| 10.25 | 10.22, then sign in with another account | Refused: the phone holds the messages of the first one |
| 10.26 | **Set up a new phone (reset, if need be) from the old one with a cable or over Wi-Fi, and have it copy the apps. Keep both** | As 10.22 and 10.23. Both phones are signed in, and both ring. A text that waited on the old phone goes out once. Record whether the setup keeps the old phone unlocked, and lock it halfway in a second try. What came between the copy and the sign-in is only on the old phone, until “Get messages from another phone” brings it. Do the same with a Samsung phone and its Smart Switch, and record the result |
| 10.27 | `adb shell bmgr backupnow <application id>` with the usual transport, then uninstall, install, open | The app is refused or nothing is stored; it opens with the sign-in and no messages |
| 10.29 | 10.26 with the app in a work profile of the old phone | The new one starts without messages |

### Messages from another phone (prod, two phones)

O has the messages, N is new. Before 10.30 check on O that Android has accepted the link:
`adb shell pm get-app-links codes.thisguy.apps.flarephone.internal` says `flarephone.app: verified`.

| # | Steps | Expected |
|---|---|---|
| 10.30 | **Sign in on N. Point O's camera app at the code, app on O not running; tap the link** | N: the code by itself after the sign-in. O: Flarephone at once with "Send your messages to this phone?"; no chooser, no browser, no other screen of the app for longer than a blink |
| 10.31 | **Go on: Send, unlock, choose N with Quick Share, accept on N, "Choose the file" on N** | The share window says "Choose your new phone with Quick Share." N's file picker opens in the folder Quick Share and shows "Flarephone messages". Then all texts, pictures, calls and read marks are on N; nothing is announced |
| 10.32 | 10.30 with O (a) in a conversation with the keyboard open, (b) with the new-message dialog open, (c) in a call, (d) locked, with the camera opened from the lock screen | The question is in front each time. (c) The call goes on. (d) Only after unlocking |
| 10.33 | 10.30, then Back or Cancel on the question | The camera app is in front again. Flarephone is where it was before. Opened from the recent apps, it does not ask |
| 10.34 | O signed out; then O with the bar "Sign in again". Scan, sign in | The question comes right after the sign-in, and the code on N is still good |
| 10.35 | Camera apps and scanners of other makers, Google Lens, the tile in the quick settings | The same as 10.30. Record those that only show the text or open the page inside themselves |
| 10.36 | O without a fingerprint, with a PIN only; with nothing; a wrong finger five times; cancel | PIN; no question for a lock; Android offers the PIN; the question of 10.30 stays and nothing is sent |
| 10.37 | Turn O at every step, also with the lock question and the share window in front. The same on N, also in the file picker | Nothing is lost or asked twice; the code on N stays the same |
| 10.38 | As 10.37, with "Don't keep activities", and with `adb shell am kill` while the share window or the file picker is in front | O: the question or "Share again" is there. N: the same code, and the file fits |
| 10.39 | A history with 1 GB of pictures. N's and O's screens are left alone | Both screens stay on and show how far it is. Record how long it takes, and whether Quick Share still gets the file if it is accepted only after minutes |
| 10.40 | During 10.39 go back on N, or force-stop it. Scan again, send again | What had come is there; then everything, once |
| 10.41 | Choose another file; a file for an earlier code; N and O with different Google accounts | "not for this code" twice; O says that the code is not from a phone of this account |
| 10.42 | Read a text on O and get one delivered while the file is on its way | Read and delivered on N, too, soon after "Done" |
| 10.43 | **Flarephone in the work profile of O, or of N, or of both; camera of the personal profile, then of the work profile** | Personal camera: the page flarephone.app/pair, which leads to the scanner in Settings. Work camera: as 10.30. Record what the share window offers, and whether N's picker reaches the file |
| 10.44 | Set an app lock or a maker's second space, if there is one | Record |

## 11. Build variants

| # | Steps | Expected |
|---|---|---|
| 11.1 | Build `mockDebug` | Builds with a warning and runs; no Firebase crash at start; push registration skipped |
| 11.2 | Build `prodDebug` | Builds and runs; outgoing calls work; the phone does not ring, and messages come in when the app is opened |
| 11.3 | **The published app** | After login the backend receives the `installationId` with `POST /queue`, and a push sent to that id (`fid`) arrives. After a sign-out and a new login the id is another one |
| 11.4 | As 11.3, but sign in while Google Play services cannot reach FCM (for example with its hosts blocked), then unblock | The registration is repeated and reaches the backend without another sign-in |

## 12. Open questions

- Does the microphone stay live after the user leaves the call screen (row 2.22)? It did on the Pixel. In
  the AOSP sources, a service that got the microphone while an activity was visible keeps it.
  `adb shell dumpsys activity services codes.thisguy.apps.flarephone` shows the types and the while-in-use
  state of the call service.
- Does the microphone track survive a long mute or hold on a real backend (row 6.7)? The WebRTC library
  stops recording when its track is disabled, so the app mutes the recorder instead.
- Is the ringback audible on Android 17 (rows 2.2 and 2.26)? `adb shell dumpsys audio` lists muted
  playback under hardening.
- Do the makers' notification systems repeat the ringtone until the notification changes, and stop it
  then (rows 2.8 and 2.28)? Channel settings are fixed when the app first creates the channel; reinstall
  the app if they were changed by hand.
- Which component sets the audio mode, and do WebRTC's audio module and Telecom agree on it (rows
  5.1, 5.9)?
- Do stock Phone apps show the app's entries (row 9.1)?
- Does a call that is refused right after a push reach the backend as declined, or does Android stop
  the process first? Then the caller hears ringback until the backend's timer ends.
