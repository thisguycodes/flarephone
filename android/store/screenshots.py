#!/usr/bin/env python3
"""Photographs the app installed on the connected emulator, for the store listing.

    screenshots.py <package> <output folder>             the mock flavor
    screenshots.py <package> <output folder> --sign-in   prod, installed over it: only checks that it starts

Only the screens named in main() are taken; the Settings tab with its developer tools is none of
them. The run goes on with a real call and with the messages for and from another phone, so it also shows that
the shrunk build works. Then calls from the phone's own Phone app, a locked phone, the app in a work profile, and Do Not Disturb. Android's
Keystore and SQLCipher are not in the unit tests: that they work, and that nothing readable is on the disk, shows only here.
"""
import json
import pathlib
import re
import sqlite3
import subprocess
import sys
import tempfile
import time

PACKAGE, OUT = sys.argv[1], pathlib.Path(sys.argv[2])
NAME, NUMBER, NUMBER_SHOWN = "ThisGuy", "+12025550123", "+1 202-555-0123"
PERMISSIONS = ("RECORD_AUDIO", "POST_NOTIFICATIONS", "CALL_PHONE", "READ_CONTACTS")
PIN = "1234"
SCHEMA = pathlib.Path(__file__).parent.parent / "app/schemas/codes.thisguy.apps.flarephone.data.AppDatabase/6.json"


def adb(*command, **options):
    return subprocess.run(["adb", *command], check=True, capture_output=True, timeout=60, **options).stdout


def shell(command):
    return adb("shell", command).decode()


def find(label):
    """The centre of the element with this text or description, or None."""
    shell("uiautomator dump /sdcard/ui.xml")
    for node in re.findall(r"<node[^>]*>", shell("cat /sdcard/ui.xml")):
        texts = re.findall(r'(?:text|content-desc)="([^"]*)"', node)
        if any(re.fullmatch(label, text) for text in texts):
            x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
            return (x1 + x2) // 2, (y1 + y2) // 2
    return None


def wait_for(label, seconds=40):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        try:
            if place := find(label):
                return place
        except subprocess.CalledProcessError:
            pass  # The screen was still moving.
        time.sleep(0.5)
    fail(f"'{label}' did not appear")


def fail(reason):
    adb_screen(OUT / "failed.png")
    print(shell("logcat -d -t 400"), file=sys.stderr)
    sys.exit(f"{reason}, see failed.png")


def tap(label):
    x, y = wait_for(label)
    shell(f"input tap {x} {y}")


def adb_screen(file):
    file.write_bytes(adb("exec-out", "screencap", "-p"))


def photograph(name):
    time.sleep(1.5)
    adb_screen(OUT / f"{name}.png")
    print("took", name)


def prepare():
    shell("wm size 1080x1920 && wm density 420")
    for scale in ("window_animation_scale", "transition_animation_scale", "animator_duration_scale"):
        shell(f"settings put global {scale} 0")
    # A quiet status bar.
    shell("settings put global sysui_demo_allowed 1")
    for command in ("enter", "clock -e hhmm 0900", "battery -e level 100 -e plugged false",
                    "network -e wifi show -e level 4 -e fully true", "notifications -e visible false"):
        shell(f"am broadcast -a com.android.systemui.demo -e command {command}")
    allow()
    contacts = "content insert --uri content://com.android.contacts"
    shell(f"{contacts}/raw_contacts --bind account_type:n: --bind account_name:n:")
    row = re.search(r"_id=(\d+)", shell("content query --uri content://com.android.contacts/raw_contacts --projection _id"))[1]
    data = f"{contacts}/data --bind raw_contact_id:i:{row} --bind mimetype:s:vnd.android.cursor.item"
    shell(f"{data}/name --bind data1:s:{NAME}")
    shell(f"{data}/phone_v2 --bind data1:s:{NUMBER} --bind data2:i:2")


def allow(user=0):
    for permission in PERMISSIONS:
        shell(f"pm grant --user {user} {PACKAGE} android.permission.{permission}")
    shell(f"appops set --user {user} {PACKAGE} USE_FULL_SCREEN_INTENT allow")


def launch():
    shell(f"monkey -p {PACKAGE} -c android.intent.category.LAUNCHER 1")


def check_sign_in():
    """The mock was signed in: its data must be gone. The second look is for a crash in the background."""
    shell("input keyevent KEYCODE_WAKEUP")
    launch()
    wait_for("Sign in with Google")
    time.sleep(10)
    wait_for("Sign in with Google", seconds=5)


def main():
    prepare()
    launch()
    tap("Sign in with Google")

    wait_for("Keypad")
    for digit in "2025550123":
        tap(digit)
    photograph("1")
    tap("Recents")
    wait_for(NAME)
    photograph("2")
    tap("Messages")
    wait_for(NAME)
    photograph("3")

    # From the lock screen, where the call opens by itself.
    shell("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    incoming()
    wait_for("Answer")
    photograph("4")
    shell("cmd uimode night yes")
    tap("Answer")
    wait_for(r"00:\d\d")
    photograph("5")
    tap("Hang up")

    shell("wm dismiss-keyguard")

    with_another_phone()
    from_phone_app()
    locked()
    in_work_profile()
    do_not_disturb()
    data_of_an_earlier_version()


def with_another_phone():
    """The mock plays the other phone each time; the encryption is real. Nothing of this is photographed."""
    # As a camera app opens the link: without naming the app, so that a chooser or a browser would show. In the shop
    # Android checks the website for this; the key of this build is not there.
    shell(f"pm set-app-links --package {PACKAGE} STATE_APPROVED flarephone.app")
    link = "https://flarephone.app/pair#" + 78 * "1"
    shell(f"am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d '{link}'")
    wait_for(r"Send your messages to this phone\?")
    tap("Cancel")

    launch()
    tap("Settings")
    tap("Send messages to another phone")
    tap("Send")
    # Android's share window; this emulator has nothing to share with. Before it says so, it ignores the back key.
    wait_for(r"No apps can perform this action\.")
    shell("input keyevent KEYCODE_BACK")
    tap("Done")

    tap("Get messages from another phone")
    wait_for("Code for your other phone")
    shell("input swipe 540 1400 540 400 500")
    tap("Choose the file")
    tap("Flarephone messages.*")
    wait_for(r"Your messages are on this phone now\..*")
    tap("Done")


def in_work_profile():
    """A second installation, in a work profile of the same phone: sign-in, a call, and what is not possible there."""
    user = re.search(r"id (\d+)", shell("pm create-user --profileOf 0 --managed Work"))[1]
    shell(f"am start-user -w {user}")
    shell(f"pm install-existing --user {user} {PACKAGE}")
    allow(user)

    shell(f"am start --user {user} -n {PACKAGE}/codes.thisguy.apps.flarephone.ui.MainActivity")
    tap("Sign in with Google")
    # Android's Keystore does not know this profile before the phone has been locked and unlocked.
    wait_for("Android has not released the key .*")
    shell(f"locksettings set-pin {PIN}")
    lock()
    unlock()
    wait_for("Keypad")
    shell(f"locksettings clear --old {PIN}")
    tap("Recents")
    wait_for(re.escape(NUMBER_SHOWN))  # Contacts of the personal profile are not visible here.
    tap("Settings")
    wait_for("Account")
    shell("input swipe 540 1400 540 400 500")
    wait_for(r"Only possible in the personal profile\.")

    shell("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    incoming(user)
    tap("Answer")
    wait_for(r"00:\d\d")
    tap("Hang up")

    # With a lock of its own.
    shell(f"locksettings set-pin --user {user} {PIN}")
    lock(user)
    incoming(user, text="Marzipan")
    announced_without("Marzipan", user)
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    shell(f"am start --user {user} -n {PACKAGE}/codes.thisguy.apps.flarephone.ui.MainActivity")
    time.sleep(3)
    enter_pin()
    tap("Messages")
    wait_for("Marzipan")


def incoming(user=0, text=None, number=NUMBER):
    """A call, or a text. The allowance is what a real push brings."""
    shell(f"cmd deviceidle tempwhitelist -u {user} -d 10000 {PACKAGE}")
    shell(f"am broadcast --user {user} -n {PACKAGE}/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver --es number {number}"
          + (f" --es text {text}" if text else ""))


def until(done, reason, seconds=40):
    end = time.monotonic() + seconds
    while not done():
        if time.monotonic() > end:
            fail(reason)
        time.sleep(0.5)


def lock(user=0):
    shell("input keyevent KEYCODE_SLEEP")
    until(lambda: re.search(rf"\(id={user},.*deviceLocked=1", shell("dumpsys trust")), f"User {user} did not get locked", seconds=90)


def enter_pin():
    shell(f"input text {PIN}")
    shell("input keyevent KEYCODE_ENTER")


def unlock():
    shell("input keyevent KEYCODE_WAKEUP")
    shell("wm dismiss-keyguard")
    time.sleep(2)
    enter_pin()


def files_with(text, user=0):
    return shell(f"su 0 grep -rlF '{text}' /data/user/{user}/{PACKAGE} || true").strip()


def records(user=0):
    """The app's notifications, as Android lists them."""
    every = shell("dumpsys notification --noredact").split("NotificationRecord(")
    return [record for record in every if f"pkg={PACKAGE} user=UserHandle{{{user}}}" in record]


def do_not_disturb():
    """Its default lets calls and texts through only from starred contacts. Android decides, by what the notification says."""
    shell("content update --uri content://com.android.contacts/contacts --bind starred:i:1")
    shell("cmd notification set_dnd priority")
    stranger = "+12025550177"

    def check(mark, silenced):
        until(lambda: any(mark in record for record in records()), f"No notification with {mark}")
        # The contact may be looked up after the notification was posted.
        time.sleep(3)
        if not all(f"mIntercept={str(silenced).lower()}" in record for record in records() if mark in record):
            fail(f"Do Not Disturb: {mark} should {'' if silenced else 'not '}be silenced")

    incoming(text="Lakritz")
    check(f":{NUMBER}", silenced=False)
    incoming(text="Lakritz", number=stranger)
    check(f":{stranger}", silenced=True)

    for number, silenced in ((NUMBER, False), (stranger, True)):
        incoming(number=number)
        check("category=call", silenced)
        # The button over another app is not in what uiautomator sees.
        shell("cmd statusbar expand-notifications")
        tap("Decline")
        until(lambda: not any("category=call" in record for record in records()), "The call did not end")
        shell("cmd statusbar collapse")
    shell("cmd notification set_dnd off")


def announced_without(text, user=0):
    """The notification of a text that came while the phone was locked, and what is stored of it."""
    until(lambda: any("New message" in record for record in records(user)), "The text was not announced")
    if text in "".join(records(user)):
        fail("The notification shows the text")
    if files := files_with(text, user):
        fail(f"The text can be read in {files}")
    for name in ("messages.db", "phone.db"):
        if "SQLite" in shell(f"su 0 head -c 15 /data/user/{user}/{PACKAGE}/databases/{name} | tr -cd '[:print:]'"):
            fail(f"{name} is not encrypted")


def locked():
    """A phone with a PIN, and the app without a process when the text comes."""
    shell(f"locksettings set-pin {PIN}")
    shell("input keyevent KEYCODE_HOME")
    lock()
    shell(f"am kill {PACKAGE}")
    incoming(text="Marzipan")
    announced_without("Marzipan")

    incoming()
    tap("Answer")
    wait_for(r"00:\d\d")
    tap("Hang up")
    time.sleep(3)

    unlock()
    time.sleep(2)
    shell("cmd statusbar expand-notifications")
    # Android may have given the app the time to fill it in.
    tap("New message|Marzipan")
    wait_for("Text message")
    wait_for("Marzipan")
    if files := files_with("Marzipan"):
        fail(f"The text can be read in {files}")

    # The key must outlive the screen lock: there is no backup.
    shell(f"locksettings clear --old {PIN}")
    shell(f"am force-stop {PACKAGE}")
    launch()
    tap("Messages")
    wait_for("Marzipan")


def data_of_an_earlier_version():
    """An update from a version that did not encrypt. Last, because it clears the app first."""
    shell(f"pm clear {PACKAGE}")
    allow()
    with tempfile.TemporaryDirectory() as folder:
        file = pathlib.Path(folder) / "flarephone.db"
        write_earlier_database(file)
        adb("push", str(file), "/data/local/tmp/flarephone.db")
    data = f"/data/user/0/{PACKAGE}"
    shell(f"su 0 mkdir -p {data}/databases {data}/files/messages")
    shell(f"su 0 cp /data/local/tmp/flarephone.db {data}/databases/")
    shell(f"su 0 cp /system/etc/hosts {data}/files/messages/m1.0")
    shell(f"su 0 chown -R $(su 0 stat -c %u:%g {data}) {data}/databases {data}/files")
    shell(f"su 0 restorecon -R {data}")

    launch()
    tap("Messages")
    wait_for("Nougat")
    left = shell(f"su 0 find {data}/databases {data}/files")
    if "flarephone.db" in left or "files/messages" in left or "files/media/m1.0" not in left or files_with("Nougat"):
        fail(f"The old data was not taken over as it should: {left}")
    # The next to be installed is the real app, which deletes the data of a mock that is signed in.
    tap(r"Sign in again to call and to receive texts\.")
    tap("Sign in with Google")
    wait_for("Keypad")


def write_earlier_database(file):
    schema = json.loads(SCHEMA.read_text())["database"]
    db = sqlite3.connect(file)
    for table in schema["entities"]:
        for item in (table, *table.get("indices", [])):
            db.execute(item["createSql"].replace("${TABLE_NAME}", table["tableName"]))
    for statement in schema["setupQueries"]:
        db.execute(statement)
    db.execute("INSERT INTO state (ownerId, email, name, lines, last, confirmed, id) VALUES ('1', 'thisguy@example.com', 'ThisGuy', '[]', 0, 0, 0)")
    files = json.dumps([{"contentType": "image/png", "fileName": "a.png", "place": "HERE"}])
    db.execute("INSERT INTO messages (id, conversationId, direction, sender, text, attachments, status, sentAt, attempt, read) "
               "VALUES ('m1', ?, 'INBOUND', ?, 'Nougat', ?, 'RECEIVED', 1, 1, 'READ')", (f"line-1:{NUMBER}", NUMBER, files))
    db.execute("PRAGMA user_version = 6")
    db.commit()
    db.close()


def from_phone_app():
    """Calls dialled in the phone's own Phone app. The user must never lose one."""
    shell(f"cmd role add-role-holder android.app.role.CALL_REDIRECTION {PACKAGE}")

    def dial():
        shell("am start -a android.intent.action.CALL -d tel:2025550142")

    dial()
    tap("SIM")
    # Android asks about this call again, and now it must go through.
    until(lambda: "mCallState=2" in shell("dumpsys telephony.registry"), "The call with the SIM did not start")
    shell("input keyevent KEYCODE_ENDCALL")
    time.sleep(3)

    dial()
    tap("Flarephone")
    wait_for(r"00:\d\d")
    tap("Hang up")
    dial()
    tap("Always use Flarephone")
    wait_for(r"00:\d\d")
    tap("Hang up")
    time.sleep(3)
    dial()
    wait_for(r"00:\d\d")
    tap("Hang up")


OUT.mkdir(parents=True, exist_ok=True)
check_sign_in() if "--sign-in" in sys.argv else main()
