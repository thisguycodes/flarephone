#!/usr/bin/env python3
"""Photographs the app installed on the connected emulator, for the store listing.

    screenshots.py <package> <output folder>             the mock flavor
    screenshots.py <package> <output folder> --sign-in   prod, installed over it: only checks that it starts

Only the screens named in main() are taken; the Settings tab with its developer tools is none of
them. The run goes on with a real call and with the messages for and from another phone, so it also shows that
the shrunk build works. Last, calls from the phone's own Phone app, and the app in a work profile.
"""
import pathlib
import re
import subprocess
import sys
import time

PACKAGE, OUT = sys.argv[1], pathlib.Path(sys.argv[2])
NAME, NUMBER, NUMBER_SHOWN = "ThisGuy", "+12025550123", "+1 202-555-0123"
PERMISSIONS = ("RECORD_AUDIO", "POST_NOTIFICATIONS", "CALL_PHONE", "READ_CONTACTS")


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
    for permission in PERMISSIONS:
        shell(f"pm grant {PACKAGE} android.permission.{permission}")
    shell(f"appops set {PACKAGE} USE_FULL_SCREEN_INTENT allow")
    contacts = "content insert --uri content://com.android.contacts"
    shell(f"{contacts}/raw_contacts --bind account_type:n: --bind account_name:n:")
    row = re.search(r"_id=(\d+)", shell("content query --uri content://com.android.contacts/raw_contacts --projection _id"))[1]
    data = f"{contacts}/data --bind raw_contact_id:i:{row} --bind mimetype:s:vnd.android.cursor.item"
    shell(f"{data}/name --bind data1:s:{NAME}")
    shell(f"{data}/phone_v2 --bind data1:s:{NUMBER} --bind data2:i:2")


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

    # From the lock screen, where the call opens by itself. The allowance is what a real push brings.
    shell("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    shell(f"cmd deviceidle tempwhitelist -d 10000 {PACKAGE}")
    shell(f"am broadcast -n {PACKAGE}/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver --es number {NUMBER}")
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
    in_work_profile()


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
    end = time.monotonic() + 40
    while not re.search(r"topResumedActivity=.*ChooserActivity", shell("dumpsys activity activities")):
        if time.monotonic() > end:
            fail("Android's share window did not open")
        time.sleep(0.5)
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
    for permission in PERMISSIONS:
        shell(f"pm grant --user {user} {PACKAGE} android.permission.{permission}")
    shell(f"appops set --user {user} {PACKAGE} USE_FULL_SCREEN_INTENT allow")

    shell(f"am start --user {user} -n {PACKAGE}/codes.thisguy.apps.flarephone.ui.MainActivity")
    tap("Sign in with Google")
    tap("Recents")
    wait_for(re.escape(NUMBER_SHOWN))  # Contacts of the personal profile are not visible here.
    tap("Settings")
    wait_for("Account")
    shell("input swipe 540 1400 540 400 500")
    wait_for(r"Only possible in the personal profile\.")

    shell("input keyevent KEYCODE_SLEEP")
    time.sleep(2)
    shell(f"cmd deviceidle tempwhitelist -u {user} -d 10000 {PACKAGE}")
    shell(f"am broadcast --user {user} -n {PACKAGE}/codes.thisguy.apps.flarephone.backend.IncomingCallReceiver --es number {NUMBER}")
    tap("Answer")
    wait_for(r"00:\d\d")
    tap("Hang up")


def from_phone_app():
    """Calls dialled in the phone's own Phone app. The user must never lose one."""
    shell(f"cmd role add-role-holder android.app.role.CALL_REDIRECTION {PACKAGE}")

    def dial():
        shell("am start -a android.intent.action.CALL -d tel:2025550142")

    dial()
    tap("SIM")
    # Android asks about this call again, and now it must go through.
    end = time.monotonic() + 20
    while "mCallState=2" not in shell("dumpsys telephony.registry"):
        if time.monotonic() > end:
            fail("The call with the SIM did not start")
        time.sleep(0.5)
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
