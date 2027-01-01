"""Ganger on the test phone: every screen, and what must never be sent.

Run by `tests/app.py --agents`, with tests/ganger.py answering for the PC.
A fingerprint is enrolled on the emulator first, so the prompts are the real
ones.
"""
import json
import re
import shlex
import time

HOST = "registry.npmjs.org"


def checks(t):
    sh, tap, find, until, check, shot = t.sh, t.tap, t.find, t.until, t.check, t.shot
    MAIN = f"{t.APP}/io.wildos.link.MainActivity"

    # The PC's side

    def do(what, **more):
        got = t.run("docker", "exec", t.PC, "python3", "/a/ganger.py", "/tmp/ganger", "do", json.dumps({"do": what, **more})).stdout.decode()
        assert "done" in got, (what, got)

    mark = [0]

    def log():
        return [json.loads(x) for x in t.pc("cat /tmp/ganger/heard.log").splitlines()]

    def said(method=None):
        """What the phone asked for since this part began, or all it sent."""
        lines = log()[mark[0]:]
        return lines if method is None else [x["params"] for x in lines if x.get("method") == method]

    def cut():
        """The PC is gone without a word, as when it is switched off."""
        t.pc("pkill -9 wildos-link")

    def back():
        t.run("docker", "exec", "-d", t.PC, "bash", "-c", ". /tmp/env; exec /usr/libexec/wildos/wildos-link --type desktop >>/tmp/link.log 2>&1")
        return until(lambda: usable(), 45)

    def usable():
        told = [x["control"] for x in log() if x.get("control", {}).get("type") == "devices"]
        return bool(told) and any(d["usable"] for d in told[-1]["devices"])

    def touch():
        t.adb("emu", "finger", "touch", "1")
        time.sleep(0.4)
        t.adb("emu", "finger", "remove", "1")

    def prove(title):
        """A finger on the sensor, for as long as the prompt is up. It takes a moment to listen."""
        words(title)
        for _ in range(4):
            time.sleep(0.8)
            touch()
            time.sleep(0.6)
            if not find(title):
                return

    def notes():
        """The notifications of the agents, by title."""
        out = {}
        for part in sh("dumpsys notification --noredact").split("NotificationRecord(")[1:]:
            if f"pkg={t.APP}" not in part[:200] or " id=3 " not in part[:200]:
                continue
            title = re.search(r"android\.title=String \((.*)\)", part)
            out[title.group(1) if title else "?"] = part.split("mAdjustments")[0]
        return out

    def words(text, seconds=8):
        return until(lambda: find(text), seconds)

    def bar():
        return find("^Ganger(, .*)?$") and find("^Link$")

    def agents():
        """The list, from wherever the app was."""
        sh("cmd statusbar collapse; input keyevent WAKEUP; wm dismiss-keyguard")
        sh(f"am start -a io.wildos.link.AGENTS -n {MAIN}")
        return words("Finished jobs")

    def fresh():
        do("fill")
        agents()
        # The list keeps its place from the time before.
        for _ in range(4):
            if find("^Controls$"):
                break
            sh("input swipe 500 900 500 1700 200")

    def back_key():
        sh("input keyevent BACK")
        time.sleep(0.6)

    def lock():
        sh("svc power stayon false; input keyevent SLEEP")
        time.sleep(1.5)
        sh("input keyevent WAKEUP")
        until(lambda: "mDreamingLockscreen=true" in sh("dumpsys window | grep mDreamingLockscreen") or locked(), 5)

    def locked():
        return "deviceLocked=1" in sh("dumpsys trust | grep deviceLocked")

    def unlock():
        sh("svc power stayon true; input keyevent WAKEUP; wm dismiss-keyguard")
        if locked():
            time.sleep(1)
            sh("input text 1234; input keyevent ENTER")
        until(lambda: not locked(), 5)

    def finger():
        """A finger to prove things with."""
        sh("am start -a android.settings.FINGERPRINT_ENROLL")
        if words("PIN"):
            sh("input text 1234; input keyevent ENTER")
        for _ in range(12):
            node = until(lambda: find("(?i)^(more|i agree|agree|next|start)$|Touch the sensor|Put your finger"), 6)
            if not node or re.search("(?i)sensor|finger", node.get("text", "")):
                break
            t.press(node)
            time.sleep(1)
        for _ in range(20):
            touch()
            if find("Fingerprint added"):
                break
        check(find("Fingerprint added"), "a fingerprint is enrolled on the test phone")
        tap("(?i)^done$")
        sh("cmd uimode night yes")

    def switch():
        """The switch, and the bar it brings."""
        sh(f"am start -n {MAIN}")
        check(words("See and manage your agents"), "a PC with Ganger has a switch for it")
        check(not bar(), "and there is no bar until it is on")
        check(not [x for x in said() if "stream" in x] and not notes(), "nothing of it passes while it is off")
        shot("10-switch-off")
        tap("^Ganger$")
        check(until(bar), "turning it on brings the bar")
        check(until(lambda: find("^Ganger, 2 need you$")), "with how many need an answer")
        shot("11-switch-on")
        check(until(lambda: len(notes()) == 2), "and what is waiting arrives as notifications, reviews not among them")

    def listed():
        """The list, and answering from it."""
        sh(f"am start -n {MAIN}")
        do("fill")
        tap("^Ganger, ")
        check(words("Needs you") and words("3 working on studio-pc"), "the list shows")
        shot("12-agents")
        check(find(r"^Waiting \d+ seconds? for you$") or find("It has carried on"), "a blocked address says how long the agent waits")
        tap("^Update the tests$")
        check(until(lambda: said("job.answer") == [{"id": "node", "requestId": "q-node", "optionId": "update"}]), "an answer reaches the PC once")
        check(until(lambda: not find("^Update the tests$")), "and the card goes")
        check(until(lambda: "Move to Node 22 needs you" not in notes()), "with its notification")

        def always():
            return [x for x in said("network.answer") if x["answer"] == "always"]

        tap("^Always$")
        check(words("Always allow this address") and words(HOST), "Always asks for the fingerprint")
        shot("13-always")
        back_key()
        time.sleep(1)
        check(not said("network.answer"), "without it nothing is sent")
        check(words("^Always$"), "and the question is still there")
        tap("^Always$")
        prove("Always allow this address")
        check(until(always), "with it, it is")
        check(until(lambda: "Allow an address?" not in notes()), "and that notification goes too")
        fresh()
        tap("^Once$", scroll=1)
        check(until(lambda: said("network.answer")[-1]["answer"] == "once"), "Once needs no fingerprint")

    def chats():
        """Open chats: at work beside the jobs, idle in a list of their own."""
        fresh()
        for _ in range(4):
            if find("^Names for the shop$"):
                break
            sh("input swipe 500 1700 500 900 200")
        check(words("^Chats$"), "chats have their list")
        shot("12-chats")
        tap("^Names for the shop$", scroll=4)
        check(words("^Message$") and not find("^Changes$") and not find("^Preview$"), "a chat opens as a conversation only")
        shot("12-chat")
        tap("^More$")
        check(words("Hand to another agent") and not find("^Checkpoints$") and not find("^Stop"), "with nothing to stop while it is idle")
        back_key()
        back_key()
        tap("^Words for the new site$", scroll=4)
        tap("^More$")
        check(words("^Stop this chat$"), "one at work can be stopped")
        back_key()
        back_key()

    def job():
        """Inside a job."""
        fresh()
        tap("Reminders settings page", scroll=3)
        check(words("part 2 of 3") and words("The page is in place"), "a job opens on its chat")
        shot("14-job")
        tap("^Message$")
        sh("input text 'Make%sit%swider'")
        shot("15-writing")
        tap("^Send$")
        check(until(lambda: said("job.message") == [{"id": "rem", "text": "Make it wider"}]), "a message reaches the agent")
        check(words("Read at its next step"), "and says when it will be read")
        sh("cmd input_method hide 2>/dev/null; input keyevent 111")
        shot("16-sent")
        do("line", id="rem", text="Checking a small screen")
        check(words("Checking a small screen"), "what it is doing follows along")
        tap("^Changes$")
        check(words("reminders.tsx"), "its changes are listed")
        tap("settings-nav.tsx")
        check(words("export function basketTotal"), "and open to the lines")
        shot("17-changes")
        tap("^Preview$")
        check(until(lambda: find("^Live$"), 20), "the preview loads, with its WebSocket")
        check(words("Sent 200000"), "something large can be posted to it")
        check(words("Other ports shut"), "and it cannot reach other ports of the phone")
        shot("18-preview")
        port = re.search(r"127\.0\.0\.1\]?:(\d+)\s", sh("su 0 ss -ltnp | grep link.debug | grep -v :1716") or "")
        if check(port, "the preview's proxy listens on the phone alone"):
            before = len([x for x in said() if "stream" in x])
            for path in ("GET / HTTP/1.1\\r\\nHost: localhost\\r\\n\\r\\n", "GET / HTTP/1.1\\r\\nHost: localhost\\r\\nCookie: wildos_preview=0000\\r\\n\\r\\n"):
                got = sh(f"printf {shlex.quote(path)} | nc -w 2 127.0.0.1 {port.group(1)}")
                check("403" in got and "Reminders" not in got, "which turns away anybody without the secret")
            check(len([x for x in said() if "stream" in x]) == before, "before any stream to the PC opens")
        check(not any("wildos_preview" in x.get("page", "") for x in said()), "the dev server never sees the secret")
        tap("Second page")
        check(words("^Second$"), "links in it work")
        back_key()
        check(words("Second page") and words("^Preview$"), "and Back goes back in the page first")
        tap("^More$")
        check(words("Stop this job"), "More has the rest")
        shot("19-more")
        tap("Hand to another agent")
        words("It picks up from the work so far")
        shot("20-hand-off")
        tap("^Codex$")
        check(until(lambda: said("job.handOff") == [{"id": "rem", "agent": "codex"}]), "a job can be handed to another agent")
        time.sleep(0.5)
        shot("21-handed")
        tap("^More$")
        tap("Go back to a checkpoint")
        check(words("Before the tests ran") and words("Start of the job"), "its checkpoints are listed")
        shot("22-checkpoints")
        tap("Page added")
        check(until(lambda: said("job.restore") == [{"id": "rem", "checkpointId": "c2"}]), "and it goes back to one")
        tap("^More$")
        tap("Stop this job")
        check(until(lambda: said("job.stop") == [{"id": "rem"}]) and words("What needs doing"), "stopping a job goes back to the list")
        fresh()
        tap("^Move to Node 22$")
        check(words("Choose one, or type an answer"), "a question can be answered in the chat")
        shot("23-question")
        tap("^Message$")
        sh("input text 'Keep%sboth'")
        tap("^Send$")
        check(until(lambda: said("job.answer")[-1] == {"id": "node", "requestId": "q-node", "text": "Keep both"}), "in words of one's own")

    def review():
        """Reviewing, sending back and merging."""
        fresh()
        tap("Fix rounding in the basket total", scroll=2)
        check(words("Prices are now kept in pence") and words("118 tests passed"), "a review shows the summary and the checks")
        check(words("export function basketTotal"), "and the first file's lines")
        shot("24-review")
        tap("totalPence \\+= item.pricePence")
        words("What should change here")
        sh("input text 'Use%sa%sBigInt'")
        shot("25-comment")
        tap("^Add$", scroll=1)
        check(words(r"^Send back \(1\)$"), "a comment on a line counts")
        shot("26-commented")
        tap(r"^Send back \(1\)$")
        check(until(lambda: said("job.sendBack")), "sending back sends it")
        sent = said("job.sendBack")
        check(sent and sent[0]["comments"] == [{"path": "src/basket.ts", "line": 15, "side": "new", "quote": "    totalPence += item.pricePence * item.qty;", "text": "Use a BigInt"}],
              "with the line it is about")
        fresh()
        tap("Fix rounding in the basket total", scroll=2)
        tap("^Approve and merge$")
        check(words("Merge into main") and words("3 files in storefront, by Codex"), "merging asks for the fingerprint")
        shot("27-merge")
        back_key()
        time.sleep(1)
        check(not said("job.merge"), "and without it nothing is merged")
        do("fail", method="job.merge", code="merge_conflict")
        tap("^Approve and merge$")
        prove("Merge into main")
        check(until(lambda: len(said("job.merge")) == 1), "with it, it is sent")
        time.sleep(0.6)
        shot("28-merge-conflict")
        check(words("^Approve and merge$"), "a clash leaves the review open")
        tap("^Approve and merge$")
        prove("Merge into main")
        check(until(lambda: len(said("job.merge")) == 2) and words("What needs doing"), "a merge that works goes back to the list")
        time.sleep(0.4)
        shot("29-merged")
        check(not find("Fix rounding"), "without the job")

    def controls():
        """Controls and finished jobs."""
        fresh()
        tap("^Controls$")
        check(words("Resets in 1 h") and words("^18%$"), "the plan limits show")
        shot("30-controls")
        tap("Pause new jobs")
        check(until(lambda: said("jobs.pause") == [{"paused": True}]), "new jobs can be paused")
        tap("Stop every agent now")
        words("Stop every agent\\?")
        shot("31-stop-all")
        tap("^Stop them$")
        check(until(lambda: said("jobs.stopAll")), "every agent can be stopped")
        check(tap("Fingerprint to merge", scroll=2) and words("Turn off the fingerprint"), "turning the fingerprint off takes the fingerprint")
        shot("32-finger-off")
        back_key()
        time.sleep(0.8)
        check(tap("Fingerprint to merge") and words("Turn off the fingerprint"), "and it stays on without")
        back_key()
        tap("And when a job is ready to review")
        tap("Add Ganger to the home screen", scroll=2)
        time.sleep(2)
        shot("33-home-icon")
        added = tap("(?i)^add to home screen$", 4)
        check(added and until(lambda: "id=agents" in sh(f"dumpsys shortcut -p {t.APP}") or "agents" in sh("dumpsys shortcut")), "it gets an icon on the home screen")
        agents()
        tap("^Finished jobs$")
        check(words("Dark mode for the docs") and words("booking-app, merged"), "finished jobs are listed")
        shot("34-finished")
        tap("^Search$")
        sh("input text checkout")
        check(until(lambda: not find("Dark mode for the docs")) and words("Speed up checkout"), "and can be searched")
        tap("^Back$")

    def new():
        """A new job."""
        fresh()
        tap("What needs doing")
        check(words("^New job$") and words("Split it into jobs"), "a new job has its sheet")
        shot("35-new-job")
        tap(r"^What needs doing\?$")
        sh("input text 'Tidy%sthe%sfooter'")
        time.sleep(0.5)
        shot("36-new-job-typed")
        tap("^Start$")
        check(until(lambda: said("jobs.new") == [{"text": "Tidy the footer", "project": "booking-app", "agent": "claude", "split": False}]), "it starts")
        check(until(lambda: find("Tidy the footer") or tap("Tidy the footer", scroll=2)), "and is in the list")
        fresh()
        tap("What needs doing")
        words("^New job$")
        tap(r"^What needs doing\?$")
        sh("input text 'Remind%speople'")
        tap("Split it into jobs")
        tap("^Plan it$")
        check(words("Planning the jobs"), "split into jobs, it is planned first")
        do("plan")
        check(words("The plan is ready"), "the plan arrives")
        tap("The plan is ready")
        check(words("1. Store the times") and words("Waits for part 1"), "and shows what would start")
        shot("37-plan")
        tap("^Start them$")
        check(until(lambda: said("plan.start") == [{"planId": "p1"}]), "nothing starts before that")

    def away():
        """Out of reach, and answers that are on their way when it happens."""
        fresh()
        do("hold", method="job.answer")
        before = len(said("job.answer"))
        tap("^Update the tests$")
        until(lambda: len(said("job.answer")) == before + 1)
        cut()
        time.sleep(0.8)
        shot("40-lost-answer")
        check(words("Can.t reach studio-pc", 15), "a PC that is gone is out of reach")
        check(find(r"^As of \d") and find("Move to Node 22") and not find("What needs doing"), "with the last list and no way to start a job")
        shot("41-away")
        sh(f"am force-stop {t.APP}")
        agents()
        check(words("Can.t reach studio-pc", 15) and find("Move to Node 22"), "the list is still there after a restart of the app")
        tap("^Controls$")
        words("Pause new jobs")
        shot("42-away-controls")
        tap("^Back$")
        do("release")
        do("fill")
        check(back(), "the PC is back")
        check(words("^Update the tests$", 20), "and the question can be answered again")
        check(len(said("job.answer")) == before + 1, "the answer that got lost was not sent again by itself")

        tap("Fix rounding in the basket total", scroll=2)
        words("^Approve and merge$")
        do("hold", method="job.merge")
        before = len(said("job.merge"))
        tap("^Approve and merge$")
        prove("Merge into main")
        until(lambda: len(said("job.merge")) == before + 1)
        time.sleep(0.4)
        shot("43-merging")
        cut()
        time.sleep(0.8)
        shot("44-lost-merge")
        check(words("Can.t reach studio-pc", 15) and find("Fix rounding"), "a merge cut off leaves the review open and says so")
        do("release")
        check(back(), "the PC is back again")
        time.sleep(3)
        shot("45-after-lost-merge")
        check(len(said("job.merge")) == before + 1, "the merge was not sent twice")

    def locked_up():
        """Locked, and with the app swiped away."""
        sh("settings put global heads_up_notifications_enabled 0; settings put secure lock_screen_show_notifications 1; settings put secure lock_screen_allow_private_notifications 1")
        fresh()
        def recent():
            return MAIN in sh("dumpsys activity recents | grep realActivity")

        for _ in range(3):
            sh("input keyevent HOME; input keyevent APP_SWITCH")
            time.sleep(2)
            sh("input swipe 540 1700 540 200 350")
            time.sleep(1.5)
            sh("input keyevent HOME")
            if not recent():
                break
        check(not recent(), "the app is swiped away")
        do("clear", id="node")
        check(until(lambda: "Move to Node 22 needs you" not in notes()), "answered on the PC, its notification goes")
        do("ask", id="node")
        check(until(lambda: "Move to Node 22 needs you" in notes(), 15), "a new question arrives with the app away")
        do("clear", id="guide")
        do("ask", id="guide")
        until(lambda: "Allow an address?" in notes())
        lock()
        time.sleep(1)
        shot("50-locked")
        shown = notes()
        question = shown.get("Move to Node 22 needs you", "")
        address = shown.get("Allow an address?", "")
        check(re.findall(r'\[\d\] "([^"]+)"', question) == ["Reply", "Keep it", "Update the tests"], "the lock screen has Reply and the options")
        check(re.findall(r'\[\d\] "([^"]+)"', address) == ["No", "Once"], "and for an address No and Once, never Always")

        def middle(node):
            return sum(map(int, re.findall(r",(\d+)", node.get("bounds")))) // 2

        def press_locked(title, label):
            if not find(label):
                card = find(title)
                arrows = [n for n in t.screen() if re.search("(?i)^expand$", n.get("content-desc", ""))]
                if not card or not arrows:
                    return False
                t.press(min(arrows, key=lambda n: abs(middle(n) - middle(card))))
                time.sleep(1)
                shot("51-locked-open")
            return tap(label, 4)

        before = len(said("job.answer"))
        check(press_locked("Move to Node 22 needs you", "^Update the tests$"), "the options can be pressed there")
        time.sleep(2)
        shot("52-locked-unlock")
        check(locked() and len(said("job.answer")) == before, "but nothing is sent while it is locked")
        touch()
        if not until(lambda: not locked(), 4):
            unlock()
        check(until(lambda: len(said("job.answer")) == before + 1, 15) and said("job.answer")[-1].get("optionId") == "update", "unlocking sends the answer")
        check(until(lambda: "Move to Node 22 needs you" not in notes()), "and its notification goes")

        sh("settings put secure lock_screen_allow_private_notifications 0")
        lock()
        time.sleep(1.5)
        shot("53-locked-private")
        text = " ".join(n.get("text", "") for n in t.screen())
        check(HOST not in text and "address" not in text and "Node" not in text and re.search("Wild OS Link|An agent has something", text), "with private things hidden, the lock screen names nothing")
        sh("settings put secure lock_screen_allow_private_notifications 1")
        unlock()

        # Heard again after the link was gone: not a second time
        when = re.search(r"mCreationTimeMs=(\d+)|creation=(\S+)", notes().get("Allow an address?", ""))
        sounded = sh("dumpsys notification --noredact | grep -c 'Allow an address'")
        cut()
        time.sleep(2)
        check(back(), "the PC is back once more")
        time.sleep(3)
        again = re.search(r"mCreationTimeMs=(\d+)|creation=(\S+)", notes().get("Allow an address?", ""))
        check((when and when.group(0)) == (again and again.group(0)) and sh("dumpsys notification --noredact | grep -c 'Allow an address'") == sounded, "nothing notifies twice after reconnecting")
        cut()
        time.sleep(1)
        do("clear", id="guide")
        check(back() and until(lambda: "Allow an address?" not in notes(), 15), "what was answered while it was away goes when it is back")

    def shapes():
        """Other shapes and sizes."""
        fresh()
        sh("cmd uimode night no")
        time.sleep(2)
        shot("60-light-agents")
        tap("Fix rounding in the basket total", scroll=2)
        words("118 tests passed")
        shot("61-light-review")
        agents()
        tap("^Controls$")
        words("^18%$")
        shot("62-light-controls")
        sh("cmd uimode night yes; settings put system font_scale 1.8; wm density 480")
        time.sleep(3)
        agents()
        time.sleep(1)
        shot("63-large-agents")
        tap("Fix rounding in the basket total", scroll=4)
        words("118 tests passed")
        shot("64-large-review")
        agents()
        tap("What needs doing", scroll=1)
        words("^New job$")
        shot("65-large-new-job")
        back_key()
        sh("settings put system font_scale 1.0; wm density reset; settings put global debug.force_rtl 1; setprop debug.force_rtl 1; cmd locale set-app-locales " + t.APP + " --locales ar")
        time.sleep(3)
        agents()
        time.sleep(1)
        shot("66-rtl-agents")
        tap("Reminders settings page", scroll=3)
        words("part 2 of 3")
        shot("67-rtl-job")
        sh("cmd locale set-app-locales " + t.APP + " --locales ''; setprop debug.force_rtl 0; settings put global debug.force_rtl 0")
        time.sleep(2)

    def off():
        """Off again."""
        fresh()
        sh(f"am start -n {MAIN}")
        tap("^Link$")
        words("See and manage your agents")
        tap("^Ganger$")
        check(until(lambda: not bar()), "turned off, the bar goes")
        check(until(lambda: not notes()) and until(lambda: not usable()), "with every notification, and the PC knows")
        streams = len([x for x in said() if "stream" in x])
        do("ask", id="node")
        time.sleep(3)
        check(not notes() and len([x for x in said() if "stream" in x]) == streams, "and nothing passes any more")
        check(not sh(f"run-as {t.APP} ls files | grep agents-").strip(), "nor is anything of it kept")
        t.pc("mv /tmp/ganger/server-id /tmp/ganger/gone")
        check(until(lambda: not find("See and manage your agents"), 20), "a PC without Ganger has no switch")
        t.pc("mv /tmp/ganger/gone /tmp/ganger/server-id")

    parts = [finger, switch, listed, chats, job, review, controls, new, away, locked_up, shapes, off]
    for part in parts:
        if not t.args.only or part.__name__ in t.args.only.split(","):
            mark[0] = len(log())
            part()
    crashes = sh("logcat -d -b crash")
    check(t.APP not in crashes, "nothing crashed" + ("" if t.APP not in crashes else "\n" + crashes[-2500:]))
    print(f"{len(t.failed)} failed")
    return bool(t.failed)
