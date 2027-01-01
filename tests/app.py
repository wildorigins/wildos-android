#!/usr/bin/env python3
"""The app itself, on the test phone, against the real wildos-link daemon.

    tools/emulator.sh start; tools/emulator.sh ready
    tests/app.py [--apk APK] [--shots DIR] [--keep] [--agents] [--real CHECKOUT]

Pairs through the app's own screens, then checks each integration with the
app out of sight. --keep leaves the PC and the pairing up afterwards.
"""
import argparse
import ast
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
ap.add_argument("--agents", action="store_true", help="only Ganger, played by tests/ganger.py")
ap.add_argument("--real", metavar="CHECKOUT", help="only Ganger, the real one from this built checkout; the image needs git, and NODE its bin folder")
ap.add_argument("--only", help="with --agents, some parts of it: finger,switch,listed")
ap.add_argument("--live", action="store_true", help="only the phone's screen on the PC")
args = ap.parse_args()

# PHONE and NAME let a second run go on beside another.
PHONE, APP = os.environ.get("PHONE", "wildos-android-phone"), args.package
PC, NET = (f"{os.environ.get('NAME', 'wla-app')}-{x}" for x in ("pc", "net"))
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
MEMORY = "3g" if args.real else "1g"
REAL = []
if args.real:
    NODE = os.environ["NODE"]
    REAL = [x for place in (os.path.abspath(args.real), os.path.dirname(NODE)) for x in ("-v", f"{place}:{place}:ro")]
run("docker", "run", "-d", "--memory", MEMORY, "--memory-swap", MEMORY, "--oom-score-adj", "1000", "--name", PC, *REAL, "--hostname", "studio-pc", "--network", NET, "-v", f"{args.link_tests}:/t:ro", "-v", f"{HERE}/tests:/a:ro",
    *(["-v", f"{args.daemon}/wildos-link:/usr/libexec/wildos/wildos-link:ro"] if args.daemon else []),
    "--entrypoint", "sleep", args.image, "infinity")
run("docker", "network", "connect", NET, PHONE)
pc_setup = r"""
mkdir -p /tmp/h/Downloads /tmp/h/Pictures /tmp/r /tmp/ganger; chmod 700 /tmp/r /tmp/ganger
echo "export HOME=/tmp/h WILDOS_GANGER_HOME=/tmp/ganger XDG_RUNTIME_DIR=/tmp/r LC_ALL=C.UTF-8 QT_FORCE_STDERR_LOGGING=1" > /tmp/env; . /tmp/env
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

# Already on the phone before there is a PC: a text, and a picture message as Android keeps one.
adb("emu", "sms", "send", "447700900130", f"From before {RUN}")
adb("root")
adb("wait-for-device")
sh("cmd phone cc set-value -p enabledMMS true")
until(lambda: f"From before {RUN}" in sh("content query --uri content://sms/inbox --projection body"))
found = re.search(r"thread_id=(\d+)", sh(f"content query --uri content://sms/inbox --projection thread_id --where \"body='From before {RUN}'\""))
THREAD = found.group(1) if found else "1"


def picture_message(words, date, read):
    made = sh(f"content insert --uri content://mms --bind thread_id:i:{THREAD} --bind date:l:{date} --bind msg_box:i:1 --bind m_type:i:132 --bind read:i:{read}"
              f" --bind ct_t:s:application/vnd.wap.multipart.related --bind tr_id:s:{words.replace(' ', '')}; content query --uri content://mms --projection _id --sort '_id DESC'")
    id = re.search(r"_id=(\d+)", made).group(1)
    sh(f"content insert --uri content://mms/{id}/addr --bind address:s:+447700900130 --bind type:i:137 --bind charset:i:106;"
       f"content insert --uri content://mms/{id}/part --bind ct:s:text/plain --bind chset:i:106 --bind seq:i:0 --bind text:s:'{words}';"
       f"content insert --uri content://mms/{id}/part --bind ct:s:image/png --bind name:s:view.png --bind seq:i:1")
    part = re.search(r"_id=(\d+)", sh(f"content query --uri content://mms/part --projection _id --where \"mid={id} AND ct='image/png'\"")).group(1)
    sh(f"screencap -p /data/local/tmp/view.png; content write --uri content://mms/part/{part} < /data/local/tmp/view.png")
    return id


picture_message(f"An old picture {RUN}", int(time.time()) - 60, 1)

if args.agents:
    # The PC says it has Ganger from the start; the last checks take it away.
    run("docker", "exec", "-d", PC, "python3", "/a/ganger.py", "/tmp/ganger")
if args.real:
    checkout = os.path.abspath(args.real)
    run("docker", "exec", "-d", "-w", checkout, PC, "bash", "-c", f". /tmp/env; export PATH={NODE}:$PATH; exec npx tsx /a/real-ganger.mts {checkout} /tmp/ganger >/tmp/ganger.log 2>&1")
    if not check(until(lambda: "READY" in pc("cat /tmp/ganger.log"), 60), "Ganger starts on the PC"):
        print(pc("tail -30 /tmp/ganger.log"))
        sys.exit(1)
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


if args.real:
    import real
    sys.exit(real.checks(sys.modules[__name__]))
if args.live:
    import live
    sys.exit(live.checks(sys.modules[__name__]))
if args.agents:
    import agents
    sys.exit(agents.checks(sys.modules[__name__]))

check(all(f"'{f}'" in features() for f in "notifications sms telephony clipboard share findmyphone mpris battery approve".split()),
      "the PC can use every feature the phone offers")
check(until(lambda: re.search(r"'battery': <\d+>", described())), "the PC knows the battery")

# Everything from here with the app out of sight.
sh("input keyevent HOME")


def notifications():
    sh(f"su 2000 cmd notification post -S messaging --conversation Ana --message 'Ana:Dinner at eight {RUN}?' chat1 hello")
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
        code = until(lambda: notice("447700900124", "copy"))
        if check(code, "the PC offers Copy code"):
            push(code["id"], "copy")
            check(until(lambda: '{"clipboard": "482913"}' in pc("cat /tmp/fakes.log")), "and it copies the code alone")
        check(not noticed("Sensitive notification content hidden"), "the phone's own messages app does not say it again")
    sh(f"su 2000 cmd notification post -S bigtext -t 'Bank {RUN}' code1 'Your security code is 771204'")
    if args.daemon:
        code = until(lambda: notice("Verification code", "wildos:copy"))
        if check(code, "a code in another app's notification has Copy code too"):
            time.sleep(1)
            push(code["id"], "wildos:copy")
            check(until(lambda: '{"clipboard": "771204"}' in pc("cat /tmp/fakes.log")), "and it copies that code")
    tell("kdeconnect.sms.request", sendSms=True, addresses=[{"address": "447700900123"}], messageBody=f"See you soon {RUN}")
    check(until(lambda: f"See you soon {RUN}" in sh("content query --uri content://sms/sent --projection body")), "a reply from the PC is sent as a text")


def messages(method, *a):
    """What Messages on the PC asks of the daemon."""
    return pc("gdbus call --session --dest org.wildos.Link --object-path /org/wildos/Link/Messages --method org.wildos.Link.Messages."
             + method + " " + " ".join(shlex.quote(str(x)) for x in a))


def told_json(method, *a):
    try:
        return json.loads(ast.literal_eval(messages(method, *a).strip())[0])
    except (ValueError, SyntaxError, IndexError):
        return []


def thread(id):
    got = told_json("Thread", id, 0, 50)
    return got.get("messages", []) if isinstance(got, dict) else got


def conversation(number):
    return next((c for c in told_json("Conversations") if [n[-10:] for n in c["numbers"]] == [number[-10:]]), None)


def history():
    old = until(lambda: conversation("447700900130"), 15)
    if not check(old, "Messages on the PC has a conversation from before they were linked"):
        return
    seen = until(lambda: [m for m in thread(old["id"]) if m["text"] == f"An old picture {RUN}"], 10)
    check([m for m in thread(old["id"]) if m["text"] == f"From before {RUN}"], "with the texts in it")
    if check(seen and seen[0]["parts"] and len(seen[0]["parts"][0]["thumbnail"]) > 500, "and a picture, with a small copy to show at once"):
        whole = messages("Attachment", old["id"], seen[0]["id"], seen[0]["parts"][0]["id"])
        check("0x89, 0x50, 0x4e, 0x47" in whole[:80] and len(whole) > 20000, "whose full size comes when it is opened")

    picture_message(f"A new picture {RUN}", int(time.time()), 0)
    check(until(lambda: noticed(f"A new picture {RUN}"), 12), "a picture message coming in shows on the PC")

    # Sent from the PC, and what became of it.
    id = ast.literal_eval(messages("StartConversation", device, "+447700900131", "").strip())[0]
    said = f"Sent once {RUN}"
    messages("Send", id, said, "[]")
    check(until(lambda: [m for m in thread(id) if m["text"] == said and m["state"] == "sent"], 15), "a text from the PC is sent, and the PC hears so")
    time.sleep(2)
    check(len([m for m in thread(id) if m["text"] == said]) == 1, "and is there once, though the phone lists it too")
    long = f"Long {RUN} " + "words and more words " * 20
    messages("Send", id, long.strip(), "[]")
    check(until(lambda: [m for m in thread(id) if m["text"] == long.strip() and m["state"] == "sent"], 15), "so is one that takes several")
    body = {"sendSms": True, "id": f"pc-twice-{RUN}", "addresses": [{"address": "447700900132"}], "messageBody": f"Asked twice {RUN}"}
    tell("kdeconnect.sms.request", **body)
    tell("kdeconnect.sms.request", **body)
    until(lambda: f"Asked twice {RUN}" in sh("content query --uri content://sms --projection body"))
    time.sleep(2)
    check(sh("content query --uri content://sms --projection body").count(f"Asked twice {RUN}") == 1, "one asked for twice goes out once")

    # There is no network behind the emulator to take a picture, but Android
    # reads what it is given to send, and keeps it. See picture_sent.
    pc("python3 -c \"import os,struct,zlib;w=h=1200;d=b''.join(b'\\0'+os.urandom(w*3) for _ in range(h));c=lambda t,b:struct.pack('>I',len(b))+t+b+struct.pack('>I',zlib.crc32(t+b));open('/tmp/h/big.png','wb').write(b'\\x89PNG\\r\\n\\x1a\\n'+c(b'IHDR',struct.pack('>IIBBBBB',w,h,8,2,0,0,0))+c(b'IDAT',zlib.compress(d))+c(b'IEND',b''))\"")
    messages("Send", id, f"Look é {RUN}", "['/tmp/h/big.png']")
    pictured.append(id)

    # Read on the phone.
    unread = conversation("447700900130")
    sh("content update --uri content://mms --bind read:i:1 --where 'read=0'; content update --uri content://sms --bind read:i:1 --where 'read=0'")
    check(unread and until(lambda: conversation("447700900130")["unread"] == 0), "read on the phone is read on the PC")


pictured = []


def picture_sent():
    # Android tries for minutes before it gives up, and only then lists it.
    id = pictured[0]
    kept = until(lambda: re.search(r"mid=(\d+)", sh(f"content query --uri content://mms/part --projection mid --where \"text LIKE 'Look%{RUN}'\"")), 280)
    if check(kept, "Android takes a picture message from the PC"):
        parts = sh(f"content query --uri content://mms/part --projection ct:text --where mid={kept.group(1)}")
        check("image/jpeg" in parts and "application/smil" in parts and f"Look é {RUN}" in parts, "and reads the words and the picture in it, made to fit")
        to = sh(f"content query --uri content://mms/{kept.group(1)}/addr --projection address:type")
        check("+447700900131" in to, "and who it is for")
    check(until(lambda: [m for m in thread(id) if m["text"] == f"Look é {RUN}" and m["state"] == "failed"], 20), "the PC hears that the network did not take it")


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
    for done in [pool.submit(f) for f in (notifications, texts, calls, files, *([history] if args.daemon else []))]:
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
if pictured:
    picture_sent()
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
