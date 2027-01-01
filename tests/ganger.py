#!/usr/bin/env python3
"""Stands in for Ganger on the PC, with a few made up jobs.

    ganger.py FOLDER              answers FOLDER/link.sock, where wildos-link looks
    ganger.py FOLDER do JSON      has the running one do something, and prints what it says

What the phone sends is kept in FOLDER/heard.log, a line of JSON each. Things
to do: {"do": "hold", "method": M} leaves the answers to M unsent until
"release"; "fail" answers M with "code"; "drop" ends every stream; "ask"
opens a question again; "clear" answers one on the PC; "line" changes what a
job is doing; "plan" sends the plan that was asked for; "empty" and "fill"
take the jobs away and bring them back.
"""
import asyncio
import base64
import hashlib
import json
import os
import re
import sys
import time

FOLDER = sys.argv[1]
NAMES = {"claude": "Claude Code", "codex": "Codex", "gemini": "Gemini CLI"}
PORT = 5173


def ago(minutes):
    return time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(time.time() - minutes * 60))


def job(id, title, project, agent, state, minutes=0, **more):
    return {"id": id, "title": title, "project": project, "agent": agent, "agentName": NAMES[agent], "state": state, "since": ago(minutes),
            "part": None, "line": None, "question": None, "network": None, "error": None, "files": None, "checks": "none", "waitsFor": [], **more}


def question():
    return {"requestId": "q-node", "text": "Two tests rely on the old date format. Update the tests, or keep the old format?", "freeText": True,
            "options": [{"id": "update", "label": "Update the tests", "primary": True}, {"id": "keep", "label": "Keep it", "primary": False}]}


def network():
    return {"requestId": "n-guide", "host": "registry.npmjs.org", "holdUntil": ago(-1)}


def sample():
    return [
        job("node", "Move to Node 22", "booking-app", "claude", "needs_you", 2, question=question()),
        job("guide", "Write the setup guide", "docs-site", "gemini", "needs_you", 1, network=network()),
        job("basket", "Fix rounding in the basket total", "storefront", "codex", "review", 20, files=3, checks="passed"),
        job("rem", "Reminders settings page", "booking-app", "claude", "working", 14, line="Running tests", part={"index": 2, "total": 3}, files=3),
        job("search", "Faster product search", "storefront", "codex", "working", 0, line="Reading files"),
        job("mail", "Send the reminder emails", "booking-app", "claude", "up_next", 0, waitsFor=[2]),
        job("icons", "Tidy up the icons", "docs-site", "gemini", "stopped", 40),
        job("site", "Words for the new site", "", "claude", "working", 3, line="Thinking", chat=True),
        job("names", "Names for the shop", "", "claude", "idle", 65, chat=True),
    ]


def user(key, text):
    return {"key": key, "kind": "user", "text": text, "at": ago(10)}


CHATS = {
    "rem": [
        user("1", "Add a settings page where a business chooses when its customers are reminded about a booking."),
        {"key": "2", "kind": "tools", "tools": [
            {"icon": "read", "text": "Read settings-nav.tsx and 3 more", "result": None, "failed": False},
            {"icon": "edit", "text": "Edited reminders.tsx", "result": "+71", "failed": False},
            {"icon": "run", "text": "npm test", "result": "1 failed", "failed": True}]},
        {"key": "3", "kind": "text", "text": "The page is in place, under **Settings**, with two choices:\n\n- 24 hours before\n- 2 hours before\n\nOne test expected the old menu. I am updating `settings-nav.test.tsx` now."},
    ],
    "node": [user("1", "Move the app to Node 22."), {"key": "2", "kind": "text", "text": "Two tests rely on the old date format. Update the tests, or keep the old format?"}],
}
FILES = {
    "rem": [("src/pages/reminders.tsx", 71, 0, "added"), ("src/components/settings-nav.tsx", 4, 1, "modified"), ("src/models/business.ts", 21, 3, "modified")],
    "basket": [("src/basket.ts", 2, 2, "modified"), ("src/basket.test.ts", 9, 0, "modified"), ("src/format-price.ts", 0, 2, "modified")],
}
DIFF = [
    ("hunk", None, None, "@@ -12,7 +12,7 @@"),
    ("context", 12, 12, "export function basketTotal(items: Item[]) {"), ("context", 13, 13, "  let totalPence = 0;"), ("context", 14, 14, "  for (const item of items) {"),
    ("del", 15, None, "    totalPence += Math.round(item.price * item.qty * 100);"), ("add", None, 15, "    totalPence += item.pricePence * item.qty;"),
    ("context", 16, 16, "  }"),
    ("del", 17, None, "  if (discount) totalPence = totalPence * (1 - discount.rate);"), ("add", None, 17, "  if (discount) totalPence = Math.round(totalPence * (1 - discount.rate));"),
    ("context", 18, 18, "  return totalPence;"),
]
PAGE = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width"><title>Reminders</title>
<style>body{font:15px sans-serif;margin:22px 18px;color:#1b1d22}h3{font-size:23px;margin:0 0 3px}p{color:#5b616d}.b{border:1px solid #dfe2e8;border-radius:10px;padding:13px;margin:12px 0}label{display:block;padding:7px 0}</style>
<h3>Reminders</h3><p>Customers get a reminder before their booking.</p>
<div class=b><b>When to send</b><label><input type=checkbox checked> 24 hours before</label><label><input type=checkbox checked> 2 hours before</label></div>
<p id=live>Not live</p><p id=sent></p><p id=bar></p><a href="/second">Second page</a><script>
const s=new WebSocket(`ws://${location.host}/hot`);s.onopen=()=>s.send('hello');s.onmessage=e=>live.textContent=e.data;
fetch('/echo',{method:'POST',body:'x'.repeat(200000)}).then(r=>r.text()).then(t=>sent.textContent='Sent '+t);
fetch('http://localhost:9/').then(()=>bar.textContent='Other ports open',()=>bar.textContent='Other ports shut')</script>"""


class Failure(Exception):
    pass


class Pc:
    def __init__(self):
        self.jobs = sample()
        self.paused = False
        self.control = None
        self.usable = set()
        self.phones = {}
        self.held = {}
        self.holding = set()
        self.failing = {}
        self.plans = 0

    def heard(self, **what):
        with open(f"{FOLDER}/heard.log", "a") as f:
            f.write(json.dumps(what) + "\n")

    def job(self, id):
        found = next((j for j in self.jobs if j["id"] == id), None)
        if not found:
            raise Failure("not_found")
        return found

    # What the phone sees

    def snapshot(self):
        def those(*states):
            return [j for j in self.jobs if j["state"] in states]
        return {"at": ago(0), "paused": self.paused, "working": len(those("working")), "needsYou": those("needs_you"), "review": those("review"),
                "active": those("working"), "upNext": those("up_next", "stopped"), "chats": those("idle"),
                "projects": [{"id": p, "name": p} for p in ("booking-app", "storefront", "docs-site")], "project": "booking-app",
                "agents": [{"id": a, "name": n} for a, n in NAMES.items()], "agent": "claude"}

    async def changed(self):
        for writer in list(self.phones):
            self.event(writer, "snapshot", self.snapshot())

    @staticmethod
    def event(writer, name, data):
        writer.write((json.dumps({"event": name, "data": data}) + "\n").encode())

    def say(self, kind, body, devices=None):
        for device in self.usable if devices is None else devices:
            self.control.write((json.dumps({"type": "packet", "device": device, "packet": {"type": f"wildos.ganger.{kind}", "body": body}}) + "\n").encode())

    @staticmethod
    def alert(j):
        q, n = j["question"], j["network"]
        body = {"job": j["id"], "title": j["title"], "project": j["project"], "agentName": j["agentName"], "options": [], "freeText": False,
                "requestId": None, "host": None, "text": "", "at": ago(0)}
        if q:
            return {**body, "id": q["requestId"], "kind": "question", "text": q["text"], "options": q["options"], "freeText": q["freeText"], "requestId": q["requestId"]}
        if n:
            return {**body, "id": n["requestId"], "kind": "network", "text": n["host"], "host": n["host"], "requestId": n["requestId"]}
        if j["state"] == "review":
            return {**body, "id": f"r-{j['id']}", "kind": "review", "text": f"{j['project']}, {j['files']} files"}
        return None

    def carry_on(self, j, said):
        alert = self.alert(j)
        if j["state"] not in ("needs_you", "review"):
            raise Failure("conflict")
        j.update(state="working", question=None, network=None, line="Running tests", since=ago(0))
        if said:
            self.said(j["id"], said)
        if alert:
            self.say("alert.clear", {"id": alert["id"]})

    def said(self, id, text):
        chat = CHATS.setdefault(id, [])
        entry = user(str(len(chat) + 1), text)
        chat.append(entry)
        for writer, open in self.phones.items():
            if open == id:
                self.event(writer, "chat", {"id": id, "reset": False, "entries": [entry]})

    async def method(self, writer, name, p):
        j = self.job(p["id"]) if "id" in p else None
        if name == "job.open":
            self.phones[writer] = p["id"]
            asyncio.get_running_loop().call_soon(self.event, writer, "chat", {"id": p["id"], "reset": True, "entries": CHATS.get(p["id"], [])})
            return {"job": j, "preview": {"port": PORT, "url": f"http://localhost:{PORT}/settings/reminders"} if p["id"] == "rem" else None, "canMessage": True}
        if name == "job.close":
            self.phones[writer] = None
        elif name == "job.message":
            self.said(p["id"], p["text"])
        elif name == "job.answer":
            q = j["question"]
            if not q or q["requestId"] != p["requestId"]:
                raise Failure("conflict")
            self.carry_on(j, p.get("text") or next(o["label"] for o in q["options"] if o["id"] == p["optionId"]))
        elif name == "network.answer":
            if not j["network"] or j["network"]["requestId"] != p["requestId"]:
                raise Failure("conflict")
            self.carry_on(j, {"deny": "No, carry on without it", "once": "Allowed once", "always": "Always allowed"}[p["answer"]])
        elif name in ("job.changes", "job.review"):
            files = [dict(zip(("path", "added", "removed", "status"), f)) for f in FILES.get(p["id"], [])]
            if name == "job.changes":
                return {"files": files, "added": sum(f["added"] for f in files), "removed": sum(f["removed"] for f in files)}
            return {"summary": "Prices are now kept in pence from start to finish, and rounding happens once, after the discount.", "files": files, "base": "main", "canMerge": True,
                    "checks": [{"label": "118 tests passed", "state": "passed", "detail": None}, {"label": "Types and lint", "state": "passed", "detail": None},
                               {"label": "Claude Code reviewed it", "state": "passed", "detail": "Looks right"}]}
        elif name == "job.diff":
            return {"lines": [dict(zip(("kind", "old", "new", "text"), d)) for d in DIFF], "truncated": False}
        elif name == "job.sendBack":
            self.carry_on(j, None)
            j["line"] = "Fixing your notes"
        elif name == "job.merge":
            self.say("alert.clear", {"id": f"r-{p['id']}"})
            self.jobs.remove(j)
            return {"base": "main"}
        elif name == "job.handOff":
            j.update(agent=p["agent"], agentName=NAMES[p["agent"]])
        elif name == "job.checkpoints":
            return {"checkpoints": [{"id": "c3", "at": ago(4), "label": "Before the tests ran", "kind": "turn"}, {"id": "c2", "at": ago(12), "label": "Page added", "kind": "turn"},
                                    {"id": "c1", "at": ago(19), "label": "", "kind": "start"}]}
        elif name == "job.stop":
            j.update(state="stopped", line=None, question=None, network=None)
        elif name == "job.remove":
            self.jobs.remove(j)
        elif name == "jobs.stopAll":
            stopped = [j for j in self.jobs if j["state"] == "working"]
            for j in stopped:
                j.update(state="stopped", line=None)
            return {"stopped": len(stopped)}
        elif name == "jobs.pause":
            self.paused = p["paused"]
        elif name == "jobs.history":
            done = [("Dark mode for the docs", "docs-site", "gemini", "merged", 90), ("Speed up checkout", "storefront", "claude", "merged_after_changes", 180),
                    ("Update dependencies", "booking-app", "codex", "merged", 1500), ("Release notes for 2.4", "storefront", "claude", "not_kept", 1700),
                    ("Fix the date picker", "booking-app", "claude", "merged", 4000)]
            return {"jobs": [{"id": f"h{i}", "title": t, "project": q, "agent": a, "outcome": o, "finishedAt": ago(m)}
                             for i, (t, q, a, o, m) in enumerate(done) if p["query"].lower() in (t + q).lower()][:p["limit"]]}
        elif name == "jobs.new":
            if p["split"]:
                self.plans += 1
                return {"planId": f"p{self.plans}"}
            self.jobs.append(job(f"new{len(self.jobs)}", p["text"][:46], p["project"], p["agent"], "up_next" if self.paused else "working"))
            return {"id": self.jobs[-1]["id"]}
        elif name == "plan.start":
            self.jobs.append(job(f"plan{len(self.jobs)}", "Store the times", "booking-app", "claude", "working", part={"index": 1, "total": 2}))
        elif name == "limits.get":
            return {"limits": [{"agent": "claude", "name": "Claude Code", "label": "", "percent": 62, "resetsAt": ago(-100.5)}, {"agent": "codex", "name": "Codex", "label": "", "percent": 18, "resetsAt": ago(-4000)}]}
        elif name != "plan.discard":
            raise Failure("not_supported")
        return {}

    async def phone(self, reader, writer):
        self.phones[writer] = None
        self.event(writer, "hello", {"version": 1, "name": "studio-pc"})
        self.event(writer, "snapshot", self.snapshot())
        try:
            while line := await reader.readline():
                asked = json.loads(line)
                name, params = asked["method"], asked["params"]
                self.heard(method=name, params=params)
                if name in self.holding:
                    self.held.setdefault(name, []).append((writer, asked))
                    continue
                await self.reply(writer, asked)
        except (ConnectionError, asyncio.IncompleteReadError):
            pass
        finally:
            self.phones.pop(writer, None)
            writer.close()

    async def reply(self, writer, asked):
        try:
            if asked["method"] in self.failing:
                raise Failure(self.failing.pop(asked["method"]))
            answer = {"result": await self.method(writer, asked["method"], asked["params"])}
        except Failure as e:
            answer = {"error": {"code": str(e), "message": str(e)}}
        if not writer.is_closing():
            writer.write((json.dumps({"id": asked["id"], **answer}) + "\n").encode())
        await self.changed()

    # What wildos-link brings

    async def link(self, reader, writer):
        first = json.loads(await reader.readline())
        if first["type"] == "control":
            self.control = writer
            while line := await reader.readline():
                said = json.loads(line)
                self.heard(control=said)
                if said["type"] != "devices":
                    continue
                now = {d["id"] for d in said["devices"] if d["type"] == "phone" and d["usable"]}
                self.say("alerts", {"alerts": [a for a in map(self.alert, self.jobs) if a]}, now - self.usable)
                self.usable = now
            self.usable = set()
            return
        kind = first["first"].get("kind")
        self.heard(stream=first["first"])
        if kind == "phone":
            await self.phone(reader, writer)
        elif kind == "preview" and first["first"].get("port") == PORT:
            page_reader, page_writer = await asyncio.open_connection("127.0.0.1", PORT)
            await asyncio.gather(pipe(reader, page_writer), pipe(page_reader, writer))
        writer.close()

    async def act(self, reader, writer):
        what = json.loads(await reader.readline())
        do = what["do"]
        if do == "hold":
            self.holding.add(what["method"])
        elif do == "release":
            self.holding.clear()
            held, self.held = self.held, {}
            for writer_, asked in sum(held.values(), []):
                await self.reply(writer_, asked)
        elif do == "fail":
            self.failing[what["method"]] = what["code"]
        elif do == "drop":
            for phone in list(self.phones):
                phone.transport.abort()
        elif do == "ask":
            j = self.job(what["id"])
            kind = network() if what["id"] == "guide" else question()
            kind["requestId"] += f"-{time.time():.0f}"
            j.update(state="needs_you", line=None, since=ago(0), **{"network" if what["id"] == "guide" else "question": kind})
            self.say("alert", self.alert(j))
        elif do == "clear":
            self.carry_on(self.job(what["id"]), None)
        elif do == "line":
            self.job(what["id"])["line"] = what["text"]
        elif do == "plan":
            for phone in self.phones:
                self.event(phone, "plan", {"planId": f"p{self.plans}", "error": what.get("error"), "title": "Booking reminders by text", "jobs": [
                    {"title": "Store the times", "description": "A table for when each business wants its reminders sent.", "after": []},
                    {"title": "Send the texts", "description": "", "after": [1]}]})
        elif do == "empty":
            self.jobs = []
        elif do == "fill":
            self.jobs = sample()
            self.paused = False
        await self.changed()
        writer.write(b"done\n")
        writer.close()


async def pipe(reader, writer):
    try:
        while data := await reader.read(65536):
            writer.write(data)
            await writer.drain()
        writer.write_eof()
    except (ConnectionError, OSError):
        writer.close()


async def page(pc, reader, writer):
    """A dev server: a page, something to post to, and a socket that says it is live."""
    try:
        head = (await reader.readuntil(b"\r\n\r\n")).decode()
    except asyncio.IncompleteReadError:
        return writer.close()
    pc.heard(page=head)
    path = head.split(" ")[1]
    key = re.search(r"(?i)sec-websocket-key: *(\S+)", head)
    if key:
        accept = base64.b64encode(hashlib.sha1((key[1] + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").encode()).digest()).decode()
        writer.write(f"HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n".encode())
        await reader.read(1024)
        writer.write(b"\x81\x04Live")
        while await reader.read(1024):
            pass
        return writer.close()
    size = int((re.search(r"(?i)content-length: *(\d+)", head) or [0, 0])[1])
    body = await reader.readexactly(size)
    out = str(len(body)) if path == "/echo" else "<h3>Second</h3>" if path == "/second" else PAGE
    writer.write(f"HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: {len(out.encode())}\r\nConnection: close\r\n\r\n{out}".encode())
    writer.close()


async def main():
    pc = Pc()
    for name in ("link.sock", "do.sock"):
        if os.path.exists(f"{FOLDER}/{name}"):
            os.unlink(f"{FOLDER}/{name}")
    await asyncio.start_unix_server(pc.link, f"{FOLDER}/link.sock", limit=2 << 20)
    os.chmod(f"{FOLDER}/link.sock", 0o600)
    await asyncio.start_unix_server(pc.act, f"{FOLDER}/do.sock")
    await asyncio.start_server(lambda r, w: page(pc, r, w), "127.0.0.1", PORT)
    # The folder changes, which is what has wildos-link look at it.
    with open(f"{FOLDER}/server-id", "w") as f:
        f.write("stand-in\n")
    await asyncio.Event().wait()


async def do(what):
    reader, writer = await asyncio.open_unix_connection(f"{FOLDER}/do.sock")
    writer.write((what + "\n").encode())
    print((await reader.read()).decode().strip())


asyncio.run(do(sys.argv[3]) if len(sys.argv) > 3 else main())
