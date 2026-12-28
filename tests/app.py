#!/usr/bin/env python3
"""The app itself, on the test phone, against the real wildos-link daemon.

    tools/emulator.sh start; tools/emulator.sh ready
    tests/app.py [--apk APK] [--shots DIR] [--keep]

Pairs through the app's own screens, then checks each integration with the
app out of sight. --keep leaves the PC and the pairing up afterwards.
"""
import argparse
import concurrent.futures
import json
import os
import re
import shlex
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

HERE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ap = argparse.ArgumentParser()
ap.add_argument("--apk", default=f"{HERE}/app/build/outputs/apk/release/app-release.apk")
ap.add_argument("--package", default="io.wildos.link")
ap.add_argument("--image", default="wildos-upgrade:current")
ap.add_argument("--link-tests", default=os.path.expanduser("~/src/wildos-dev/packages/wildos-link/tests"))
ap.add_argument("--daemon", help="a wildos-link build folder, for trying a changed daemon")
ap.add_argument("--shots")
ap.add_argument("--keep", action="store_true")
args = ap.parse_args()

PHONE, PC, NET, APP = "wildos-android-phone", "wla-app-pc", "wla-app-net", args.package
failed = []
# In every name and message, so nothing an earlier run left counts for this one.
RUN = time.strftime("%H%M%S")


def run(*cmd, data=None):
    return subprocess.run(cmd, capture_output=True, input=data, timeout=60)


def adb(*cmd):
    return run("docker", "exec", PHONE, "adb", *cmd).stdout.decode(errors="replace")


def sh(cmd):
    return adb("shell", cmd)


def pc(cmd):
    return run("docker", "exec", PC, "bash", "-c", ". /tmp/env; " + cmd).stdout.decode(errors="replace")


def link(method, *a):
    return pc("gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link --method org.wildos.Link."
              + method + " " + " ".join(shlex.quote(str(x)) for x in a))


def until(what, seconds=8):
    end = time.time() + seconds
    while True:
        got = what()
        if got or time.time() > end:
            return got
        time.sleep(0.25)


def check(ok, what):
    print(("ok   " if ok else "FAIL ") + what, flush=True)
    if not ok:
        failed.append(what)
        shot("failed-%d" % len(failed))
    return ok


def screen():
    text = adb("exec-out", "uiautomator dump /dev/tty")
    at = text.find("<?xml")
    try:
        return [n.attrib for n in ET.fromstring(text[at:text.rindex(">") + 1]).iter("node")] if at >= 0 else []
    except ET.ParseError:
        return []


def find(text):
    pattern = re.compile(text)
    return next((n for n in screen() if pattern.search(n.get("text", "") or n.get("content-desc", ""))), None)


def press(node):
    x1, y1, x2, y2 = map(int, re.findall(r"\d+", node.get("bounds")))
    sh(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")


def tap(text, seconds=8, scroll=0):
    node = until(lambda: find(text), seconds if not scroll else 1)
    while not node and scroll > 0:
        sh("input swipe 500 1700 500 900 200")
        scroll -= 1
        node = find(text)
    if node:
        press(node)
    return node is not None


def shot(name):
    if args.shots:
        os.makedirs(args.shots, exist_ok=True)
        with open(f"{args.shots}/{name}.png", "wb") as f:
            f.write(run("docker", "exec", PHONE, "adb", "exec-out", "screencap -p").stdout)


def heard(pattern):
    return re.search(pattern, pc("cat /tmp/mon.log"))


def noticed(text):
    return text in pc("cat /tmp/fakes.log").encode().decode("unicode_escape", errors="replace") or text in pc("cat /tmp/fakes.log")


def notice(title, action):
    """The latest notification on the PC with this title and button."""
    found = None
    for line in pc("cat /tmp/fakes.log").splitlines():
        try:
            entry = json.loads(line)
        except ValueError:
            continue
        if isinstance(entry, dict) and entry.get("title") == title and action in entry.get("actions", []):
            found = entry
    return found


def notified_closed(entry):
    return entry and json.dumps({"closed": entry["id"]}) in pc("cat /tmp/fakes.log")


def push(id, key):
    pc(f"gdbus call --session --dest org.wildos.Test --object-path /org/wildos/Test --method org.wildos.Test.Press {id} {key}")


def clean():
    run("docker", "rm", "-f", PC)
    run("docker", "network", "disconnect", "-f", NET, PHONE)
    run("docker", "network", "rm", NET)


clean()
run("docker", "network", "create", "--internal", NET)
run("docker", "run", "-d", "--name", PC, "--hostname", "studio-pc", "--network", NET, "-v", f"{args.link_tests}:/t:ro",
    *(["-v", f"{args.daemon}/wildos-link:/usr/libexec/wildos/wildos-link:ro"] if args.daemon else []),
    "--entrypoint", "sleep", args.image, "infinity")
run("docker", "network", "connect", NET, PHONE)
pc_setup = r"""
mkdir -p /tmp/h/Downloads /tmp/h/Pictures /tmp/r; chmod 700 /tmp/r
echo "export HOME=/tmp/h XDG_RUNTIME_DIR=/tmp/r LC_ALL=C.UTF-8 QT_FORCE_STDERR_LOGGING=1" > /tmp/env; . /tmp/env
echo "export DBUS_SESSION_BUS_ADDRESS=$(dbus-daemon --session --fork --print-address)" >> /tmp/env; . /tmp/env
mv /usr/share/dbus-1/services/org.wildos.Link.service /tmp/
nohup python3 /t/fakes.py >/tmp/fakes.err 2>&1 &
nohup gdbus monitor --session --dest org.wildos.Link >/tmp/mon.log 2>&1 &
nohup /usr/libexec/wildos/wildos-link --type desktop >/tmp/link.log 2>&1 &"""
run("docker", "exec", PC, "bash", "-c", pc_setup)


def ip(name):
    out = run("docker", "inspect", "-f", '{{(index .NetworkSettings.Networks "%s").IPAddress}}' % NET, name).stdout
    return out.decode().strip()


PC_IP = ip(PC)
# The emulator hides its phone behind the container's address, so what the PC
# dials there is handed on, and what the phone then dials back at the gateway
# is handed to the PC. Broadcasts do not cross it: the app is given the PC's
# address, and tests/daemon.sh covers finding it.
adb("emu", "redir", "add", "tcp:11716:1716")
run("docker", "exec", PHONE, "pkill", "socat")
run("docker", "exec", "-d", PHONE, "socat", f"TCP-LISTEN:1716,bind={ip(PHONE)},fork,reuseaddr", "TCP:127.0.0.1:11716")
run("docker", "exec", "-d", PHONE, "socat", "TCP-LISTEN:1716,bind=127.0.0.1,fork,reuseaddr", f"TCP:{PC_IP}:1716")

run("docker", "cp", args.apk, f"{PHONE}:/tmp/app.apk")
adb("uninstall", APP)
check("Success" in adb("install", "-g", "/tmp/app.apk"), "the app installs")
sh("locksettings clear --old 1234; locksettings set-pin 1234; svc power stayon true; input keyevent WAKEUP; wm dismiss-keyguard")
if find("PIN"):
    sh("input text 1234; input keyevent ENTER")
# A banner would sit on top of the app and take the taps meant for it.
sh("settings put global heads_up_notifications_enabled 0; cmd statusbar collapse; input keyevent HOME; logcat -c; logcat -b crash -c")
sh(f"cmd notification allow_listener {APP}/io.wildos.link.PhoneNotifications")
sh(f"am start -W -n {APP}/io.wildos.link.MainActivity")
if not check(until(lambda: find("Link your PC")), "it opens on Link your PC"):
    print(sh("logcat -d -b crash")[-2500:])
    sys.exit(1)
shot("1-start")

link("Pair", "network")
tap("^Link a PC$")
until(lambda: find("Looking on this network"))
shot("2-looking")
check(until(lambda: find("Address, such as"), 20), "it says what to check when nothing is found")
tap("Address, such as")
sh(f"input text {PC_IP}")
sh("input keyevent ENTER")
code = until(lambda: find(r"^\d{3} \d{3}$"))
shot("3-code")
told = until(lambda: heard(r"PairingCode \('([^']+)', '([\d ]+)', '([^']*)', 'phone'"))
check(code is not None and told and told.group(2) == code.get("text"), "both screens show the same code")
if not told:
    print(sh("logcat -d -t 60 | grep -iE 'AndroidRuntime|WildLink|link:'")[-3000:])
    sys.exit(1)
tap("^Link$")
link("ConfirmPairing", told.group(1), "true")
check(until(lambda: find("^Connected"), 15), "it links and connects")
shot("4-home")
device = re.search(r"'id': <'([0-9a-f]{32})'>", link("Devices")).group(1)
name = told.group(3)


def described():
    return link("Device", device)


def features():
    return re.search(r"'features': <(.*?)>", described()).group(1)


def tell(kind, **body):
    link("Send", device, kind, json.dumps(body))


check(all(f"'{f}'" in features() for f in "notifications sms telephony clipboard share findmyphone mpris battery approve".split()),
      "the PC can use every feature the phone offers")
check(until(lambda: re.search(r"'battery': <\d+>", described())), "the PC knows the battery")

# Everything from here with the app out of sight.
sh("input keyevent HOME")


def notifications():
    sh(f"cmd notification post -S messaging --conversation Ana --message 'Ana:Dinner at eight {RUN}?' chat1 hello")
    check(until(lambda: noticed(f"Dinner at eight {RUN}?")), "a notification shows on the PC")
    key = until(lambda: heard(r"kdeconnect.notification'.*?\"id\":\"([^\"]*chat1[^\"]*)\""))
    if key:
        tell("kdeconnect.notification.request", cancel=key.group(1))
        check(until(lambda: "chat1" not in sh("cmd notification list")), "dismissing it on the PC clears it on the phone")


def texts():
    adb("emu", "sms", "send", "447700900123", f"On my way {RUN}")
    check(until(lambda: noticed(f"On my way {RUN}")), "a text shows on the PC")
    adb("emu", "sms", "send", "447700900124", "Your login code is 482913")
    check(until(lambda: heard(r'482913.*"sensitive":true')), "a one-time code is marked, so the PC hides it")
    if args.daemon:
        code = until(lambda: notice("Verification code", "copy"))
        if check(code, "the PC offers Copy code"):
            push(code["id"], "copy")
            check(until(lambda: '{"clipboard": "482913"}' in pc("cat /tmp/fakes.log")), "and it copies the code alone")
    sh(f"cmd notification post -S bigtext -t 'Bank {RUN}' code1 'Your security code is 771204'")
    if args.daemon:
        code = until(lambda: notice("Verification code", "wildos:copy"))
        if check(code, "a code in another app's notification has Copy code too"):
            push(code["id"], "wildos:copy")
            check(until(lambda: '{"clipboard": "771204"}' in pc("cat /tmp/fakes.log")), "and it copies that code")
    tell("kdeconnect.sms.request", sendSms=True, addresses=[{"address": "447700900123"}], messageBody=f"See you soon {RUN}")
    check(until(lambda: f"See you soon {RUN}" in sh("content query --uri content://sms/sent --projection body")), "a reply from the PC is sent as a text")


def calls():
    adb("emu", "gsm", "call", "447700900555")
    call = until(lambda: heard(r'"callId":"(\d+)"[^\n]*"event":"ringing"[^\n]*447700900555'))
    if check(call, "a call rings on the PC with its number"):
        tell("wildos.call.control", callId=call.group(1), action="decline", audio="desktop")
        check(until(lambda: "mCallState=0" in sh("dumpsys telephony.registry")), "declining on the PC ends it")
    adb("emu", "gsm", "cancel", "447700900555")
    until(lambda: noticed('"title": "447700900555"') and "mCallState=0" in sh("dumpsys telephony.registry"))

    # And one answered with the notification's own button.
    adb("emu", "gsm", "call", "447700900556")
    shown = until(lambda: notice("447700900556", "answer"))
    if check(shown, "the PC's notification for a call has Answer"):
        push(shown["id"], "answer")
        check(until(lambda: "mCallState=2" in sh("dumpsys telephony.registry")), "Answer on the PC answers it on the phone")
        on = until(lambda: notice("447700900556", "hangup"))
        if on and "On the call, on " in on["body"]:
            push(on["id"], "hangup")
            check(until(lambda: "mCallState=0" in sh("dumpsys telephony.registry")), "Hang up on the PC ends it")
        else:
            # Before wildos-link 0.1.9 the PC goes looking for the call's sound,
            # finds none, and takes its notification away with Hang up on it.
            check(not args.daemon, "the PC says the call is on the phone")
            sh("input keyevent ENDCALL")
            check(until(lambda: notified_closed(on)), "a PC that expects call audio drops its notification")


def files():
    pc(f"head -c 5000000 /dev/urandom > /tmp/h/Plan-{RUN}.pdf")
    run("docker", "cp", f"{HERE}/tests/sendfile.py", f"{PC}:/tmp/sendfile.py")
    pc(f"python3 /tmp/sendfile.py {device} /tmp/h/Plan-{RUN}.pdf")
    want = pc(f"sha256sum /tmp/h/Plan-{RUN}.pdf").split()[0]
    check(until(lambda: want in sh(f"sha256sum /sdcard/Download/Plan-{RUN}.pdf 2>/dev/null"), 15), "a file from the PC is in Downloads, whole")
    row = re.search(r"_id=(\d+)", sh(f"content query --uri content://media/external/downloads --projection _id --where \"_display_name='Plan-{RUN}.pdf'\""))
    if row:
        sh(f"am start -a android.intent.action.SEND -t application/pdf --eu android.intent.extra.STREAM content://media/external/downloads/{row.group(1)}"
           f" --grant-read-uri-permission -n {APP}/io.wildos.link.ShareActivity")
        check(until(lambda: want in pc(f"sha256sum /tmp/h/Downloads/Plan-{RUN}.pdf 2>/dev/null"), 15), "a file shared to the PC arrives whole")


# None of these touch the screen or each other.
with concurrent.futures.ThreadPoolExecutor() as pool:
    for done in [pool.submit(f) for f in (notifications, texts, calls, files)]:
        done.result()

tell("wildos.files.browse", path="/")
check(until(lambda: heard(r'wildos.files.listing.*"error":"denied"')), "the PC cannot look through the phone until it is allowed")

tell("kdeconnect.clipboard", content=f"copied on the PC {RUN}")
time.sleep(1)
sh(f"am start -n {APP}/io.wildos.link.MainActivity")
tap("^Send clipboard$")
check(until(lambda: heard(rf"kdeconnect.clipboard'.*copied on the PC {RUN}")), "text copied on the PC is on the phone, and can be sent back")

sh(f"appops set --uid {APP} MANAGE_EXTERNAL_STORAGE allow")
sh(f"am start -n {APP}/io.wildos.link.MainActivity")
check(tap("^Browse this phone$", scroll=4), "the switch for Files is there")
tap("^New photos$", scroll=2)
shot("5-switches")
sh("mkdir -p /sdcard/.secret /sdcard/Documents; echo hello > /sdcard/Documents/note.txt")
tell("wildos.files.browse", path="/")
listing = until(lambda: heard(r'wildos.files.listing\', [^\n]*"entries":(\[[^\n]*\])'))
check(listing and "Documents" in listing.group(1) and ".secret" not in listing.group(1) and '"Android"' not in listing.group(1),
      "allowed, it lists the storage without hidden folders or app data")
for path in ("/../../data", "/.secret", "/Android/data"):
    tell("wildos.files.browse", path=path)
check(until(lambda: len(re.findall(r'"error":"denied"', pc("cat /tmp/mon.log"))) >= 4), "and nothing outside it")

sh(f"screencap -p /sdcard/DCIM/IMG_{RUN}.png; content call --uri content://media --method scan_file --arg /sdcard/DCIM/IMG_{RUN}.png")
check(until(lambda: f"IMG_{RUN}.png" in pc("ls /tmp/h/Pictures/*"), 15), "a new photo is copied to the PC's Pictures")

sh("input keyevent HOME")
link("RequestApproval", "admin", "Add a printer", "Changes the printers on this PC", "Settings", 40)
sh("cmd statusbar expand-notifications")
asked = tap("studio-pc is asking")
check(until(lambda: find("Approve on studio-pc")), "opening a request brings up Android's own prompt")
shot("6-prompt")
sh("input keyevent BACK")
until(lambda: find("^Approve$"))
shot("7-approve")
tap("^Approve$")
check(until(lambda: find("Approve on studio-pc")), "and Approve brings it back")
check(not heard("ApprovalFinished"), "none of that is enough by itself")
sh("input text 1234; input keyevent ENTER")
check(asked and until(lambda: heard(r"ApprovalFinished \('[^']+', 'approve'\)")), "with the PIN, the PC accepts the approval")

tell("kdeconnect.findmyphone.request")
check(until(lambda: "is ringing this phone" in sh("dumpsys notification --noredact")), "Ring phone rings it")
sh("cmd statusbar expand-notifications")
tap("is ringing this phone")
check(until(lambda: "is ringing this phone" not in sh("dumpsys notification --noredact | sed '/Archive/,$d'")), "and a tap on that stops it")
sh("cmd statusbar collapse")

sh("input keyevent WAKEUP; wm dismiss-keyguard; am start -a android.settings.SETTINGS")
time.sleep(1)
sh(f"settings put secure enabled_accessibility_services {APP}/io.wildos.link.HomePicture; settings put secure accessibility_enabled 1")
PICTURE = r"'wildos.screen', [^\n]*\"width\":270"
time.sleep(2.5)
sh("input keyevent HOME; cmd statusbar expand-notifications")
time.sleep(2.5)
sh("am start -a android.settings.SETTINGS; cmd statusbar collapse")
time.sleep(2)
sh("input keyevent APP_SWITCH")
time.sleep(2.5)
early = heard(PICTURE)
sh("input keyevent HOME")
picture = until(lambda: heard(PICTURE))
check(picture, "the home screen's picture goes to the PC")
check(not early, "and none of the notifications, an app or the recent apps")
crashes = sh(f"logcat -d -b crash")
check(APP not in crashes, "nothing crashed" + ("" if APP not in crashes else "\n" + crashes[-1500:]))
if not args.keep:
    sh(f"am start -n {APP}/io.wildos.link.MainActivity")
    tap("^Unlink studio-pc$", scroll=6)
    tap("^Unlink$")
    check(until(lambda: "[]" in link("Devices")), "unlinking on the phone unlinks the PC")
    clean()
print(f"{len(failed)} failed")
sys.exit(bool(failed))
