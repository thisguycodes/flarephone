# Manual device test matrix

**Status: a few rows of section 2 have been run on one phone; nothing else has.** Real audio, Telecom
routing, Bluetooth, FCM wake-up and lock-screen behaviour can only be checked on a physical device.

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
Rows marked **prod** need a backend that implements [`backend-api.yaml`](../../docs/backend-api.yaml), a
`google-services.json`, and a provider number routed to Cloudflare.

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

## 1. Calling setup

| # | Steps | Expected |
|---|---|---|
| 1.1 | Fresh install, sign in | The setup checklist shows two steps: notifications and microphone. No SMS, phone or contacts permission prompt |
| 1.2 | Do each step | One system prompt per step; the step shows as done after returning to the app |
| 1.3 | Leave one step open, try to place a call from the dial pad, recents and a conversation | No call; the app leads to the checklist |
| 1.4 | Leave one step open, send the adb call of section 2 | No ringing. The call is declined; one missed-call notification (none is visible while notifications are off) and a missed entry in recents |
| 1.5 | Take one of the two away in the system settings after setup, repeat 1.3 and 1.4 | Same |
| 1.6 | Refuse a permission until Android stops asking, tap the step again | The app's system settings page opens |
| 1.7 | Open Recents with at least one call in it, tap Allow on the contacts line | The contacts permission is asked for here only, and the line does not come back. Allowed: names replace numbers in recents, conversations, calls and notifications. Refused: numbers are shown, everything else works |
| 1.8 | Default apps settings; calling accounts of the stock Phone app | Flarephone is not offered as Phone app or SMS app, and is not listed as a calling account |
| 1.9 | Install mock and prod side by side | Separate data |
| 1.10 | Turn off full-screen notifications for the app in the system settings, lock the phone, send the adb call of section 2 | The call rings as a notification with Answer and Decline; Answer works after unlocking. Outgoing calls are not affected |
| 1.11 | Contact button on the dial pad and in the new-message dialog, without the contacts permission | The system's contact picker opens; the chosen number is filled in |

## 2. Mock flavor walkthrough

Build and install `mockDebug`, sign in with anything, do the calling setup. No network needed.

| Number | Behaviour |
|---|---|
| any other valid number | far end answers after about 3 s |
| `+12025550101` | answers; about 5 s after you hang up it calls you back |
| `+12025550102` | busy after about 1.5 s |
| `+12025550103` | never answers; the call times out after 30 s |
| `+12025550104` (texted) | message fails |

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
| 2.1 | Sign in | Two lines (Personal `+12025550100`, Work `+12025550199`); recents and three conversations are pre-filled |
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
| 2.20 | Send a picture | It is delivered and still shown; an auto-reply arrives |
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
| 2.34 | Dial `*67#`, then `555-0100` | "That isn't a valid phone number"; no call |
| 2.35 | Send two messages in one conversation, the first with airplane mode on, then off | They arrive in order. A message that fails does not hold up the next one |

The mock sends no push for a second incoming call while one is up; that case is row 4.10.

## 3. Outgoing calls (prod)

| # | Steps | Expected |
|---|---|---|
| 3.1 | Call a real phone, answer there | Ringback until the answer; two-way audio; the duration starts at the answer |
| 3.2 | The callee rejects | The call ends; no notification left behind |
| 3.3 | Hang up before the callee answers | The callee's phone stops ringing |
| 3.4 | Backend unreachable | The call fails after a few attempts and is not left dialing; the callee is not called once the backend is back |
| 3.5 | Open a `tel:` link in a browser (`ACTION_VIEW`); then an app that uses `ACTION_DIAL` | The first can offer Flarephone: the dial pad opens filled in, nothing is dialled automatically. The second goes to the default Phone app |
| 3.6 | Dial in the stock Phone app | An ordinary SIM call; Flarephone is not involved |
| 3.7 | Dial a national number, and one on a line from another country | Read in the numbering plan of the line, not of the phone |
| 3.8 | 10-minute call with the screen off | Continuous audio both ways |
| 3.9 | Press Home during ringback | Ringback continues; after the answer the callee hears you |
| 3.10 | Dial `*98`, and a number with `*67` in front | No call; no other number is dialled |

Do not dial emergency numbers, also not to check what the app does with them. It opens the phone's own
dialer with the number filled in; a unit test covers that.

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
| 4.9 | Phone offline for a minute while called | No ringing when it comes back; the call is in recents after the next sync |
| 4.10 | Second incoming call during a call of this app | The caller gets busy; one missed-call notification |
| 4.11 | Push delivered with normal priority, app in the background | No crash. If Android refuses the service, the call is declined with one missed-call notification |
| 4.12 | Two devices on one account, answer on one | The other stops ringing, without a missed-call notification |
| 4.13 | Two devices, setup incomplete on one | Record whether that device's decline also stops the other |
| 4.14 | Withheld caller ID | Shown as unknown caller |
| 4.15 | Do Not Disturb with calls allowed and not allowed; battery saver | No ringing when Do Not Disturb filters calls. Record the rest |
| 4.16 | Do Not Disturb with calls allowed from starred contacts only: a call from a starred contact, then one from an unknown number | The first rings, the second does not |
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
| 7.4 | Backend answers `501` to DTMF | The keypad is disabled for the rest of the call; the call continues |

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
| 8.8 | **Sign out, then call the number** | The app closes. This device does not ring; no notification of the app is left. Opened again, the app shows the login, and asks for its permissions after it. Also sign out in airplane mode |
| 8.9 | Open Settings during a call, and while a call rings | Sign out is disabled until the call is over |
| 8.11 | prod: revoke the token at the backend, (a) with the app open, (b) in the background, (c) during a call | (a) The app closes. (b) Nothing is shown; the next start shows the login. (c) The call ends here at once, and for the other party within about 90 s |
| 8.10 | Force-stop the app during a call; repeat with the network off for good | The backend ends the call after about 90 s; the line can place calls again |

## 9. System call log

| # | Steps | Expected |
|---|---|---|
| 9.1 | Make and receive calls, open the stock Phone app's history | Record whether the app's calls are listed; the Phone app decides whether it shows them. The app's own recents are complete either way |
| 9.2 | If listed: tap the entry to call back | The app's dial pad opens with that number; nothing is dialled automatically |
| 9.3 | If listed: a missed call | Appears as missed |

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
| 10.13 | prod | Two devices on one account: read a thread on one | Known limit: the other keeps its unread count and notification |
| 10.14 | all | Check the system SMS app | None of the app's messages appear there, and SIM texts do not appear in this app |
| 10.15 | prod | Airplane mode on, read a thread with unread messages, airplane mode off | The badge stays cleared |
| 10.15 | prod | Receive three texts in one conversation without opening it | One notification that lists all three |
| 10.16 | both | New message to a valid and an invalid number | "That isn't a valid phone number"; nothing is sent to either |
| 10.17 | both | Send a text, then `adb shell dumpsys jobscheduler codes.thisguy.apps.flarephone.mock` (or the prod id) | The job of `hourly-sync` is due an hour after the last sync; opening the app moves it |

## 11. Build variants

| # | Steps | Expected |
|---|---|---|
| 11.1 | Build `mockDebug` without `app/google-services.json` | Builds with a warning and runs; no Firebase crash at start; push registration skipped |
| 11.2 | Build `prodDebug` without `google-services.json` | Builds and runs; outgoing calls and manual sync work; incoming calls and message pushes do not arrive (documented limitation) |
| 11.3 | **Build `prodDebug` with `google-services.json`** | After login the backend receives `PUT /devices/{installationId}`, and a push sent to that id (`fid`) arrives. After a sign-out and a new login the id is another one |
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
