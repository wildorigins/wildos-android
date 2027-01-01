"""The app against Ganger itself, run by `tests/app.py --real CHECKOUT`.

tests/agents.py tries every screen against a stand-in. This is the other half:
that the phone and Ganger mean the same by what they send.
"""
import json
import time


def checks(t):
    sh, tap, find, until, check, shot = t.sh, t.tap, t.find, t.until, t.check, t.shot

    def words(text, seconds=20):
        return until(lambda: find(text), seconds)

    def prompts():
        return [json.loads(line) for line in t.pc("cat /tmp/ganger/prompts.log").splitlines()]

    check(words("See and manage your agents"), "the PC's Ganger brings the switch")
    tap("^Ganger$")
    check(words("^Ganger, \\d+ needs? you$"), "it says how many need an answer")
    check(until(lambda: "Move to Node 22" in sh("dumpsys notification --noredact"), 20), "and the question arrives as a notification")
    tap("^Ganger, ")
    check(words("Needs you") and words("Which version"), "the question is in the list")
    shot("50-real-list")
    tap("^Node 22$")
    check(until(lambda: not find("^Node 22$"), 20), "answering it takes the card away")
    check(tap("^Move to Node 22$", scroll=3) and words("Going with twenty two"), "and the agent got that answer")
    shot("51-real-review")
    tap("^Chat$")  # a job that is done opens on its review
    words("^Message$")
    tap("^Message$")
    sh("input text 'And%sthe%sdocs'")
    tap("^Send$")
    check(until(lambda: any("And the docs" in p for p in prompts()), 20), "a message reaches the agent")
    sh("am start -a io.wildos.link.AGENTS -n " + f"{t.APP}/io.wildos.link.MainActivity")
    words("Finished jobs")
    check(tap("^Long job$", scroll=3) and words("Working on it"), "a working job opens")
    tap("^More$")
    tap("Stop this job")
    check(words("What needs doing"), "and can be stopped")
    check(tap("Fix rounding in the basket", scroll=3) and words("basket.js"), "a review shows its file")
    check(words("pence"), "and the lines")
    shot("52-real-review")
    sh("am start -a io.wildos.link.AGENTS -n " + f"{t.APP}/io.wildos.link.MainActivity")
    tap("What needs doing")
    words("^New job$")
    tap(r"^What needs doing\?$")
    sh("input text 'Tidy%sthe%sfooter'")
    time.sleep(0.5)
    tap("^Start$")
    check(until(lambda: any("Tidy the footer" in p for p in prompts()), 30), "a new job starts an agent on the PC")
    shot("53-real-new")
    tap("Fix rounding in the basket", scroll=3)
    words("basket.js")
    tap("^Approve and merge$", scroll=2)
    check(words("Merge into main"), "merging asks for proof")
    sh("input text 1234; input keyevent ENTER")
    check(until(lambda: "pence" in t.pc("python3 -c \"import urllib.request;print(urllib.request.urlopen('http://127.0.0.1:6900').read().decode())\""), 30), "with it, the work is on main")
    shot("54-real-merged")
    print(f"{len(t.failed)} failed")
    return bool(t.failed)
