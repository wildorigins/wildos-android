"""tests/app.py --live: the phone's screen on the PC, with tests/live_pc.py as the drawer."""
import json
import re
import subprocess
import time


def checks(app):
    until, check, sh, pc, find, tap = app.until, app.check, app.sh, app.pc, app.find, app.tap
    # One an earlier run left would take the stream.
    pc("pkill -f '[l]ive_pc.py'")
    viewer = subprocess.Popen(
        ["docker", "exec", "-i", app.PC, "bash", "-c", f". /tmp/env; exec python3 /a/live_pc.py {app.device} /tmp/live.h264 2>&1"],
        stdin=subprocess.PIPE, stdout=open("/dev/shm/phonescreen-live.log", "w"), stderr=subprocess.DEVNULL, text=True)

    def log():
        found = []
        for line in open("/dev/shm/phonescreen-live.log"):
            try:
                found.append(json.loads(line))
            except ValueError:
                print("     " + line.rstrip())
        return found

    def tell(what):
        viewer.stdin.write((what if isinstance(what, str) else json.dumps({"id": 1, "type": what[0], "body": what[1]})) + "\n")
        viewer.stdin.flush()

    def last(key, after=0):
        return next((e for e in reversed(log()[after:]) if key in e), None)

    def state(name, after, seconds=10):
        return until(lambda: any(e.get("state") == name for e in log()[after:]), seconds)

    def unfold():
        """Opens the question's buttons, which Android folds away under other notifications."""
        sh("cmd statusbar expand-notifications")
        asked = until(lambda: find(r"^Show this screen on studio-pc\?$"))
        if asked and not find("^Not now$"):
            middle = lambda node: sum(map(int, re.findall(r"\d+", node["bounds"])[1::2])) / 2
            arrow = min((n for n in app.screen() if n.get("content-desc") == "Expand"), key=lambda n: abs(middle(n) - middle(asked)), default=None)
            if arrow:
                app.press(arrow)
        return asked

    def say_yes():
        check(unfold(), "the phone asks, by the PC's name")
        app.shot("live-1-ask")
        tap("^Show$")
        check(until(lambda: find("^(Start|Share screen|Start now|Next)$")), "and Android asks for itself")
        app.shot("live-2-android")
        check(not find("single app|Share one app"), "only the whole screen is on offer")
        tap("^(Start|Share screen|Start now|Next)$")

    sh("input keyevent HOME")
    time.sleep(1)
    app.link("Send", app.device, "wildos.live.pair", '{"on": true}')
    sh("cmd statusbar expand-notifications")
    check(until(lambda: find("^Pair with studio-pc to use this phone from it$")), "the phone says it is to be paired")
    app.shot("live-0-pair")
    tap("^Pair with studio-pc to use this phone from it$")
    check(until(lambda: "com.android.settings" in sh("dumpsys activity activities | grep -m1 ResumedActivity")), "and opens Android's pairing list")
    time.sleep(1)
    app.shot("live-0-list")
    app.link("Send", app.device, "wildos.live.pair", '{"on": true}')
    until(lambda: "to use this phone from it" in sh("dumpsys notification --noredact"))
    app.link("Send", app.device, "wildos.live.pair", '{"on": false}')
    check(until(lambda: "to use this phone from it" not in sh("dumpsys notification --noredact | sed '/Archive/,$d'")), "which goes when the PC stops waiting")
    sh("input keyevent HOME")
    time.sleep(1)
    at = len(log())
    tell("ask")
    check(state("asking", at), "the PC hears that the phone is asking")
    unfold()
    tap("^Not now$")
    check(state("declined", at), "Not now reaches the PC")

    at = len(log())
    tell("ask")
    state("asking", at)
    say_yes()
    check(state("ready", at, 15), "the stream opens")
    shape = until(lambda: last("shape", at))
    first = until(lambda: last("frame", at))
    if not check(shape and first, "the shape and the first picture arrive"):
        print(sh("logcat -d -t 200 | grep -iE 'WildLink|AndroidRuntime|projection'")[-3000:])
        return 1
    check(next(e for e in log()[at:] if "frame" in e)["key"] == 1, "the first picture is whole by itself")
    portrait = shape["shape"]
    check(portrait["height"] > portrait["width"] and portrait["rotation"] == 0, f"upright: {portrait}")

    sh("cmd statusbar collapse")
    mark = len(log())
    began = time.time()
    while time.time() - began < 4:
        sh("input swipe 500 1800 500 600 150; input swipe 500 600 500 1800 150")
    moved = [e for e in log()[mark:] if "frame" in e]
    check(len(moved) > 20, f"moving pictures: {len(moved) / (time.time() - began):.0f} a second on the emulator's software encoder")

    sh("am start -a android.settings.SETTINGS; cmd window user-rotation lock 1")
    turned = until(lambda: (last("shape", mark) or {}).get("shape", {}).get("rotation") == 1)
    check(turned and last("shape", mark)["shape"]["width"] == portrait["height"], "turning sideways tells the PC the new shape")
    at_turn = max(i for i, e in enumerate(log()) if "shape" in e)
    check(until(lambda: any(e.get("key") for e in log()[at_turn:])), "and starts again with a whole picture")
    sh("cmd window user-rotation lock 0")
    until(lambda: last("shape", at_turn + 1))

    tell(("watch", {"on": False}))
    time.sleep(1.5)
    quiet = len(log())
    for _ in range(3):
        sh("input swipe 500 1800 500 600 150")
    check(not any("frame" in e for e in log()[quiet:]), "nothing is sent while nobody is looking")
    tell(("watch", {"on": True}))
    check(until(lambda: any(e.get("key") for e in log()[quiet:])), "looking again brings a whole picture with no new question")

    held = sh("dumpsys power | grep -i 'wildos-link:live'")
    check("SCREEN_BRIGHT" in held, "the phone's screen is kept on meanwhile")
    at = len(log())
    sh("input keyevent SLEEP")
    check(state("locked", at), "locking the phone ends it, and the PC hears why")
    check(until(lambda: last("over", at)), "and the stream closes")
    check(next(e["state"] for e in log()[at:] if "state" in e) == "locked", "the reason comes before the close")
    check(until(lambda: "wildos-link:live" not in sh("dumpsys power | grep -A30 'Wake Locks'")), "the screen is let go")
    awake = lambda: "mWakefulness=Awake" in sh("dumpsys power | grep mWakefulness=")
    until(lambda: not awake())
    until(lambda: sh("input keyevent WAKEUP") or awake())
    sh("wm dismiss-keyguard")
    if until(lambda: find("PIN"), 5):
        sh("input text 1234; input keyevent ENTER")
    sh("input keyevent HOME")

    at = len(log())
    tell("ask")
    state("asking", at)
    say_yes()
    check(state("ready", at, 15), "it can be shown again")
    until(lambda: last("frame", at))
    tell("stop")
    check(until(lambda: last("over", at)), "Stop on the PC ends it")
    check(until(lambda: "LiveService" not in sh("dumpsys activity services io.wildos.link | grep ServiceRecord")), "and the phone's service goes")
    decoded = pc("ffprobe -v error -count_frames -select_streams v -show_entries stream=nb_read_frames,width,height -of csv=p=0 /tmp/live.h264 2>&1 | tail -3")
    print("     decoded: " + decoded.strip())
    crash = sh("logcat -d -b crash")
    check("io.wildos.link" not in crash, "nothing crashed")
    viewer.kill()
    pc("pkill -f '[l]ive_pc.py'")
    print(f"{len(app.failed)} failed" if app.failed else "All passed")
    return 1 if app.failed else 0
