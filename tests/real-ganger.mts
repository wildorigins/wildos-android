// Ganger itself for the app's tests, with agents that follow a script:
//   npx tsx real-ganger.mts GANGER_CHECKOUT FOLDER
// It starts in FOLDER, where wildos-link looks, and prints READY. What its agents are told goes to
// FOLDER/prompts.log.
import { execFileSync } from "node:child_process";
import { appendFileSync, mkdirSync, mkdtempSync, symlinkSync, writeFileSync } from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";

const [checkout, folder] = process.argv.slice(2) as [string, string];
const server = `${checkout}/packages/server/src/server`;
const { createTestAgentClients } = await import(`${server}/test-utils/fake-agent-client.js`);
const { createScriptedAgentClient } = await import(`${server}/test-utils/scripted-agent-client.js`);
const { createTestGangerDaemon } = await import(`${server}/test-utils/ganger-daemon.js`);
const { DaemonClient } = await import(`${server}/test-utils/daemon-client.js`);

const dir = mkdtempSync(path.join(os.tmpdir(), "real-"));
process.env.CLAUDE_CONFIG_DIR = path.join(dir, "claude");
mkdirSync(process.env.CLAUDE_CONFIG_DIR);
const repo = path.join(dir, "storefront");
mkdirSync(repo);
const git = (...args: string[]) => execFileSync("git", args, { cwd: repo });
git("init", "-q", "-b", "main");
git("config", "user.email", "test@example.com");
git("config", "user.name", "Test");
writeFileSync(path.join(repo, "basket.js"), "one\ntwo\nthree\n");
git("add", ".");
git("commit", "-qm", "First");

const play = async (turn: any) => {
  appendFileSync(path.join(folder, "prompts.log"), `${JSON.stringify(turn.prompt)}\n`);
  if (turn.prompt.includes("Move to Node")) {
    const answer = await turn.ask({
      kind: "question",
      name: "AskUserQuestion",
      input: { questions: [{ question: "Which version?", header: "Version", options: [{ label: "Node 20" }, { label: "Node 22" }] }] },
    });
    turn.say(`Going with ${JSON.stringify(answer).includes("Node 22") ? "twenty two" : "something else"}.`);
  } else if (turn.prompt.includes("Fix rounding")) {
    writeFileSync(path.join(turn.cwd, "basket.js"), "one\npence\nthree\n");
    turn.say("Prices are kept in pence.");
  } else if (turn.prompt.includes("Long job")) {
    turn.say("Working on it.");
    await turn.hold();
  } else {
    turn.say("All done here.");
  }
};
const daemon = await createTestGangerDaemon({
  agentClients: {
    ...createTestAgentClients(),
    claude: createScriptedAgentClient("claude", play),
    codex: createScriptedAgentClient("codex", play),
  },
});
// wildos-link takes the folder for Ganger's once it has server-id in it.
for (const file of ["link.sock", "server-id"]) {
  symlinkSync(path.join(daemon.gangerHome, file), path.join(folder, file));
}
const client = new DaemonClient({ url: `ws://127.0.0.1:${daemon.port}/ws`, appVersion: "999.0.0", clientId: crypto.randomUUID() });
await client.connect();
await client.createWorkspace({ source: { kind: "directory", path: repo } });
for (const [slug, title] of [["node", "Move to Node 22"], ["rounding", "Fix rounding in the basket"], ["long", "Long job"]] as const) {
  const made = await client.createWorkspace({ source: { kind: "worktree", cwd: repo, worktreeSlug: slug, baseBranch: "main" } });
  await client.createAgent({ provider: "claude", cwd: made.workspace!.workspaceDirectory, workspaceId: made.workspace!.id, title, initialPrompt: title });
}
http.createServer((_, res) => res.end(execFileSync("git", ["show", "main:basket.js"], { cwd: repo }))).listen(6900, "127.0.0.1");
writeFileSync(path.join(folder, "ready"), "");
console.log("READY");
