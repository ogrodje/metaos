// `node --test elysium/linear-bridge/`: the bridge against fakes of Linear, GitHub and Canvas
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import { createServer } from "node:http";
import type { AddressInfo } from "node:net";
import { describe, it } from "node:test";
import {
  actionOf,
  agentText,
  answerMessages,
  Bridge,
  Canvas,
  canvasTitle,
  closedBranch,
  deployRunOf,
  DISCORD_COMMANDS,
  discordPrompt,
  DiscordReporter,
  finalActivity,
  linearIssueIn,
  messageText,
  githubPrompt,
  linearEventKey,
  MetaOS,
  Sentry,
  promptFor,
  pullRequestIn,
  requestOf,
  server,
  verifyGitHub,
  verifyWebhook,
} from "./bridge.ts";
import type {
  ActivityContent,
  AgentSessionEvent,
  CanvasEvent,
  Config,
  DiscordInteraction,
  DiscordMessageEvent,
  GitHubRequest,
  PullRequest,
} from "./bridge.ts";
import { DiscordError } from "./discord.ts";
import type { DiscordChannel, MessageBody } from "./discord.ts";
import { sentryIssuesConfigFromEnv } from "./sentry-issues.ts";

// Discord user IDs: Oto, whose Canvas is "oto", and Ana, whose is "ana"
const OTO = "111111111111111111";
const ANA = "222222222222222222";

const config: Config = {
  port: 0,
  linearWebhookSecret: "lin_wh_test",
  linearClientId: "client",
  linearClientSecret: "secret",
  githubWebhookSecret: "gh_wh_test",
  githubToken: "gh_token",
  githubLogin: "elysium-og",
  canvases: [
    { name: "team", url: "http://canvas", key: "k0", publicUrl: "https://agent.example/canvas", emails: [], github: [], discord: [] },
    {
      name: "oto",
      url: "http://canvas-oto",
      key: "k1",
      publicUrl: "https://agent-oto.example/canvas",
      emails: ["oto@example.com"],
      github: ["otobrglez"],
      discord: [OTO],
    },
    {
      name: "ana",
      url: "http://canvas-ana",
      key: "k2",
      publicUrl: "https://agent-ana.example/canvas",
      emails: ["ana@example.com"],
      github: ["ana"],
      discord: [ANA],
    },
  ],
  maxBudgetPerRun: 5,
  maxBudgetPerAnalysis: 2,
  pollMs: 5,
};

const SESSION = "5b2d7f1e-1111-4222-8333-944455556666";

// Linear's webhookId is the webhook's: the same in every delivery
function sessionEvent(overrides: Partial<AgentSessionEvent> = {}): AgentSessionEvent {
  return {
    type: "AgentSessionEvent",
    action: "created",
    webhookId: "the-webhook",
    webhookTimestamp: Date.now(),
    promptContext: '<issue identifier="OG-86"><title>Verify the preview</title></issue>',
    agentSession: {
      id: SESSION,
      creator: { id: "u1", name: "Oto", email: "Oto@Example.com" },
      issue: { id: "issue-1", identifier: "OG-86", title: "Verify the preview", url: "https://linear.app/ogrodje/issue/OG-86" },
    },
    ...overrides,
  };
}

function sign(body: string, secret = config.linearWebhookSecret): string {
  return createHmac("sha256", secret).update(body).digest("hex");
}

describe("verifyWebhook", () => {
  const body = JSON.stringify({ webhookTimestamp: 1_000_000 });
  it("accepts Linear's signature within a minute", () => {
    assert.equal(verifyWebhook(Buffer.from(body), sign(body), config.linearWebhookSecret, 1_030_000), true);
  });
  it("refuses another secret's, a missing one and a tampered body", () => {
    assert.equal(verifyWebhook(Buffer.from(body), sign(body, "other"), config.linearWebhookSecret, 1_000_000), false);
    assert.equal(verifyWebhook(Buffer.from(body), undefined, config.linearWebhookSecret, 1_000_000), false);
    assert.equal(verifyWebhook(Buffer.from(`${body} `), sign(body), config.linearWebhookSecret, 1_000_000), false);
  });
  it("refuses a delivery older than a minute, a replay", () => {
    assert.equal(verifyWebhook(Buffer.from(body), sign(body), config.linearWebhookSecret, 1_061_000), false);
  });
});

describe("from Canvas' events to what's reported", () => {
  const action: CanvasEvent = {
    id: "a1",
    kind: "ActionEvent",
    timestamp: "t1",
    source: "agent",
    tool_name: "terminal",
    summary: 'terminal: {"command": "git status"}',
  };
  it("an agent's step is an action, without the tool's name twice", () => {
    assert.deepEqual(actionOf(action), { type: "action", action: "terminal", parameter: '{"command": "git status"}' });
  });
  it("other events aren't steps", () => {
    assert.equal(actionOf({ ...action, kind: "ObservationEvent" }), null);
    assert.equal(actionOf({ ...action, source: "user" }), null);
  });
  it("the agent's words, but not the user's", () => {
    const message: CanvasEvent = {
      id: "m1",
      kind: "MessageEvent",
      timestamp: "t2",
      source: "agent",
      llm_message: { role: "assistant", content: [{ type: "text", text: "Done: PR #12" }] },
    };
    assert.equal(agentText(message), "Done: PR #12");
    assert.equal(agentText({ ...message, source: "user", llm_message: { role: "user", content: [] } }), null);
  });
  it("the last status says how it ends", () => {
    assert.deepEqual(finalActivity("finished", "All done", false, null), { type: "response", body: "All done" });
    assert.deepEqual(finalActivity("finished", null, false, null), { type: "response", body: "Done." });
    assert.deepEqual(finalActivity("paused", "half", true, null), { type: "response", body: "Stopped, as asked." });
    assert.equal(finalActivity("error", null, false, "LLM down").type, "error");
    assert.equal(finalActivity("stuck", "x", false, null).type, "error");
  });
  it("a pull request named in the agent's last words, if it's ogrodje's", () => {
    assert.equal(pullRequestIn("Opened https://github.com/ogrodje/metaos/pull/123 for it"), "ogrodje/metaos#123");
    assert.equal(pullRequestIn("See https://github.com/someone/else/pull/1"), null);
    assert.equal(pullRequestIn(null), null);
  });
  it("the prompt carries Linear's context and the issue", () => {
    const prompt = promptFor(sessionEvent());
    assert.match(prompt, /<issue identifier="OG-86">/);
    assert.match(prompt, /OG-86 \(https:\/\/linear\.app\/ogrodje\/issue\/OG-86\)/);
    assert.match(prompt, /elysium\/og-86-/);
    assert.doesNotMatch(prompt, /\n\n\n/);
  });
});

// --- Fakes ------------------------------------------------------------------------------------------------------------

class FakeLinear {
  activities: { session: string; content: ActivityContent; ephemeral: boolean }[] = [];
  links: string[] = [];
  started: string[] = [];
  comments: { issueId: string; body: string }[] = [];
  async comment(issueId: string, body: string) {
    this.comments.push({ issueId, body });
  }
  async activity(session: string, content: ActivityContent, ephemeral = false) {
    this.activities.push({ session, content, ephemeral });
  }
  async link(_session: string, url: string) {
    this.links.push(url);
  }
  async markStarted(issueId: string) {
    this.started.push(issueId);
  }
}

const PR: PullRequest = {
  number: 7,
  title: "Add GitHub to people",
  html_url: "https://github.com/ogrodje/metaos/pull/7",
  user: { login: "elysium-og" },
  head: { ref: "elysium/og-85-github", repo: { full_name: "ogrodje/metaos" } },
  base: { repo: { full_name: "ogrodje/metaos" } },
};

class FakeGitHub {
  reactions: { repo: string; on: string; id: number }[] = [];
  comments: { repo: string; number: number; body: string }[] = [];
  async pullRequest() {
    return PR;
  }
  async react(repo: string, on: string, id: number) {
    this.reactions.push({ repo, on, id });
  }
  async comment(repo: string, number: number, body: string) {
    this.comments.push({ repo, number, body });
  }
}

class FakeCanvas {
  target: { name: string; emails: string[]; github: string[]; discord: string[]; publicUrl: string };
  constructor(name: string, emails: string[], github: string[], publicUrl: string, discord: string[] = []) {
    this.target = { name, emails, github, discord, publicUrl };
  }
  conversations = new Map<string, { status: string; events: CanvasEvent[]; tags: Record<string, string>; title?: string }>();
  starts: { id: string; prompt: string; title: string; tags: Record<string, string>; budget?: number }[] = [];
  messages: { id: string; text: string }[] = [];
  interrupts = 0;
  #clock = 0;
  #tick() {
    this.#clock += 1;
    return `2026-11-27T10:00:${String(this.#clock).padStart(2, "0")}`;
  }
  add(id: string, event: Omit<CanvasEvent, "timestamp">) {
    this.conversations.get(id)?.events.push({ ...event, timestamp: this.#tick() });
  }
  say(id: string, eventId: string, text: string) {
    this.add(id, {
      id: eventId,
      kind: "MessageEvent",
      source: "agent",
      llm_message: { role: "assistant", content: [{ type: "text", text }] },
    });
  }
  finish(id: string) {
    this.conversations.get(id)!.status = "finished";
  }
  async conversation(id: string) {
    const c = this.conversations.get(id);
    return c ? { id, execution_status: c.status, tags: c.tags } : null;
  }
  async start(id: string, prompt: string, title: string, tags: Record<string, string>, budget?: number) {
    this.starts.push({ id, prompt, title, tags, ...(budget === undefined ? {} : { budget }) });
    this.conversations.set(id, { status: "running", events: [], tags, title });
  }
  async message(id: string, text: string) {
    this.messages.push({ id, text });
    const c = this.conversations.get(id);
    if (c) c.status = "running";
  }
  async interrupt(id: string) {
    this.interrupts += 1;
    const c = this.conversations.get(id);
    if (c) c.status = "paused";
  }
  async tag(id: string, tags: Record<string, string>) {
    const c = this.conversations.get(id);
    if (c) c.tags = { ...c.tags, ...tags };
  }
  async tagged(key: string, value: string) {
    return (await this.taggedAll(key, value))[0] ?? null;
  }
  // The newest first, as Canvas' search has them
  async taggedAll(key: string, value: string) {
    return (await this.#recent()).filter((c) => c.tags[key] === value);
  }
  async withTag(key: string) {
    return (await this.#recent()).filter((c) => c.tags[key]);
  }
  async running() {
    return (await this.#recent()).filter((c) => c.execution_status === "running");
  }
  async #recent() {
    return [...this.conversations].reverse().map(([id, c]) => ({ id, execution_status: c.status, tags: c.tags, title: c.title }));
  }
  forks: { from: string; id: string; title: string; tags: Record<string, string> }[] = [];
  async fork(from: string, id: string, title: string, tags: Record<string, string>) {
    this.forks.push({ from, id, title, tags });
    const source = this.conversations.get(from)!;
    this.conversations.set(id, { status: "idle", events: source.events.map((e) => ({ ...e })), tags, title });
  }
  async events(id: string, since: string | undefined) {
    return (this.conversations.get(id)?.events ?? []).filter((e) => !since || e.timestamp >= since);
  }
  // As the real one: those running with a tag of the bridge's
  async runningFromBridge() {
    const ours = ["linearsession", "githubpr", "sentrytriage", "discordthread"];
    return (await this.running()).filter((c) => ours.some((tag) => c.tags[tag]));
  }
}

const until = async (check: () => boolean, ms = 2000) => {
  const end = Date.now() + ms;
  while (!check()) {
    if (Date.now() > end) throw new Error("timed out");
    await new Promise((r) => setTimeout(r, 5));
  }
};

function bridge(sentryIssues: unknown = null) {
  const linear = new FakeLinear();
  const github = new FakeGitHub();
  const canvases = config.canvases.map((c) => new FakeCanvas(c.name, c.emails, c.github, c.publicUrl, c.discord));
  const canvas = canvases[1]; // oto's, whom the requests are from
  // @ts-expect-error: the fakes stand in for Linear, Canvas, GitHub and the Sentry sync
  return { linear, github, canvas, canvases, bridge: new Bridge(config, linear, canvases, github, sentryIssues) };
}

describe("a Linear session", () => {
  it("delegated: a thought at once, a conversation under the session's ID, its steps, then its answer", async () => {
    const { linear, canvas, bridge: b } = bridge();
    await b.handle(sessionEvent());
    assert.equal(linear.activities[0].content.type, "thought");
    assert.equal(linear.activities[0].ephemeral, true);
    assert.equal(canvas.starts[0].id, SESSION);
    assert.equal(canvas.starts[0].title, "OG-86: Verify the preview");
    assert.deepEqual(canvas.starts[0].tags, { linearsession: SESSION, linearissue: "og-86" });
    assert.deepEqual(linear.links, [`https://agent-oto.example/canvas/conversations/${SESSION}`]);
    assert.deepEqual(linear.started, ["issue-1"]);

    canvas.add(SESSION, { id: "a1", kind: "ActionEvent", source: "agent", tool_name: "terminal", summary: "terminal: ls" });
    canvas.say(SESSION, "m1", "Opened https://github.com/ogrodje/metaos/pull/5");
    await until(() => linear.activities.some((a) => a.content.type === "action"));
    canvas.finish(SESSION);
    await until(() => linear.activities.at(-1)?.content.type === "response");
    assert.deepEqual(linear.activities.at(-1)?.content, {
      type: "response",
      body: "Opened https://github.com/ogrodje/metaos/pull/5",
    });
    assert.equal(linear.activities.filter((a) => a.content.type === "action").length, 1);
    // So feedback on the pull request finds the conversation
    await until(() => canvas.conversations.get(SESSION)!.tags.githubpr === "ogrodje/metaos#5");
  });

  it("the same event twice is done once", async () => {
    const { canvas, bridge: b } = bridge();
    await b.handle(sessionEvent());
    await b.handle(sessionEvent());
    assert.equal(canvas.starts.length, 1);
    canvas.finish(SESSION);
  });

  it("every session is done, though Linear's webhookId is the same in all of them", async () => {
    const { canvas, bridge: b } = bridge();
    const other = "7c3e0000-1111-4222-8333-944455550000";
    assert.notEqual(linearEventKey(sessionEvent()), linearEventKey(sessionEvent({ agentSession: { ...sessionEvent().agentSession, id: other } })));
    await b.handle(sessionEvent());
    await b.handle(sessionEvent({ agentSession: { ...sessionEvent().agentSession, id: other } }));
    assert.deepEqual(canvas.starts.map((s) => s.id), [SESSION, other]);
    canvas.finish(SESSION);
    canvas.finish(other);
  });

  it("prompted: the reply goes to the same conversation, and only what follows it is reported", async () => {
    const { linear, canvas, bridge: b } = bridge();
    canvas.conversations.set(SESSION, { status: "finished", events: [], tags: { linearsession: SESSION } });
    canvas.add(SESSION, { id: "old", kind: "ActionEvent", source: "agent", tool_name: "terminal", summary: "terminal: old" });
    await b.handle(
      sessionEvent({ action: "prompted", agentActivity: { id: "act-1", content: { type: "prompt", body: "Also add a test" } } }),
    );
    assert.deepEqual(canvas.messages.map((m) => m.text), ["Also add a test"]);
    assert.equal(canvas.starts.length, 0);
    canvas.add(SESSION, { id: "new", kind: "ActionEvent", source: "agent", tool_name: "file_editor", summary: "file_editor: x" });
    await until(() => linear.activities.some((a) => a.content.type === "action"));
    canvas.finish(SESSION);
    await until(() => linear.activities.at(-1)?.content.type === "response");
    const actions = linear.activities.filter((a) => a.content.type === "action").map((a) => a.content);
    assert.deepEqual(actions, [{ type: "action", action: "file_editor", parameter: "x" }]);
  });

  it("stop: the conversation is interrupted and the session told", async () => {
    const { linear, canvas, bridge: b } = bridge();
    await b.handle(sessionEvent());
    await b.handle(sessionEvent({ action: "prompted", agentActivity: { id: "act-2", signal: "stop", content: { type: "prompt" } } }));
    assert.equal(canvas.interrupts, 1);
    await until(() => linear.activities.at(-1)?.content.type === "response");
    assert.deepEqual(linear.activities.at(-1)?.content, { type: "response", body: "Stopped, as asked." });
  });

  it("a failure is reported to the session as an error", async () => {
    const { linear, canvas, bridge: b } = bridge();
    canvas.start = async () => {
      throw new Error("no active agent profile");
    };
    await b.handle(sessionEvent());
    assert.equal(linear.activities.at(-1)?.content.type, "error");
  });

  it("runs in its creator's own Canvas, found by email whatever its case", async () => {
    const { canvases, bridge: b } = bridge();
    const event = sessionEvent({
      agentSession: { ...sessionEvent().agentSession, creator: { id: "u2", name: "Ana", email: "ANA@example.com" } },
    });
    await b.handle(event);
    assert.deepEqual(canvases.map((c) => c.starts.length), [0, 0, 1]);
    canvases[2].finish(SESSION);
  });

  it("someone with no Canvas gets an answer, and nothing runs anywhere, not even in the team's", async () => {
    const { linear, canvases, bridge: b } = bridge();
    const stranger = { id: "u3", name: "Eve", email: "eve@example.com" };
    await b.handle(sessionEvent({ agentSession: { ...sessionEvent().agentSession, creator: stranger } }));
    assert.deepEqual(canvases.map((c) => c.starts.length), [0, 0, 0]);
    assert.equal(linear.activities.length, 1);
    assert.match((linear.activities[0].content as { body: string }).body, /Eve has no Canvas/);
  });
});

// --- GitHub ------------------------------------------------------------------------------------------------------------

const repository = { full_name: "ogrodje/metaos" };

function comment(body: string, login = "otobrglez") {
  return {
    action: "created",
    sender: { login },
    repository,
    issue: { number: 7, pull_request: {} },
    comment: { id: 99, body, html_url: "https://github.com/ogrodje/metaos/pull/7#issuecomment-99" },
  };
}

describe("what on GitHub asks Elysium", () => {
  it("a pull request comment that mentions @elysium-og, as a word", () => {
    const asked = requestOf("issue_comment", "d1", comment("@Elysium-og please rename this"), "elysium-og");
    assert.equal(asked?.kind, "comment");
    assert.equal(asked?.number, 7);
    assert.deepEqual(asked?.reaction, { on: "issue", id: 99 });
    assert.equal(requestOf("issue_comment", "d1", comment("ping @elysium-ogre"), "elysium-og"), null);
    assert.equal(requestOf("issue_comment", "d1", comment("no mention"), "elysium-og"), null);
  });
  it("not on an issue, nor Elysium's own words, nor a bot's", () => {
    const onIssue = { ...comment("@elysium-og"), issue: { number: 7 } };
    assert.equal(requestOf("issue_comment", "d1", onIssue, "elysium-og"), null);
    assert.equal(requestOf("issue_comment", "d1", comment("@elysium-og", "elysium-og"), "elysium-og"), null);
    const bot = { ...comment("@elysium-og"), sender: { login: "dependabot[bot]", type: "Bot" } };
    assert.equal(requestOf("issue_comment", "d1", bot, "elysium-og"), null);
  });
  it("changes requested on a pull request Elysium opened, or a review that mentions it", () => {
    const review = (state: string, body: string, author = "elysium-og") => ({
      action: "submitted",
      sender: { login: "otobrglez" },
      repository,
      pull_request: { number: 7, user: { login: author } },
      review: { state, body, html_url: "https://github.com/ogrodje/metaos/pull/7#pullrequestreview-1" },
    });
    assert.equal(requestOf("pull_request_review", "d2", review("changes_requested", "Rename it"), "elysium-og")?.kind, "review");
    assert.equal(requestOf("pull_request_review", "d2", review("approved", "LGTM"), "elysium-og"), null);
    assert.equal(requestOf("pull_request_review", "d2", review("changes_requested", "x", "someone"), "elysium-og"), null);
    assert.equal(requestOf("pull_request_review", "d2", review("commented", "@elysium-og look", "someone"), "elysium-og")?.kind, "review");
  });
  it("a review comment that mentions it, with its place", () => {
    const inline = {
      action: "created",
      sender: { login: "otobrglez" },
      repository,
      pull_request: { number: 7, user: { login: "someone" } },
      comment: { id: 5, body: "@elysium-og off by one", html_url: "u", path: "src/A.kt", line: 12, diff_hunk: "@@ -1 +1 @@" },
    };
    const asked = requestOf("pull_request_review_comment", "d3", inline, "elysium-og");
    assert.deepEqual([asked?.kind, asked?.path, asked?.line, asked?.reaction?.on], ["review comment", "src/A.kt", 12, "pull"]);
  });
  it("its prompt: the pull request, what was asked, and the branch to push to, or not a fork's", () => {
    const asked = requestOf("issue_comment", "d1", comment("@elysium-og rename x"), "elysium-og") as GitHubRequest;
    assert.match(githubPrompt(asked, PR), /Push to its branch, `elysium\/og-85-github`, on top of what's there/);
    assert.match(githubPrompt(asked, PR), /Never force-push/);
    const fork = { ...PR, head: { ref: "main", repo: { full_name: "someone/metaos" } } };
    assert.match(githubPrompt(asked, fork), /a fork's, which you can't push to/);
    assert.match(githubPrompt(asked, fork), /new branch in ogrodje\/metaos .* takes over #7 and credits its author/);
    assert.match(githubPrompt(asked, PR), /> @elysium-og rename x/);
  });
  it("GitHub's signature", () => {
    const body = '{"a":1}';
    const signature = `sha256=${sign(body, "gh_wh_test")}`;
    assert.equal(verifyGitHub(Buffer.from(body), signature, "gh_wh_test"), true);
    assert.equal(verifyGitHub(Buffer.from(body), sign(body, "gh_wh_test"), "gh_wh_test"), false);
    assert.equal(verifyGitHub(Buffer.from(body), undefined, "gh_wh_test"), false);
  });
});

describe("a request on a pull request", () => {
  const asked = (login = "otobrglez", delivery = "d1") =>
    requestOf("issue_comment", delivery, comment("@elysium-og rename x", login), "elysium-og") as GitHubRequest;

  it("from someone without a Canvas: nothing, not even a reaction (the repositories are public)", async () => {
    const { github, canvases, bridge: b } = bridge();
    await b.handleGitHub(asked("stranger"));
    assert.deepEqual([github.reactions.length, github.comments.length, ...canvases.map((c) => c.starts.length)], [0, 0, 0, 0, 0]);
  });

  it("a new conversation in the asker's Canvas, 👀 at once, and its answer on the pull request", async () => {
    const { github, canvas, bridge: b } = bridge();
    await b.handleGitHub(asked());
    assert.deepEqual(github.reactions, [{ repo: "ogrodje/metaos", on: "issue", id: 99 }]);
    assert.equal(canvas.starts.length, 1);
    assert.deepEqual(canvas.starts[0].tags, { githubpr: "ogrodje/metaos#7", githubauthor: "otobrglez" });
    const id = canvas.starts[0].id;
    canvas.say(id, "m1", "Renamed it in 3f2a1c.");
    canvas.finish(id);
    await until(() => github.comments.length === 1);
    assert.match(github.comments[0].body, /^Renamed it in 3f2a1c\./);
    assert.match(github.comments[0].body, /for @otobrglez/);
    assert.match(github.comments[0].body, new RegExp(`agent-oto\\.example/canvas/conversations/${id}`));
  });

  it("goes on in the conversation the pull request came from, if it's the asker's", async () => {
    const { github, canvas, bridge: b } = bridge();
    canvas.conversations.set(SESSION, { status: "finished", events: [], tags: { linearsession: SESSION, githubpr: "ogrodje/metaos#7" } });
    await b.handleGitHub(asked());
    assert.equal(canvas.starts.length, 0);
    assert.equal(canvas.messages[0].id, SESSION);
    assert.match(canvas.messages[0].text, /Feedback on your pull request ogrodje\/metaos#7/);
    canvas.say(SESSION, "m2", "Done, pushed.");
    canvas.finish(SESSION);
    await until(() => github.comments.length === 1);
    assert.match(github.comments[0].body, /^Done, pushed\./);
  });

  it("the same delivery twice is done once", async () => {
    const { canvas, bridge: b } = bridge();
    await b.handleGitHub(asked("otobrglez", "same"));
    await b.handleGitHub(asked("otobrglez", "same"));
    assert.equal(canvas.starts.length, 1);
    canvas.finish(canvas.starts[0].id);
  });
});

describe("the HTTP endpoints", () => {
  it("answer Linear's and GitHub's signed deliveries at once, refuse anything else", async () => {
    const handled: string[] = [];
    // @ts-expect-error: only handle() and handleGitHub() are used
    const http = server(config, {
      handle: async () => void handled.push("linear"),
      handleGitHub: async () => void handled.push("github"),
    });
    await new Promise<void>((r) => http.listen(0, r));
    const url = `http://127.0.0.1:${(http.address() as AddressInfo).port}`;
    try {
      const body = JSON.stringify(sessionEvent());
      assert.equal((await fetch(`${url}/linear/webhook`, { method: "POST", body, headers: { "linear-signature": sign(body) } })).status, 200);
      const forged = await fetch(`${url}/linear/webhook`, { method: "POST", body, headers: { "linear-signature": sign(body, "x") } });
      assert.equal(forged.status, 401);

      const gh = JSON.stringify(comment("@elysium-og hi"));
      const headers = { "x-hub-signature-256": `sha256=${sign(gh, "gh_wh_test")}`, "x-github-event": "issue_comment", "x-github-delivery": "d9" };
      assert.equal((await fetch(`${url}/github/webhook`, { method: "POST", body: gh, headers })).status, 202);
      const ghForged = { ...headers, "x-hub-signature-256": `sha256=${sign(gh, "x")}` };
      assert.equal((await fetch(`${url}/github/webhook`, { method: "POST", body: gh, headers: ghForged })).status, 401);

      assert.equal((await fetch(`${url}/healthz`)).status, 200);
      assert.equal((await fetch(`${url}/other`)).status, 404);
      await until(() => handled.length === 2);
      assert.deepEqual(handled.sort(), ["github", "linear"]);
    } finally {
      http.close();
    }
  });
});

describe("MetaOS' MCP server, as Elysium's service account", () => {
  /** Keycloak and MetaOS, as far as the bridge sees them: tokens by client credentials, and an MCP server that wants one */
  async function upstreams() {
    const seen = { tokens: 0, mcp: [] as { authorization?: string; session?: string; body: string }[] };
    let valid = "t1";
    const keycloak = createServer((request, response) => {
      let body = "";
      request.on("data", (c) => (body += c)).on("end", () => {
        const form = new URLSearchParams(body);
        if (form.get("grant_type") !== "client_credentials" || form.get("client_secret") !== "s3cret") {
          return response.writeHead(401).end(JSON.stringify({ error: "unauthorized_client" }));
        }
        seen.tokens++;
        response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ access_token: valid, expires_in: 1800 }));
      });
    });
    const mcp = createServer((request, response) => {
      let body = "";
      request.on("data", (c) => (body += c)).on("end", () => {
        seen.mcp.push({ authorization: request.headers.authorization, session: request.headers["mcp-session-id"] as string, body });
        if (request.headers.authorization !== `Bearer ${valid}`) return response.writeHead(401).end();
        response.writeHead(200, { "Content-Type": "text/event-stream", "Mcp-Session-Id": "s1", "Set-Cookie": "x=y" });
        response.write("event: message\ndata: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\n\n");
        response.end();
      });
    });
    await Promise.all([keycloak, mcp].map((s) => new Promise<void>((r) => s.listen(0, "127.0.0.1", r))));
    const at = (s: ReturnType<typeof createServer>) => `http://127.0.0.1:${(s.address() as AddressInfo).port}`;
    return {
      seen,
      rotate: (token: string) => void (valid = token),
      metaos: { mcpUrl: `${at(mcp)}/mcp`, tokenUrl: `${at(keycloak)}/token`, clientId: "elysium", clientSecret: "s3cret" },
      close: () => [keycloak, mcp].forEach((s) => s.close()),
    };
  }

  it("passes the agent's request on with a token of its own, not the agent's, and streams the answer back", async () => {
    const up = await upstreams();
    // @ts-expect-error: the bridge isn't used here
    const http = server({ ...config, metaos: up.metaos }, {});
    await new Promise<void>((r) => http.listen(0, r));
    const url = `http://127.0.0.1:${(http.address() as AddressInfo).port}/mcp/metaos`;
    try {
      const call = (headers: Record<string, string> = {}) =>
        fetch(url, {
          method: "POST",
          body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}',
          headers: { "Content-Type": "application/json", Accept: "application/json, text/event-stream", ...headers },
        });

      const first = await call({ Authorization: "Bearer the-agents-own" });
      assert.equal(first.status, 200);
      assert.equal(first.headers.get("mcp-session-id"), "s1");
      assert.equal(first.headers.get("set-cookie"), null);
      assert.match(await first.text(), /"result":\{\}/);
      assert.equal(up.seen.mcp[0].authorization, "Bearer t1");
      assert.equal(up.seen.mcp[0].body, '{"jsonrpc":"2.0","id":1,"method":"tools/list"}');

      // The same token while it lasts, the session passed on
      await (await call({ "Mcp-Session-Id": "s1" })).text();
      assert.equal(up.seen.tokens, 1);
      assert.equal(up.seen.mcp[1].session, "s1");

      // A token MetaOS turns down: a new one, once
      up.rotate("t2");
      assert.equal((await call()).status, 200);
      assert.equal(up.seen.tokens, 2);
      assert.equal(up.seen.mcp.at(-1)?.authorization, "Bearer t2");

      // Not through Cloudflare, and not without MetaOS configured
      assert.equal((await call({ "cf-connecting-ip": "203.0.113.9" })).status, 404);
    } finally {
      http.close();
      up.close();
    }
  });

  it("is off without MetaOS' configuration, and says so when Keycloak won't give a token", async () => {
    // @ts-expect-error: the bridge isn't used here
    const off = server(config, {});
    await new Promise<void>((r) => off.listen(0, r));
    const up = await upstreams();
    // @ts-expect-error: the bridge isn't used here
    const wrong = server(config, {}, new MetaOS({ ...up.metaos, clientSecret: "wrong" }));
    await new Promise<void>((r) => wrong.listen(0, r));
    try {
      assert.equal((await fetch(`http://127.0.0.1:${(off.address() as AddressInfo).port}/mcp/metaos`, { method: "POST", body: "{}" })).status, 404);
      const refused = await fetch(`http://127.0.0.1:${(wrong.address() as AddressInfo).port}/mcp/metaos`, { method: "POST", body: "{}" });
      assert.equal(refused.status, 502);
      assert.equal(up.seen.mcp.length, 0);
    } finally {
      off.close();
      wrong.close();
      up.close();
    }
  });
});

describe("Sentry's MCP server, with Elysium's Sentry token", () => {
  /** Sentry's hosted MCP server, as far as the bridge sees it: a Sentry token as Sentry-Bearer, or nothing */
  async function upstream() {
    const seen: { authorization?: string; url?: string; body: string }[] = [];
    const mcp = createServer((request, response) => {
      let body = "";
      request.on("data", (c) => (body += c)).on("end", () => {
        seen.push({ authorization: request.headers.authorization, url: request.url, body });
        if (request.headers.authorization !== "Sentry-Bearer sntrys-elysium") return response.writeHead(401).end();
        response.writeHead(200, { "Content-Type": "text/event-stream", "Mcp-Session-Id": "s9", "Set-Cookie": "x=y" });
        response.end('event: message\ndata: {"jsonrpc":"2.0","id":1,"result":{"tools":[]}}\n\n');
      });
    });
    await new Promise<void>((r) => mcp.listen(0, "127.0.0.1", r));
    const at = `http://127.0.0.1:${(mcp.address() as AddressInfo).port}`;
    return { seen, sentry: { mcpUrl: `${at}/mcp/ogrodje?disable-skills=project-management`, token: "sntrys-elysium" }, close: () => mcp.close() };
  }

  it("passes the agent's request on with Elysium's token as Sentry-Bearer, not the agent's, to its address", async () => {
    const up = await upstream();
    // @ts-expect-error: the bridge isn't used here
    const http = server({ ...config, sentry: up.sentry }, {});
    await new Promise<void>((r) => http.listen(0, r));
    const url = `http://127.0.0.1:${(http.address() as AddressInfo).port}/mcp/sentry`;
    try {
      const answer = await fetch(`${url}?skills=all`, {
        method: "POST",
        body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}',
        headers: {
          "Content-Type": "application/json",
          Accept: "application/json, text/event-stream",
          Authorization: "Bearer the-agents-own",
        },
      });
      assert.equal(answer.status, 200);
      assert.equal(answer.headers.get("mcp-session-id"), "s9");
      assert.equal(answer.headers.get("set-cookie"), null);
      assert.match(await answer.text(), /"tools":\[\]/);
      // Its own address, whatever the agent asked for after /mcp/sentry
      assert.deepEqual(up.seen, [
        {
          authorization: "Sentry-Bearer sntrys-elysium",
          url: "/mcp/ogrodje?disable-skills=project-management",
          body: '{"jsonrpc":"2.0","id":1,"method":"tools/list"}',
        },
      ]);

      // Not through Cloudflare
      assert.equal((await fetch(url, { method: "POST", body: "{}", headers: { "cf-ray": "8f0e" } })).status, 404);
      assert.equal(up.seen.length, 1);
    } finally {
      http.close();
      up.close();
    }
  });

  it("is off without its token, and says so when Sentry can't be reached", async () => {
    // @ts-expect-error: the bridge isn't used here
    const off = server(config, {});
    await new Promise<void>((r) => off.listen(0, r));
    // @ts-expect-error: the bridge isn't used here
    const down = server(config, {}, null, new Sentry({ mcpUrl: "http://127.0.0.1:9/mcp/ogrodje", token: "sntrys-elysium" }));
    await new Promise<void>((r) => down.listen(0, r));
    try {
      assert.equal((await fetch(`http://127.0.0.1:${(off.address() as AddressInfo).port}/mcp/sentry`, { method: "POST", body: "{}" })).status, 404);
      const unreachable = await fetch(`http://127.0.0.1:${(down.address() as AddressInfo).port}/mcp/sentry`, { method: "POST", body: "{}" });
      assert.equal(unreachable.status, 502);
      assert.equal(await unreachable.text(), "Sentry isn't answering");
    } finally {
      off.close();
      down.close();
    }
  });
});

describe("previews", () => {
  const closed = (merged: boolean, head = "ogrodje/metaos", repo = "ogrodje/metaos") => ({
    action: "closed",
    repository: { full_name: repo },
    pull_request: { merged, head: { ref: "elysium/og-1", repo: { full_name: head } } },
  });

  it("a pull request of MetaOS' merged or closed is its branch's preview done with; not a fork's, nor another repository's", () => {
    assert.equal(closedBranch("pull_request", closed(true)), "elysium/og-1");
    assert.equal(closedBranch("pull_request", closed(false)), "elysium/og-1");
    assert.equal(closedBranch("pull_request", { ...closed(true), action: "opened" }), null);
    assert.equal(closedBranch("pull_request", closed(true, "someone/metaos")), null);
    assert.equal(closedBranch("pull_request", closed(true, "ogrodje/goo", "ogrodje/goo")), null);
    assert.equal(closedBranch("issue_comment", closed(true)), null);
  });

  it("the bridge tells the previews' manager, signed deliveries only", async () => {
    const told: { auth?: string; body: string }[] = [];
    const manager = createServer((request, response) => {
      let body = "";
      request.on("data", (c) => (body += c)).on("end", () => {
        told.push({ auth: request.headers.authorization, body });
        response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ down: [1] }));
      });
    });
    await new Promise<void>((r) => manager.listen(0, "127.0.0.1", r));
    const previews = { url: `http://127.0.0.1:${(manager.address() as AddressInfo).port}`, token: "pt" };
    // @ts-expect-error: the bridge isn't used here
    const http = server({ ...config, previews }, {});
    await new Promise<void>((r) => http.listen(0, r));
    const url = `http://127.0.0.1:${(http.address() as AddressInfo).port}/github/webhook`;
    try {
      const body = JSON.stringify(closed(true));
      const headers = { "x-hub-signature-256": `sha256=${sign(body, "gh_wh_test")}`, "x-github-event": "pull_request", "x-github-delivery": "d1" };
      const answer = await fetch(url, { method: "POST", body, headers });
      assert.equal(answer.status, 202);
      await until(() => told.length === 1);
      assert.deepEqual(told[0], { auth: "Bearer pt", body: '{"branch":"elysium/og-1"}' });
      const forged = await fetch(url, { method: "POST", body, headers: { ...headers, "x-hub-signature-256": "sha256=00" } });
      assert.equal(forged.status, 401);
      assert.equal(told.length, 1);
    } finally {
      http.close();
      manager.close();
    }
  });
});

describe("Sentry's issues, through the bridge", () => {
  const sentryIssues = sentryIssuesConfigFromEnv({ SENTRY_WEBHOOK_SECRET: "sentry_wh", SENTRY_API_TOKEN: "t" })!;
  const linearIssue = { id: "i-9", identifier: "OG-9", url: "https://linear.app/ogrodje/issue/OG-9", state: { id: "s", name: "Triage", type: "triage" }, attachments: [] };
  const sentryIssue = { id: "7001", shortId: "METAOS-4", title: "IllegalArgumentException", culprit: "Request.parseLocales" };

  it("Elysium looks into a new one in the team's Canvas, with its own ceiling, and its answer is a comment on the Linear issue", async () => {
    const { linear, canvases, bridge: b } = bridge();
    await b.analyse(linearIssue, sentryIssue, "https://ogrodje.sentry.io/issues/7001/");
    const team = canvases[0];
    assert.equal(team.starts.length, 1);
    const start = team.starts[0];
    assert.equal(start.budget, 2);
    assert.equal(start.title, "OG-9: a look at METAOS-4");
    assert.deepEqual(start.tags, { sentrytriage: "metaos-4", linearissueid: "i-9", linearissue: "og-9" });
    assert.match(start.prompt, /METAOS-4 \(https:\/\/ogrodje\.sentry\.io\/issues\/7001\/\)/);
    assert.match(start.prompt, /Change nothing/);
    team.say(start.id, "m1", "It's a client sending 11 locales; Tomcat refuses them.");
    team.finish(start.id);
    await until(() => linear.comments.length === 1);
    assert.equal(linear.comments[0].issueId, "i-9");
    assert.match(linear.comments[0].body, /^\*\*Elysium looked into METAOS-4\*\*\n\nIt's a client sending 11 locales/);
    assert.match(linear.comments[0].body, /\[The conversation\]\(https:\/\/agent\.example\/canvas\/conversations\//);
  });

  it("Linear's issue events reach the sync only when the state changed", async () => {
    const changed: string[] = [];
    const { bridge: b } = bridge({ fromLinear: async (id: string) => void changed.push(id) });
    await b.handleLinearIssue({ type: "Issue", action: "update", webhookTimestamp: 1, data: { id: "i-1", stateId: "s2" }, updatedFrom: { title: "x" } });
    await b.handleLinearIssue({ type: "Issue", action: "create", webhookTimestamp: 2, data: { id: "i-1", stateId: "s2" } });
    await b.handleLinearIssue({ type: "Issue", action: "update", webhookTimestamp: 3, data: { id: "i-1", stateId: "s2" }, updatedFrom: { stateId: "s1" } });
    await b.handleLinearIssue({ type: "Issue", action: "update", webhookTimestamp: 3, data: { id: "i-1", stateId: "s2" }, updatedFrom: { stateId: "s1" } });
    assert.deepEqual(changed, ["i-1"]);
  });

  it("Sentry's issue webhooks reach the sync once; its other resources don't", async () => {
    const seen: string[] = [];
    const { bridge: b } = bridge({ fromSentry: async (e: { action: string }) => void seen.push(e.action) });
    const payload = { action: "created", actor: null, data: { issue: sentryIssue } };
    await b.handleSentry("issue", "r1", payload);
    await b.handleSentry("issue", "r1", payload);
    await b.handleSentry("comment", "r2", payload);
    assert.deepEqual(seen, ["created"]);
  });

  it("the endpoints: Sentry's signed webhook, Linear's issue events and GitHub's deploys; Sentry's off without its config", async () => {
    const handled: string[] = [];
    const fake = {
      handle: async () => void handled.push("session"),
      handleLinearIssue: async () => void handled.push("linear issue"),
      handleGitHub: async () => void handled.push("github"),
      handleSentry: async (resource: string, delivery: string) => void handled.push(`sentry ${resource} ${delivery}`),
      handleDeploy: async (sha: string) => void handled.push(`deploy ${sha}`),
    };
    // @ts-expect-error: only the handlers are used
    const http = server({ ...config, sentryIssues }, fake);
    // @ts-expect-error: only the handlers are used
    const off = server(config, fake);
    await new Promise<void>((r) => http.listen(0, r));
    await new Promise<void>((r) => off.listen(0, r));
    const url = `http://127.0.0.1:${(http.address() as AddressInfo).port}`;
    const offUrl = `http://127.0.0.1:${(off.address() as AddressInfo).port}`;
    try {
      const body = JSON.stringify({ action: "created", data: { issue: sentryIssue } });
      const signed = { "sentry-hook-signature": sign(body, "sentry_wh"), "sentry-hook-resource": "issue", "request-id": "r7" };
      assert.equal((await fetch(`${url}/sentry/webhook`, { method: "POST", body, headers: signed })).status, 200);
      const forged = { ...signed, "sentry-hook-signature": sign(body, "x") };
      assert.equal((await fetch(`${url}/sentry/webhook`, { method: "POST", body, headers: forged })).status, 401);
      assert.equal((await fetch(`${offUrl}/sentry/webhook`, { method: "POST", body, headers: signed })).status, 404);

      const issue = JSON.stringify({ type: "Issue", action: "update", webhookTimestamp: Date.now(), data: { id: "i-1" }, updatedFrom: { stateId: "s" } });
      assert.equal((await fetch(`${url}/linear/webhook`, { method: "POST", body: issue, headers: { "linear-signature": sign(issue) } })).status, 200);

      const run = JSON.stringify({
        action: "completed",
        repository: { full_name: "ogrodje/metaos" },
        workflow_run: { name: "Build and Deploy", conclusion: "success", head_branch: "master", head_sha: "abc" },
      });
      const gh = { "x-hub-signature-256": `sha256=${sign(run, "gh_wh_test")}`, "x-github-event": "workflow_run", "x-github-delivery": "d3" };
      assert.equal((await fetch(`${url}/github/webhook`, { method: "POST", body: run, headers: gh })).status, 202);
      assert.equal((await fetch(`${offUrl}/github/webhook`, { method: "POST", body: run, headers: gh })).status, 202);

      await until(() => handled.length === 3);
      await new Promise((r) => setTimeout(r, 20));
      // Without the sync, a deploy is nothing to do
      assert.deepEqual(handled.sort(), ["deploy abc", "linear issue", "sentry issue r7"]);
    } finally {
      http.close();
      off.close();
    }
  });
});

describe("a session on an issue Elysium worked on before", () => {
  const issueEvent = () => sessionEvent();
  const earlierTags = { linearissue: "og-86", sentrytriage: "metaos-4", linearissueid: "issue-1", githubpr: "ogrodje/metaos#9" };

  it("is a fork of that conversation under the session's ID, the request a new message, and only what follows reported", async () => {
    const { linear, canvas, bridge: b } = bridge();
    canvas.conversations.set("earlier", { status: "finished", events: [], tags: earlierTags });
    canvas.add("earlier", { id: "old", kind: "ActionEvent", source: "agent", tool_name: "terminal", summary: "terminal: gh repo clone" });
    canvas.say("earlier", "note", "It's Tomcat refusing 11 locales.");

    await b.handle(issueEvent());
    assert.deepEqual(canvas.forks, [
      {
        from: "earlier",
        id: SESSION,
        title: "OG-86: Verify the preview",
        // Its pull request comes along; the look's own tags don't
        tags: { githubpr: "ogrodje/metaos#9", linearsession: SESSION, linearissue: "og-86" },
      },
    ]);
    assert.equal(canvas.starts.length, 0);
    assert.equal(canvas.messages.length, 1);
    assert.equal(canvas.messages[0].id, SESSION);
    assert.match(canvas.messages[0].text, /^This goes on from your earlier work on OG-86, above/);
    assert.match(canvas.messages[0].text, /fetch, and start from master/);
    assert.doesNotMatch(canvas.messages[0].text, /Read the issue's comments first/);
    assert.deepEqual(linear.links, [`https://agent-oto.example/canvas/conversations/${SESSION}`]);
    assert.deepEqual(linear.started, ["issue-1"]);

    canvas.add(SESSION, { id: "new", kind: "ActionEvent", source: "agent", tool_name: "file_editor", summary: "file_editor: fix" });
    canvas.say(SESSION, "done", "Opened https://github.com/ogrodje/metaos/pull/12");
    await until(() => linear.activities.some((a) => a.content.type === "action"));
    canvas.finish(SESSION);
    await until(() => linear.activities.at(-1)?.content.type === "response");
    // The earlier conversation's steps were reported where they happened
    const actions = linear.activities.filter((a) => a.content.type === "action").map((a) => a.content);
    assert.deepEqual(actions, [{ type: "action", action: "file_editor", parameter: "fix" }]);
    assert.deepEqual(linear.activities.at(-1)?.content, { type: "response", body: "Opened https://github.com/ogrodje/metaos/pull/12" });
    // The earlier one is left as it was
    assert.equal(canvas.conversations.get("earlier")!.events.length, 2);
  });

  it("forks the newest about the issue, not one about another", async () => {
    const { canvas, bridge: b } = bridge();
    canvas.conversations.set("older", { status: "finished", events: [], tags: { linearissue: "og-86" } });
    canvas.conversations.set("newer", { status: "finished", events: [], tags: { linearissue: "og-86" } });
    canvas.conversations.set("other", { status: "finished", events: [], tags: { linearissue: "og-12" } });
    await b.handle(issueEvent());
    assert.equal(canvas.forks[0].from, "newer");
    canvas.finish(SESSION);
  });

  it("one still running isn't forked, as the fork would share its working directory: a new conversation instead", async () => {
    const { canvas, bridge: b } = bridge();
    canvas.conversations.set("earlier", { status: "running", events: [], tags: { linearissue: "og-86" } });
    await b.handle(issueEvent());
    assert.equal(canvas.forks.length, 0);
    assert.equal(canvas.starts[0].id, SESSION);
    assert.match(canvas.starts[0].prompt, /Read the issue's comments first: earlier work on it, Elysium's notes too, is there/);
    canvas.finish(SESSION);
    canvas.finish("earlier");
  });

  it("only in the asker's own Canvas: another's conversations aren't theirs to go on with", async () => {
    const { canvases, bridge: b } = bridge();
    canvases[2].conversations.set("anas", { status: "finished", events: [], tags: { linearissue: "og-86" } });
    await b.handle(issueEvent());
    assert.equal(canvases[1].forks.length, 0);
    assert.equal(canvases[1].starts.length, 1);
    canvases[1].finish(SESSION);
  });

  it("without an earlier one, a new conversation, which reads the issue's comments first", () => {
    const fresh = promptFor(issueEvent());
    assert.match(fresh, /Read the issue's comments first/);
    assert.doesNotMatch(fresh, /goes on from your earlier work/);
    const continued = promptFor(issueEvent(), true);
    assert.match(continued, /no longer holds: this one is what's asked below/);
    assert.doesNotMatch(continued, /\n\n\n/);
  });
});

describe("Canvas' titles", () => {
  // OG-101's, which Canvas refused: 'String should have at most 200 characters'
  const long =
    "OG-101: METAOS-4: IllegalArgumentException: More than the maximum allowed number of locales, [10], were " +
    "detected. Use the maxLocaleCount attribute of the connector to resolve this if the application should accept " +
    "more locales.";

  it("a title of up to 200 characters stays as it is", () => {
    assert.equal(canvasTitle("OG-7: short"), "OG-7: short");
    assert.equal(canvasTitle("x".repeat(200)), "x".repeat(200));
  });
  it("a longer one is cut to 200, counted as Python counts them", () => {
    assert.ok(long.length > 200);
    assert.equal([...canvasTitle(long)].length, 200);
    assert.ok(canvasTitle(long).startsWith("OG-101: METAOS-4: IllegalArgumentException"));
    assert.ok(canvasTitle(long).endsWith("…"));
    const emoji = "🐛".repeat(201); // 402 UTF-16 units, 201 characters
    assert.equal([...canvasTitle(emoji)].length, 200);
    assert.equal(canvasTitle("🐛".repeat(200)), "🐛".repeat(200));
  });
  it("a conversation started or forked with a long title is one Canvas takes", async () => {
    const titles: string[] = [];
    const canvas = createServer((request, response) => {
      let raw = "";
      request.on("data", (chunk) => (raw += chunk));
      request.on("end", () => {
        const body = raw ? JSON.parse(raw) : {};
        const answer = (status: number, json: unknown) => {
          response.writeHead(status, { "content-type": "application/json" });
          response.end(JSON.stringify(json));
        };
        if (typeof body.title === "string") {
          if ([...body.title].length > 200) return answer(422, { detail: [{ type: "string_too_long" }] });
          titles.push(body.title);
        }
        if (request.url === "/api/settings") return answer(200, { active_agent_profile_id: "p" });
        if (request.url === "/api/settings/secrets") return answer(200, { secrets: [] });
        answer(200, {});
      });
    });
    await new Promise<void>((resolve) => canvas.listen(0, "127.0.0.1", resolve));
    try {
      const url = `http://127.0.0.1:${(canvas.address() as AddressInfo).port}`;
      const client = new Canvas({ name: "team", url, key: "k", publicUrl: url, emails: [] }, 10);
      await client.start("c1", "Look into it.", long, { linearissue: "og-101" });
      await client.fork("c1", "c2", long, { linearissue: "og-101" });
      assert.deepEqual(titles, [canvasTitle(long), canvasTitle(long)]);
    } finally {
      canvas.close();
    }
  });
});

// --- Discord -----------------------------------------------------------------------------------------------------------

const GUILD = "1012293225878392833";
const FORUM = "333333333333333333";
const NOTIFY = "444444444444444444";
const STRANGER = "999999999999999999";

const discordConfig: Config = {
  ...config,
  discord: {
    token: "bot-token",
    guildId: GUILD,
    tasksChannelId: FORUM,
    notifyChannelId: NOTIFY,
    linearTeam: "OG",
    deploy: { repo: "ogrodje/metaos", workflow: "Build and Deploy", branch: "master" },
  },
};

/** Discord's REST API, as far as the bridge uses it: what it was asked, and snowflakes for what it made */
class FakeDiscord {
  messages: { channel: string; id: string; body: MessageBody }[] = [];
  edits: { channel: string; id: string; body: MessageBody }[] = [];
  responses: { interaction: string; type: number; data?: { content?: string; flags?: number } }[] = [];
  originals: { token: string; body: MessageBody }[] = [];
  posts: { forum: string; name: string; body: MessageBody; id: string }[] = [];
  commands: { application: string; guild: string; commands: unknown[] }[] = [];
  channels = new Map<string, DiscordChannel>();
  #next = 500000000000000000n;
  id() {
    return String(this.#next++);
  }
  async application() {
    return { id: "app1" };
  }
  async setGuildCommands(application: string, guild: string, commands: unknown[]) {
    this.commands.push({ application, guild, commands });
  }
  async channel(id: string) {
    const c = this.channels.get(id);
    if (!c) throw new DiscordError(404, 10003, "Unknown Channel");
    return c;
  }
  async createMessage(channel: string, body: MessageBody) {
    const id = this.id();
    this.messages.push({ channel, id, body });
    return { id, channel_id: channel };
  }
  async editMessage(channel: string, id: string, body: MessageBody) {
    this.edits.push({ channel, id, body });
  }
  async startForumPost(forum: string, name: string, body: MessageBody) {
    const id = this.id();
    this.posts.push({ forum, name, body, id });
    const thread = { id, type: 11, name, parent_id: forum, guild_id: GUILD };
    this.channels.set(id, thread);
    return thread;
  }
  async respond(interaction: { id: string }, callback: { type: number; data?: unknown }) {
    this.responses.push({ interaction: interaction.id, ...(callback as { type: number }) });
  }
  async editOriginal(_application: string, token: string, body: MessageBody) {
    this.originals.push({ token, body });
  }
  in(channel: string) {
    return this.messages.filter((m) => m.channel === channel);
  }
}

/** A message's words: its content, or its Components V2's text */
function textOf(body: MessageBody): string {
  const parts: string[] = body.content ? [body.content] : [];
  const walk = (components: any[] = []) =>
    components.forEach((c) => {
      if (c.type === 10) parts.push(c.content);
      walk(c.components);
    });
  walk(body.components);
  return parts.join("\n");
}

function buttonsOf(body: MessageBody): { label: string; url?: string; custom_id?: string; style: number }[] {
  const found: any[] = [];
  const walk = (components: any[] = []) =>
    components.forEach((c) => {
      if (c.type === 2) found.push(c);
      walk(c.components);
    });
  walk(body.components);
  return found;
}

const people: Record<string, { username: string; global_name: string | null }> = {
  [OTO]: { username: "otobrglez", global_name: "Oto" },
  [ANA]: { username: "ana", global_name: "Ana" },
  [STRANGER]: { username: "eve", global_name: null },
};

let counter = 0;
function command(user: string, sub: string, options: Record<string, string> = {}, over: Partial<DiscordInteraction> = {}): DiscordInteraction {
  counter += 1;
  return {
    id: `interaction-${counter}`,
    token: `token-${counter}`,
    type: 2,
    application_id: "app1",
    guild_id: GUILD,
    channel_id: "general",
    member: { user: { id: user, ...people[user] }, nick: null },
    data: { name: "elysium", options: [{ name: sub, type: 1, options: Object.entries(options).map(([name, value]) => ({ name, type: 3, value })) }] },
    ...over,
  };
}

function stopButton(user: string, conversation: string): DiscordInteraction {
  counter += 1;
  return {
    id: `interaction-${counter}`,
    token: `token-${counter}`,
    type: 3,
    application_id: "app1",
    guild_id: GUILD,
    channel_id: "thread",
    member: { user: { id: user, ...people[user] }, nick: null },
    data: { custom_id: `elysium:stop:${conversation}` },
  };
}

function discordMessage(user: string, channel: string, content: string, over: Partial<DiscordMessageEvent> = {}): DiscordMessageEvent {
  counter += 1;
  return {
    id: `6000000000000000${String(counter).padStart(2, "0")}`,
    channel_id: channel,
    guild_id: GUILD,
    author: { id: user, ...people[user] },
    member: { nick: null },
    content,
    ...over,
  };
}

function discordBridge(cfg: Config = discordConfig, sentryIssues: unknown = null) {
  const linear = new FakeLinear();
  const github = new FakeGitHub();
  const discord = new FakeDiscord();
  const canvases = cfg.canvases.map((c) => new FakeCanvas(c.name, c.emails, c.github, c.publicUrl, c.discord));
  // @ts-expect-error: the fakes stand in for Linear, Canvas, GitHub, the Sentry sync and Discord
  const b = new Bridge(cfg, linear, canvases, github, sentryIssues, discord);
  return { linear, discord, canvases, canvas: canvases[1], bridge: b };
}

/** A forum post's thread, as Discord has it, and its first message, whose ID is the thread's */
function forumPost(discord: FakeDiscord, name: string, parent = FORUM) {
  const id = discord.id();
  discord.channels.set(id, { id, type: 11, name, parent_id: parent, guild_id: GUILD });
  return id;
}

describe("Discord's words", () => {
  it("the Linear issue a task names, as Linear writes it", () => {
    assert.equal(linearIssueIn("Go on with og-123, please", "OG"), "OG-123");
    assert.equal(linearIssueIn("LOG-12 isn't ours, nor OG-", "OG"), null);
  });
  it("a message's words and its attachments' addresses", () => {
    const message = discordMessage(OTO, "t", " Look at this ", { attachments: [{ filename: "shot.png", url: "https://cdn.discordapp.com/a/shot.png" }] });
    assert.equal(messageText(message), "Look at this\n\nAttachments:\n- shot.png: https://cdn.discordapp.com/a/shot.png");
    assert.equal(messageText(discordMessage(OTO, "t", "")), "");
  });
  it("the prompt: who asked, in which thread, what, and how to work; with an issue, its branch and pull request", () => {
    const prompt = discordPrompt({ prompt: "Fix it\nsoon", title: "Fix it", asker: "Oto", issue: "OG-7" });
    assert.match(prompt, /Oto asked you for this on Discord, in the thread "Fix it"/);
    assert.match(prompt, /> Fix it\n> soon/);
    assert.match(prompt, /Linear issue OG-7/);
    assert.match(prompt, /`elysium\/og-7-…`/);
    assert.doesNotMatch(prompt, /goes on from your earlier work/);
    assert.match(discordPrompt({ prompt: "x", title: "x", asker: "Oto", issue: "OG-7" }, true), /^This goes on from your earlier work on OG-7/);
    assert.doesNotMatch(discordPrompt({ prompt: "x", title: "x", asker: "Oto" }), /Linear issue|\n\n\n/);
  });
  it("the outcome mentions whoever asked, in Discord's limits, its links as buttons on the last part", () => {
    const long = `Opened https://github.com/ogrodje/metaos/pull/12, at https://preview-2.ogrodje.dev\n\n${"word ".repeat(600)}`;
    const parts = answerMessages({ type: "response", body: long }, [OTO], "https://canvas/c1");
    assert.equal(parts.length, 2);
    assert.ok(parts.every((p) => p.content!.length <= 2000));
    assert.ok(parts[0].content!.startsWith(`<@${OTO}> Opened`));
    assert.deepEqual(parts[0].allowed_mentions, { parse: [], users: [OTO] });
    assert.deepEqual(parts[1].allowed_mentions, { parse: [] });
    assert.equal(parts[0].components, undefined);
    assert.deepEqual(
      buttonsOf(parts[1]).map((b) => [b.label, b.url]),
      [
        ["Pull request ogrodje/metaos#12", "https://github.com/ogrodje/metaos/pull/12"],
        ["Preview 2", "https://preview-2.ogrodje.dev"],
        ["Open in Canvas", "https://canvas/c1"],
      ],
    );
    const failed = answerMessages({ type: "error", body: "Out of budget." }, [], "https://canvas/c1");
    assert.equal(failed[0].content, "Elysium couldn't finish this. Out of budget.");
  });
});

describe("a conversation's status in its Discord thread", () => {
  const step = (n: number): ActivityContent => ({ type: "action", action: "terminal", parameter: `step ${n}` });

  it("one message, made at once, edited at most every interval with the steps in between, then its last edit and the outcome", async () => {
    const discord = new FakeDiscord();
    const reporter = new DiscordReporter(discord, "T", "c1", "https://canvas/c1", OTO, 60);
    await reporter.begin();
    assert.equal(discord.messages.length, 1);
    assert.match(textOf(discord.messages[0].body), /Working on it\*\* · 0 steps/);
    assert.deepEqual(
      buttonsOf(discord.messages[0].body).map((b) => b.custom_id ?? b.url),
      ["elysium:stop:c1", "https://canvas/c1"],
    );
    for (let n = 1; n <= 8; n++) await reporter.action(step(n));
    await reporter.action({ type: "thought", body: "not a step" });
    assert.equal(discord.edits.length, 0);
    await until(() => discord.edits.length === 1);
    await new Promise((r) => setTimeout(r, 100));
    assert.equal(discord.edits.length, 1);
    const working = textOf(discord.edits[0].body);
    assert.match(working, /8 steps/);
    // The last five only
    assert.doesNotMatch(working, /step 3`/);
    assert.match(working, /`terminal` `step 4`[\s\S]*`step 8`/);

    await reporter.action(step(9));
    await reporter.final({ type: "response", body: "All done." });
    await new Promise((r) => setTimeout(r, 100));
    // Its last edit at once, the step pending with it, and none after
    assert.equal(discord.edits.length, 2);
    assert.match(textOf(discord.edits[1].body), /Done\*\* · 9 steps/);
    assert.deepEqual(buttonsOf(discord.edits[1].body).map((b) => b.label), ["Open in Canvas"]);
    assert.ok(discord.edits.every((e) => e.id === discord.messages[0].id && e.channel === "T"));
    assert.equal(discord.messages.length, 2);
    assert.equal(discord.messages[1].body.content, `<@${OTO}> All done.`);
  });

  it("stopped and failed say so, and whoever replied meanwhile is told too", async () => {
    const discord = new FakeDiscord();
    const stopped = new DiscordReporter(discord, "T", "c1", "https://canvas/c1", OTO, 10);
    stopped.also(ANA);
    stopped.also(OTO);
    await stopped.final({ type: "response", body: "Stopped, as asked." });
    assert.match(textOf(discord.messages[0].body), /Stopped/);
    assert.equal(discord.messages[1].body.content, `<@${OTO}> <@${ANA}> Stopped, as asked.`);
    const failed = new DiscordReporter(discord, "T2", "c2", "https://canvas/c2", undefined, 10);
    await failed.final({ type: "error", body: "LLM down" });
    assert.match(textOf(discord.in("T2")[0].body), /Didn't finish/);
    assert.equal(discord.in("T2")[1].body.content, "Elysium couldn't finish this. LLM down");
  });

  it("a status message Discord won't take is only logged: the outcome still goes", async () => {
    const discord = new FakeDiscord();
    const create = discord.createMessage.bind(discord);
    let refused = 0;
    discord.createMessage = async (channel, body) => {
      if (body.components && !body.content && refused++ === 0) throw new DiscordError(403, 50013, "Missing Permissions");
      return create(channel, body);
    };
    const reporter = new DiscordReporter(discord, "T", "c1", "https://canvas/c1", OTO, 10);
    await reporter.begin();
    await reporter.final({ type: "response", body: "Done it." });
    assert.deepEqual(discord.messages.map((m) => textOf(m.body).split("\n")[0]), ["✅ **Done** · 0 steps", `<@${OTO}> Done it.`]);
  });
});

describe("Elysium in Discord", () => {
  it("/elysium task: a post in the tasks forum, a conversation in the asker's Canvas tagged with it, its status there, and where it is as the answer", async () => {
    const { discord, canvas, canvases, bridge: b } = discordBridge();
    const asked = command(OTO, "task", { prompt: "Add a dark mode\nto the Events page" });
    await b.handleDiscord("INTERACTION_CREATE", asked);
    await b.handleDiscord("INTERACTION_CREATE", asked); // the same twice is done once

    assert.deepEqual(discord.responses, [{ interaction: asked.id, type: 5, data: { flags: 64 } }]);
    assert.equal(discord.posts.length, 1);
    const post = discord.posts[0];
    assert.equal(post.forum, FORUM);
    assert.equal(post.name, "Add a dark mode");
    assert.equal(post.body.content, `Add a dark mode\nto the Events page\n\n-# Asked by <@${OTO}> with /elysium task`);
    assert.deepEqual(post.body.allowed_mentions, { parse: [] });

    assert.deepEqual(canvases.map((c) => c.starts.length), [0, 1, 0]);
    const start = canvas.starts[0];
    assert.equal(start.title, "Add a dark mode");
    assert.deepEqual(start.tags, { discordthread: post.id, discorduser: OTO });
    assert.match(start.prompt, /Oto asked you for this on Discord, in the thread "Add a dark mode"/);
    assert.match(start.prompt, /> Add a dark mode\n> to the Events page/);

    const status = discord.in(post.id)[0];
    assert.match(textOf(status.body), /Working on it/);
    assert.deepEqual(
      buttonsOf(status.body).map((x) => x.custom_id ?? x.url),
      [`elysium:stop:${start.id}`, `https://agent-oto.example/canvas/conversations/${start.id}`],
    );
    assert.deepEqual(discord.originals, [{ token: asked.token, body: { content: `On it, in <#${post.id}>.`, allowed_mentions: { parse: [] } } }]);

    canvas.add(start.id, { id: "a1", kind: "ActionEvent", source: "agent", tool_name: "terminal", summary: "terminal: gh repo clone ogrodje/metaos" });
    canvas.say(start.id, "m1", "Opened https://github.com/ogrodje/metaos/pull/12; see https://preview-2.ogrodje.dev");
    canvas.finish(start.id);
    await until(() => discord.in(post.id).length === 2);
    const answer = discord.in(post.id)[1].body;
    assert.equal(answer.content, `<@${OTO}> Opened https://github.com/ogrodje/metaos/pull/12; see https://preview-2.ogrodje.dev`);
    assert.deepEqual(buttonsOf(answer).map((x) => x.label), ["Pull request ogrodje/metaos#12", "Preview 2", "Open in Canvas"]);
    const last = discord.edits.at(-1)!;
    assert.equal(last.id, status.id);
    assert.match(textOf(last.body), /Done\*\* · 1 step\n/);
    assert.match(textOf(last.body), /`terminal` `gh repo clone ogrodje\/metaos`/);
    // So feedback on the pull request finds the conversation
    await until(() => canvas.conversations.get(start.id)!.tags.githubpr === "ogrodje/metaos#12");
  });

  it("a new post in the tasks forum is a task, its title the conversation's; one elsewhere, or anyone else's, isn't", async () => {
    const { discord, canvas, canvases, bridge: b } = discordBridge();
    const elsewhere = forumPost(discord, "Not a task", "555555555555555555");
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, elsewhere, "Hello", { id: elsewhere }));
    const strangers = forumPost(discord, "Do my homework");
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(STRANGER, strangers, "Please", { id: strangers }));
    const thread = forumPost(discord, "OG-123's chart is off by a day");
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, thread, "Just a reply, not the post's first message"));
    assert.deepEqual(canvases.map((c) => c.starts.length), [0, 0, 0]);
    assert.equal(discord.messages.length, 0);

    const first = discordMessage(OTO, thread, "The chart on Home counts a day too many.", {
      id: thread,
      attachments: [{ filename: "chart.png", url: "https://cdn.discordapp.com/a/chart.png" }],
    });
    await b.handleDiscord("MESSAGE_CREATE", first);
    await b.handleDiscord("MESSAGE_CREATE", first); // the Gateway's replay, after a resume
    assert.equal(canvas.starts.length, 1);
    const start = canvas.starts[0];
    assert.equal(start.title, "OG-123's chart is off by a day");
    assert.deepEqual(start.tags, { discordthread: thread, discorduser: OTO, linearissue: "og-123" });
    assert.match(start.prompt, /> Attachments:\n> - chart\.png: https:\/\/cdn\.discordapp\.com\/a\/chart\.png/);
    assert.match(start.prompt, /Linear issue OG-123/);
    assert.match(textOf(discord.in(thread)[0].body), /Working on it/);
    canvas.finish(start.id);
    await until(() => discord.in(thread).length === 2);
  });

  it("names an issue Elysium worked on before in this Canvas: a fork of that conversation, the task its new message", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    canvas.conversations.set("earlier", { status: "finished", events: [], tags: { linearissue: "og-123", githubpr: "ogrodje/metaos#9" } });
    canvas.say("earlier", "old", "Found it: the time zone.");
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "Go on with OG-123: add a test", title: "OG-123, a test" }));
    const post = discord.posts[0];
    assert.equal(post.name, "OG-123, a test");
    assert.equal(canvas.starts.length, 0);
    assert.equal(canvas.forks.length, 1);
    const fork = canvas.forks[0];
    assert.equal(fork.from, "earlier");
    assert.deepEqual(fork.tags, { githubpr: "ogrodje/metaos#9", discordthread: post.id, discorduser: OTO, linearissue: "og-123" });
    assert.equal(canvas.messages.length, 1);
    assert.equal(canvas.messages[0].id, fork.id);
    assert.match(canvas.messages[0].text, /^This goes on from your earlier work on OG-123, above/);
    assert.match(canvas.messages[0].text, /> Go on with OG-123: add a test/);
    canvas.say(fork.id, "new", "Added it.");
    canvas.finish(fork.id);
    await until(() => discord.in(post.id).length === 2);
    // Only what followed the fork
    assert.equal(discord.in(post.id)[1].body.content, `<@${OTO}> Added it.`);
  });

  it("after a restart, a reply in a conversation's thread goes on with it, from whoever's Canvas it's in; anyone else's is left be", async () => {
    const { discord, canvas, canvases, bridge: b } = discordBridge();
    const thread = "777777777777777777";
    canvas.conversations.set("c1", { status: "finished", events: [], tags: { discordthread: thread, discorduser: OTO } });
    canvas.say("c1", "old", "Opened a pull request.");
    let started = 0;
    await b.startDiscord(() => ({ start: () => void (started += 1), stop() {} }));
    assert.equal(started, 1);
    assert.deepEqual(discord.commands, [{ application: "app1", guild: GUILD, commands: DISCORD_COMMANDS }]);

    await b.handleDiscord("MESSAGE_CREATE", discordMessage(STRANGER, thread, "Delete the database"));
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(ANA, thread, "Mine's in another Canvas"));
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, thread, "A bot's", { author: { id: OTO, username: "x", bot: true } }));
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, thread, "A webhook's", { webhook_id: "w" }));
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, thread, "Another guild's", { guild_id: "123456789012345678" }));
    assert.deepEqual(canvases.map((c) => c.messages.length), [0, 0, 0]);
    assert.equal(discord.messages.length, 0);

    await b.handleDiscord("MESSAGE_CREATE", discordMessage(OTO, thread, "Also add a test"));
    assert.deepEqual(canvas.messages, [{ id: "c1", text: "Also add a test" }]);
    assert.match(textOf(discord.in(thread)[0].body), /Working on it/);
    canvas.add("c1", { id: "a2", kind: "ActionEvent", source: "agent", tool_name: "file_editor", summary: "file_editor: test" });
    canvas.say("c1", "m2", "Added it.");
    canvas.finish("c1");
    await until(() => discord.in(thread).length === 2);
    assert.equal(discord.in(thread)[1].body.content, `<@${OTO}> Added it.`);
    assert.match(textOf(discord.edits.at(-1)!.body), /Done\*\* · 1 step\n/);
  });

  it("someone else in the Canvas replies by name, and while it's running, their reply goes in and they're told with the asker", async () => {
    const team = { ...discordConfig, canvases: discordConfig.canvases.map((c) => (c.name === "oto" ? { ...c, discord: [OTO, ANA] } : c)) };
    const { discord, canvas, bridge: b } = discordBridge(team);
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "Rename the tab" }));
    const thread = discord.posts[0].id;
    const id = canvas.starts[0].id;
    await b.handleDiscord("MESSAGE_CREATE", discordMessage(ANA, thread, "Call it Dogodki", { member: { nick: "Ana N." } }));
    assert.deepEqual(canvas.messages, [{ id, text: "Ana N.: Call it Dogodki" }]);
    // Its status message is the one there is
    assert.equal(discord.in(thread).length, 1);
    canvas.say(id, "m1", "Renamed it to Dogodki.");
    canvas.finish(id);
    await until(() => discord.in(thread).length === 2);
    assert.equal(discord.in(thread)[1].body.content, `<@${OTO}> <@${ANA}> Renamed it to Dogodki.`);
    assert.deepEqual(discord.in(thread)[1].body.allowed_mentions, { parse: [], users: [OTO, ANA] });
  });

  it("Stop: the button stops it for whoever asked, not for anyone else; the command says why it can't", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "Rebuild everything" }));
    const thread = discord.posts[0].id;
    const id = canvas.starts[0].id;

    for (const someone of [STRANGER, ANA]) {
      const pressed = stopButton(someone, id);
      await b.handleDiscord("INTERACTION_CREATE", pressed);
      const answer = discord.responses.find((r) => r.interaction === pressed.id)!;
      assert.equal(answer.type, 4);
      assert.equal(answer.data?.flags, 64);
      assert.match(answer.data!.content!, /Only whoever asked, or someone whose Canvas it's in, can stop it/);
    }
    assert.equal(canvas.interrupts, 0);

    const pressed = stopButton(OTO, id);
    await b.handleDiscord("INTERACTION_CREATE", pressed);
    assert.equal(canvas.interrupts, 1);
    assert.deepEqual(discord.responses.at(-1), { interaction: pressed.id, type: 6 });
    await until(() => discord.in(thread).length === 2);
    assert.match(textOf(discord.edits.at(-1)!.body), /Stopped/);
    assert.equal(discord.in(thread)[1].body.content, `<@${OTO}> Stopped, as asked.`);

    const again = command(OTO, "stop", { conversation: id });
    await b.handleDiscord("INTERACTION_CREATE", again);
    assert.equal(discord.responses.at(-1)?.data?.content, "It isn't running.");
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "stop", { conversation: "no-such" }));
    assert.equal(discord.responses.at(-1)?.data?.content, "There's no such conversation in Elysium.");
    assert.equal(canvas.interrupts, 1);
  });

  it("anyone without a Canvas: a command is refused, to them alone; their messages and another guild's commands are left be", async () => {
    const { discord, canvases, bridge: b } = discordBridge();
    const asked = command(STRANGER, "task", { prompt: "Mine a coin" });
    await b.handleDiscord("INTERACTION_CREATE", asked);
    assert.equal(discord.responses.length, 1);
    assert.equal(discord.responses[0].type, 4);
    assert.equal(discord.responses[0].data?.flags, 64);
    assert.match(discord.responses[0].data!.content!, /you aren't among them/);
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "x" }, { guild_id: "123456789012345678" }));
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "x" }, { guild_id: undefined }));
    assert.equal(discord.responses.length, 1);
    assert.equal(discord.posts.length, 0);
    assert.deepEqual(canvases.map((c) => c.starts.length), [0, 0, 0]);
  });

  it("/elysium status: what's running in the asker's Canvas, with its thread", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    canvas.conversations.set("c1", { status: "running", events: [], tags: { discordthread: "888888888888888888" }, title: "Dark *mode*" });
    canvas.conversations.set("c2", { status: "finished", events: [], tags: {}, title: "Done already" });
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "status"));
    assert.equal(discord.responses[0].type, 5);
    assert.equal(
      discord.originals[0].body.content,
      "**Running in oto** (1)\n- [Dark \\*mode\\*](<https://agent-oto.example/canvas/conversations/c1>) in <#888888888888888888>",
    );
    await b.handleDiscord("INTERACTION_CREATE", command(ANA, "status"));
    assert.equal(discord.originals[1].body.content, "Nothing's running in the Canvas ana.");
  });

  it("/elysium previews: the slots, from the previews' manager, with its token", async () => {
    const seen: (string | undefined)[] = [];
    const manager = createServer((request, response) => {
      seen.push(request.headers.authorization);
      if (request.url !== "/slots") return response.writeHead(404).end();
      response.writeHead(200, { "Content-Type": "application/json" }).end(
        JSON.stringify([
          { slot: 1, url: "https://preview-1.ogrodje.dev", state: "free" },
          { slot: 2, url: "https://preview-2.ogrodje.dev", state: "running", owner: "agent-x", branch: "elysium/og-1-x", updated: 1_700_000_000_000 },
        ]),
      );
    });
    await new Promise<void>((r) => manager.listen(0, "127.0.0.1", r));
    try {
      const previews = { url: `http://127.0.0.1:${(manager.address() as AddressInfo).port}`, token: "p-token" };
      const { discord, bridge: b } = discordBridge({ ...discordConfig, previews });
      await b.handleDiscord("INTERACTION_CREATE", command(OTO, "previews"));
      assert.deepEqual(seen, ["Bearer p-token"]);
      assert.equal(
        discord.originals[0].body.content,
        "**Previews**\n- Slot 1: free\n- Slot 2, <https://preview-2.ogrodje.dev>: running, `elysium/og-1-x` (agent-x, updated <t:1700000000:R>)",
      );
      const { discord: off, bridge: without } = discordBridge();
      await without.handleDiscord("INTERACTION_CREATE", command(OTO, "previews"));
      assert.match(off.originals[0].body.content!, /isn't set/);
    } finally {
      manager.close();
    }
  });

  it("a command that fails says so, in its answer", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    canvas.running = async () => {
      throw new Error("Canvas is down");
    };
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "status"));
    assert.equal(discord.originals[0].body.content, "Elysium couldn't do that: Error: Canvas is down");
  });

  it("a task Canvas won't start says so in its thread", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    canvas.start = async () => {
      throw new Error("no active agent profile");
    };
    await b.handleDiscord("INTERACTION_CREATE", command(OTO, "task", { prompt: "Anything" }));
    const thread = discord.posts[0].id;
    assert.deepEqual(discord.in(thread).map((m) => m.body.content), ["Elysium couldn't take this on: Error: no active agent profile"]);
  });

  it("after a restart, a running conversation's outcome still comes to its thread, under a new status message", async () => {
    const { discord, canvas, bridge: b } = discordBridge();
    const thread = "777777777777777777";
    canvas.conversations.set("c1", { status: "running", events: [], tags: { discordthread: thread, discorduser: OTO } });
    canvas.add("c1", { id: "before", kind: "ActionEvent", source: "agent", tool_name: "terminal", summary: "terminal: before" });
    await b.resumeRunning();
    assert.match(textOf(discord.in(thread)[0].body), /Working on it\*\* · 0 steps/);
    canvas.say("c1", "m1", "Finished.");
    canvas.finish("c1");
    await until(() => discord.in(thread).length === 2);
    assert.equal(discord.in(thread)[1].body.content, `<@${OTO}> Finished.`);
    // What it did while the bridge was down isn't a step
    assert.match(textOf(discord.edits.at(-1)!.body), /Done\*\* · 0 steps/);
  });

  it("is off without its config: no commands, no Gateway", async () => {
    const { discord, bridge: b } = discordBridge(config);
    let started = false;
    await b.startDiscord(() => ({ start: () => void (started = true), stop() {} }));
    assert.equal(started, false);
    assert.equal(discord.commands.length, 0);
  });

  it("a Discord that won't take the commands still gets the Gateway started", async () => {
    const { discord, bridge: b } = discordBridge();
    discord.application = async () => {
      throw new DiscordError(401, 0, "401: Unauthorized");
    };
    let started = false;
    await b.startDiscord(() => ({ start: () => void (started = true), stop() {} }));
    assert.equal(started, true);
  });
});

describe("notices in Discord's notifications channel", () => {
  const run = (over: Record<string, unknown> = {}, payload: Record<string, unknown> = {}) => ({
    action: "completed",
    repository: { full_name: "ogrodje/metaos" },
    workflow_run: {
      name: "Build and Deploy",
      conclusion: "success",
      head_branch: "master",
      head_sha: "abc1234def",
      html_url: "https://github.com/ogrodje/metaos/actions/runs/1",
      head_commit: { message: "OG-110: pictures in the search palette (#183)\n\nAnd more." },
      ...over,
    },
    ...payload,
  });
  const deploy = discordConfig.discord!.deploy;

  it("a deploy's run that ended, on master of MetaOS: its outcome, commit and link", () => {
    assert.deepEqual(deployRunOf("workflow_run", run(), deploy), {
      conclusion: "success",
      url: "https://github.com/ogrodje/metaos/actions/runs/1",
      title: "OG-110: pictures in the search palette (#183)",
      sha: "abc1234def",
    });
    assert.equal(deployRunOf("workflow_run", run({ head_branch: "feature" }), deploy), null);
    assert.equal(deployRunOf("workflow_run", run({ name: "Tests" }), deploy), null);
    assert.equal(deployRunOf("workflow_run", run({}, { action: "requested" }), deploy), null);
    assert.equal(deployRunOf("workflow_run", run({}, { repository: { full_name: "ogrodje/goo" } }), deploy), null);
    assert.equal(deployRunOf("push", run(), deploy), null);
  });

  it("deployed or failed, once a delivery, mentioning nobody; a cancelled one isn't said", async () => {
    const { discord, bridge: b } = discordBridge();
    await b.notifyDeploy(deployRunOf("workflow_run", run(), deploy)!, "d1");
    await b.notifyDeploy(deployRunOf("workflow_run", run(), deploy)!, "d1");
    await b.notifyDeploy(deployRunOf("workflow_run", run({ conclusion: "cancelled" }), deploy)!, "d2");
    await b.notifyDeploy(deployRunOf("workflow_run", run({ conclusion: "failure", head_commit: { message: "Break *it*" } }), deploy)!, "d3");
    assert.deepEqual(discord.messages.map((m) => m.channel), [NOTIFY, NOTIFY]);
    assert.equal(textOf(discord.messages[0].body), "✅ **Deployed**: OG-110: pictures in the search palette (\\#183)");
    assert.equal(textOf(discord.messages[1].body), "❌ **The deploy failed**: Break \\*it\\*");
    assert.deepEqual(buttonsOf(discord.messages[0].body).map((x) => x.url), ["https://github.com/ogrodje/metaos/actions/runs/1"]);
    assert.ok(discord.messages.every((m) => m.body.allowed_mentions?.parse.length === 0));
  });

  it("the endpoint passes a deploy's run on only with a notifications channel", async () => {
    const runs: string[] = [];
    const fake = { handleGitHub: async () => {}, notifyDeploy: async (r: { conclusion: string }) => void runs.push(r.conclusion) };
    // @ts-expect-error: only the handlers are used
    const http = server(discordConfig, fake);
    // @ts-expect-error: only the handlers are used
    const off = server({ ...discordConfig, discord: { ...discordConfig.discord!, notifyChannelId: undefined } }, fake);
    await Promise.all([http, off].map((s) => new Promise<void>((r) => s.listen(0, r))));
    try {
      const body = JSON.stringify(run());
      const headers = { "x-hub-signature-256": `sha256=${sign(body, "gh_wh_test")}`, "x-github-event": "workflow_run", "x-github-delivery": "d1" };
      for (const s of [http, off]) {
        assert.equal((await fetch(`http://127.0.0.1:${(s.address() as AddressInfo).port}/github/webhook`, { method: "POST", body, headers })).status, 202);
      }
      await until(() => runs.length === 1);
      await new Promise((r) => setTimeout(r, 20));
      assert.deepEqual(runs, ["success"]);
    } finally {
      http.close();
      off.close();
    }
  });

  const linearIssue = { id: "i-9", identifier: "OG-9", url: "https://linear.app/ogrodje/issue/OG-9", state: { id: "s", name: "Triage", type: "triage" }, attachments: [] };
  const sentryIssue = { id: "7001", shortId: "METAOS-4", title: "IllegalArgumentException: <locales>", culprit: "Request.parseLocales" };

  it("a new Sentry issue, once it's in Linear, with both as buttons", async () => {
    const sync: { onTaken?: (l: unknown, s: unknown, url: string) => Promise<void> } = {};
    const { discord } = discordBridge(discordConfig, sync);
    await sync.onTaken!(linearIssue, sentryIssue, "https://ogrodje.sentry.io/issues/7001/");
    assert.equal(discord.messages[0].channel, NOTIFY);
    assert.equal(
      textOf(discord.messages[0].body),
      "🐞 **New in Sentry: METAOS-4**, in Linear's triage as OG-9\nIllegalArgumentException: \\<locales\\>\n`Request.parseLocales`",
    );
    assert.deepEqual(
      buttonsOf(discord.messages[0].body).map((x) => [x.label, x.url]),
      [
        ["OG-9", "https://linear.app/ogrodje/issue/OG-9"],
        ["METAOS-4", "https://ogrodje.sentry.io/issues/7001/"],
      ],
    );
    // Without a notifications channel, the sync isn't told
    const quiet: { onTaken?: unknown } = {};
    discordBridge({ ...discordConfig, discord: { ...discordConfig.discord!, notifyChannelId: undefined } }, quiet);
    assert.equal(quiet.onTaken, undefined);
  });

  it("Elysium's look into it, in short, beside its comment on the Linear issue", async () => {
    const { discord, linear, canvases, bridge: b } = discordBridge();
    await b.analyse(linearIssue, sentryIssue, "https://ogrodje.sentry.io/issues/7001/");
    const team = canvases[0];
    const id = team.starts[0].id;
    team.say(id, "m1", `It's a client sending 11 locales. ${"More. ".repeat(200)}`);
    team.finish(id);
    await until(() => linear.comments.length === 1 && discord.messages.length === 1);
    const said = textOf(discord.messages[0].body);
    assert.match(said, /^\*\*Elysium looked into METAOS-4\*\* \(OG-9\)\n\nIt's a client sending 11 locales\./);
    assert.ok(said.length < 800);
    assert.ok(said.endsWith("…"));
    assert.deepEqual(
      buttonsOf(discord.messages[0].body).map((x) => x.url),
      ["https://linear.app/ogrodje/issue/OG-9", `https://agent.example/canvas/conversations/${id}`],
    );
  });
});
