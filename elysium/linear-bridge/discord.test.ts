// `node --test elysium/linear-bridge/`: Discord's REST client against a fake fetch, and the Gateway against a fake socket
import assert from "node:assert/strict";
import { describe, it } from "node:test";
import { codeSpan, DiscordError, DiscordRest, Gateway, Intents, routeOf, splitText } from "./discord.ts";
import type { Socket } from "./discord.ts";

const until = async (check: () => boolean, ms = 2000) => {
  const end = Date.now() + ms;
  while (!check()) {
    if (Date.now() > end) throw new Error("timed out");
    await new Promise((r) => setTimeout(r, 2));
  }
};

describe("routes, as Discord counts their limits", () => {
  it("keeps a channel's, guild's or webhook's ID, and makes the others :id", () => {
    assert.equal(routeOf("PATCH", "/channels/1012293226700488751/messages/1312293226700488751"), "PATCH /channels/1012293226700488751/messages/:id");
    assert.equal(routeOf("PUT", "/applications/1112293226700488751/guilds/1012293225878392833/commands"), "PUT /applications/:id/guilds/1012293225878392833/commands");
    assert.equal(routeOf("PATCH", "/webhooks/1112293226700488751/tok_en/messages/@original"), "PATCH /webhooks/1112293226700488751/tok_en/messages/@original");
  });
  it("an interaction's callback, whatever its token", () => {
    assert.equal(routeOf("POST", "/interactions/1312293226700488751/abc/callback"), "POST /interactions/:id/:token/callback");
  });
});

describe("text in parts Discord takes", () => {
  it("whole when it fits", () => {
    assert.deepEqual(splitText("  short  "), ["short"]);
  });
  it("at a paragraph's end, each part within the limit", () => {
    const text = `${"a".repeat(1500)}\n\n${"b".repeat(1500)}`;
    const parts = splitText(text, 2000);
    assert.deepEqual(parts, ["a".repeat(1500), "b".repeat(1500)]);
  });
  it("where it must, with no space to cut at", () => {
    const parts = splitText("x".repeat(4500), 2000);
    assert.ok(parts.every((p) => p.length <= 2000));
    assert.equal(parts.join(""), "x".repeat(4500));
  });
  it("a code block cut in two is closed and opened again", () => {
    const code = Array.from({ length: 200 }, (_, i) => `line ${i}`).join("\n");
    const parts = splitText(`Look:\n\`\`\`\n${code}\n\`\`\`\nDone.`, 500);
    assert.ok(parts.length > 2);
    for (const part of parts) {
      assert.ok(part.length <= 500, `${part.length}`);
      assert.equal((part.match(/```/g) ?? []).length % 2, 0, part);
    }
  });
  it("a code span shows text as it is, on one line", () => {
    assert.equal(codeSpan("git `log`\n--oneline", 100), "`git 'log' --oneline`");
    assert.equal(codeSpan("abcdef", 4), "`abc…`");
  });
});

// --- REST --------------------------------------------------------------------------------------------------------------

function fakeFetch(responses: (() => Response)[]) {
  const calls: { url: string; method: string; headers: Record<string, string>; body?: string }[] = [];
  const fetch = (async (url: string, init: RequestInit) => {
    calls.push({ url, method: init.method ?? "GET", headers: init.headers as Record<string, string>, body: init.body as string });
    const next = responses.shift();
    if (!next) throw new Error("no more responses");
    return next();
  }) as unknown as typeof globalThis.fetch;
  return { fetch, calls };
}

const json = (status: number, body: unknown, headers: Record<string, string> = {}) => () =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", ...headers } });

describe("Discord's REST API", () => {
  it("as the bot, with Discord's User-Agent", async () => {
    const { fetch, calls } = fakeFetch([json(200, { id: "1" })]);
    const rest = new DiscordRest("t0ken", { fetch, sleep: async () => {} });
    assert.deepEqual(await rest.request("POST", "/channels/1/messages", { content: "hi" }), { id: "1" });
    assert.equal(calls[0].url, "https://discord.com/api/v10/channels/1/messages");
    assert.equal(calls[0].headers.Authorization, "Bot t0ken");
    assert.match(calls[0].headers["User-Agent"], /^DiscordBot \(/);
    assert.equal(calls[0].body, '{"content":"hi"}');
  });

  it("waits for a bucket Discord said is used up to reset", async () => {
    let now = 1_000_000;
    const slept: number[] = [];
    const { fetch } = fakeFetch([
      json(200, {}, { "x-ratelimit-bucket": "b1", "x-ratelimit-remaining": "0", "x-ratelimit-reset-after": "1.5" }),
      json(200, {}, { "x-ratelimit-bucket": "b1", "x-ratelimit-remaining": "4", "x-ratelimit-reset-after": "5" }),
    ]);
    const rest = new DiscordRest("t", { fetch, now: () => now, sleep: async (ms) => { slept.push(ms); now += ms; } });
    // Two messages, one route: its message is a minor parameter
    await rest.request("PATCH", "/channels/1/messages/1312293226700488751", {});
    await rest.request("PATCH", "/channels/1/messages/1312293226700488752", {});
    assert.deepEqual(slept, [1500]);
  });

  it("another channel's bucket is counted apart", async () => {
    const slept: number[] = [];
    const { fetch } = fakeFetch([
      json(200, {}, { "x-ratelimit-bucket": "b1", "x-ratelimit-remaining": "0", "x-ratelimit-reset-after": "2" }),
      json(200, {}),
    ]);
    const rest = new DiscordRest("t", { fetch, sleep: async (ms) => { slept.push(ms); } });
    await rest.request("POST", "/channels/1/messages", {});
    await rest.request("POST", "/channels/2/messages", {});
    assert.deepEqual(slept, []);
  });

  it("a 429 waits as long as Discord says, then goes again", async () => {
    const slept: number[] = [];
    const { fetch, calls } = fakeFetch([json(429, { retry_after: 0.25, global: false }), json(200, { ok: true })]);
    const rest = new DiscordRest("t", { fetch, sleep: async (ms) => { slept.push(ms); } });
    assert.deepEqual(await rest.request("POST", "/channels/1/messages", {}), { ok: true });
    assert.deepEqual(slept, [250]);
    assert.equal(calls.length, 2);
  });

  it("a global 429 holds back every route", async () => {
    let now = 0;
    const slept: number[] = [];
    const { fetch } = fakeFetch([json(429, { retry_after: 1, global: true }), json(200, {}), json(200, {})]);
    const rest = new DiscordRest("t", { fetch, now: () => now, sleep: async (ms) => { slept.push(ms); } });
    const first = rest.request("POST", "/channels/1/messages", {});
    await first;
    // The first slept its second, but now hasn't moved: the next on another route waits too
    await rest.request("POST", "/channels/2/messages", {});
    assert.deepEqual(slept, [1000, 1000]);
    now = 5000;
  });

  it("gives up after its retries, as a DiscordError", async () => {
    const { fetch } = fakeFetch([json(429, { retry_after: 0.01 }), json(429, { retry_after: 0.01 })]);
    const rest = new DiscordRest("t", { fetch, sleep: async () => {}, retries: 1 });
    await assert.rejects(rest.request("GET", "/channels/1"), (e: unknown) => e instanceof DiscordError && e.status === 429);
  });

  it("a request that hangs fails in time, and the route's next one goes", async () => {
    let calls = 0;
    const hanging = ((_url: string, init: RequestInit) => {
      calls += 1;
      if (calls > 1) return Promise.resolve(json(200, { id: "2" })());
      return new Promise((_resolve, reject) => init.signal!.addEventListener("abort", () => reject(init.signal!.reason)));
    }) as typeof fetch;
    const rest = new DiscordRest("t", { fetch: hanging, sleep: async () => {}, timeoutMs: 20 });
    const first = rest.request("GET", "/channels/1");
    const second = rest.request("GET", "/channels/1");
    await assert.rejects(first, (e: unknown) => e instanceof Error && e.name === "TimeoutError");
    assert.deepEqual(await second, { id: "2" });
  });

  it("an error says Discord's code and message", async () => {
    const { fetch } = fakeFetch([json(403, { code: 50001, message: "Missing Access" })]);
    const rest = new DiscordRest("t", { fetch, sleep: async () => {} });
    await assert.rejects(rest.request("GET", "/channels/1"), (e: unknown) => {
      assert.ok(e instanceof DiscordError);
      assert.equal(e.code, 50001);
      assert.match(e.message, /Missing Access/);
      return true;
    });
  });

  it("a 5xx: a GET goes again, a POST doesn't, so nothing's posted twice", async () => {
    const get = fakeFetch([json(502, {}), json(200, { id: "c" })]);
    assert.deepEqual(await new DiscordRest("t", { fetch: get.fetch, sleep: async () => {} }).request("GET", "/channels/1"), { id: "c" });
    const post = fakeFetch([json(502, {}), json(200, {})]);
    await assert.rejects(new DiscordRest("t", { fetch: post.fetch, sleep: async () => {} }).request("POST", "/channels/1/messages", {}));
    assert.equal(post.calls.length, 1);
  });

  it("requests on the same route go one after another, in order", async () => {
    const order: string[] = [];
    let release: () => void = () => {};
    const gate = new Promise<void>((r) => (release = r));
    const fetch = (async (_url: string, init: RequestInit) => {
      const body = JSON.parse(init.body as string) as { n: string };
      if (body.n === "1") await gate;
      order.push(body.n);
      return new Response("{}", { status: 200 });
    }) as unknown as typeof globalThis.fetch;
    const rest = new DiscordRest("t", { fetch, sleep: async () => {} });
    const one = rest.request("PATCH", "/channels/1/messages/9", { n: "1" });
    const two = rest.request("PATCH", "/channels/1/messages/9", { n: "2" });
    release();
    await Promise.all([one, two]);
    assert.deepEqual(order, ["1", "2"]);
  });
});

// --- The Gateway -------------------------------------------------------------------------------------------------------

class FakeSocket implements Socket {
  url: string;
  sent: { op: number; d: any }[] = [];
  closed: number | null = null;
  #listeners: Record<string, ((event: { data?: unknown; code?: number }) => void)[]> = { message: [], close: [], error: [] };
  constructor(url: string) {
    this.url = url;
  }
  send(data: string) {
    this.sent.push(JSON.parse(data));
  }
  close(code = 1000) {
    this.closed = code;
  }
  addEventListener(type: string, listener: (event: { data?: unknown; code?: number }) => void) {
    this.#listeners[type].push(listener);
  }
  receive(payload: unknown) {
    for (const l of this.#listeners.message) l({ data: JSON.stringify(payload) });
  }
  serverCloses(code: number) {
    for (const l of this.#listeners.close) l({ code });
  }
  ops() {
    return this.sent.map((p) => p.op);
  }
}

function gateway(overrides: { heartbeat?: number } = {}) {
  const sockets: FakeSocket[] = [];
  const events: { type: string; data: any }[] = [];
  const g = new Gateway({
    token: "t0ken",
    intents: Intents.GUILDS | Intents.GUILD_MESSAGES | Intents.MESSAGE_CONTENT,
    onDispatch: (type, data) => {
      events.push({ type, data });
      if (type === "BOOM") throw new Error("handler failed");
    },
    connect: (url) => {
      const s = new FakeSocket(url);
      sockets.push(s);
      return s;
    },
    random: () => 0.5,
    reconnectDelay: () => 1,
    invalidSessionDelay: () => 1,
  });
  const hello = (s: FakeSocket) => s.receive({ op: 10, d: { heartbeat_interval: overrides.heartbeat ?? 60_000 } });
  const ready = (s: FakeSocket) =>
    s.receive({ op: 0, t: "READY", s: 1, d: { session_id: "sess", resume_gateway_url: "wss://resume.discord.gg", user: { username: "Elysium" } } });
  return { g, sockets, events, hello, ready };
}

describe("Discord's Gateway", () => {
  it("Hello, then Identify with the token and intents; events go to the handler, its failures don't stop them", async () => {
    const { g, sockets, events, hello, ready } = gateway();
    g.start();
    assert.equal(sockets[0].url, "wss://gateway.discord.gg/?v=10&encoding=json");
    hello(sockets[0]);
    assert.deepEqual(sockets[0].sent[0], {
      op: 2,
      d: { token: "t0ken", intents: 1 | (1 << 9) | (1 << 15), properties: { os: "linux", browser: "elysium-bridge", device: "elysium-bridge" } },
    });
    ready(sockets[0]);
    sockets[0].receive({ op: 0, t: "BOOM", s: 2, d: {} });
    sockets[0].receive({ op: 0, t: "MESSAGE_CREATE", s: 3, d: { id: "m1" } });
    assert.deepEqual(events.map((e) => e.type), ["READY", "BOOM", "MESSAGE_CREATE"]);
    assert.equal(g.sessionId, "sess");
    g.stop();
  });

  it("a heartbeat with the last sequence; one not acknowledged by the next drops the connection, which resumes", async () => {
    const { g, sockets, hello, ready } = gateway({ heartbeat: 20 });
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    await until(() => sockets[0].ops().includes(1));
    assert.deepEqual(sockets[0].sent.find((p) => p.op === 1), { op: 1, d: 1 });
    // No ACK: the next beat finds it dead
    await until(() => sockets.length === 2);
    assert.equal(sockets[0].closed, 4000);
    assert.equal(sockets[1].url, "wss://resume.discord.gg/?v=10&encoding=json");
    hello(sockets[1]);
    assert.deepEqual(sockets[1].sent[0], { op: 6, d: { token: "t0ken", session_id: "sess", seq: 1 } });
    g.stop();
  });

  it("acknowledged heartbeats keep the connection", async () => {
    const { g, sockets, hello, ready } = gateway({ heartbeat: 15 });
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    for (let beats = 1; beats <= 3; beats++) {
      await until(() => sockets[0].ops().filter((op) => op === 1).length === beats);
      sockets[0].receive({ op: 11 });
    }
    assert.equal(sockets.length, 1);
    assert.equal(sockets[0].closed, null);
    g.stop();
  });

  it("asked for a heartbeat (op 1), sends one at once", () => {
    const { g, sockets, hello, ready } = gateway();
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    sockets[0].receive({ op: 1 });
    assert.deepEqual(sockets[0].sent.at(-1), { op: 1, d: 1 });
    g.stop();
  });

  it("asked to reconnect (op 7): connects again and resumes", async () => {
    const { g, sockets, hello, ready } = gateway();
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    sockets[0].receive({ op: 7 });
    await until(() => sockets.length === 2);
    hello(sockets[1]);
    assert.equal(sockets[1].sent[0].op, 6);
    g.stop();
  });

  it("an invalid session that can't be resumed (op 9, false) is identified anew", async () => {
    const { g, sockets, hello, ready } = gateway();
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    sockets[0].receive({ op: 9, d: false });
    await until(() => sockets.length === 2);
    assert.equal(sockets[1].url, "wss://gateway.discord.gg/?v=10&encoding=json");
    hello(sockets[1]);
    assert.equal(sockets[1].sent[0].op, 2);
    g.stop();
  });

  it("closed by Discord: resumes, or identifies anew after a session timed out (4009)", async () => {
    const { g, sockets, hello, ready } = gateway();
    g.start();
    hello(sockets[0]);
    ready(sockets[0]);
    sockets[0].serverCloses(1006);
    await until(() => sockets.length === 2);
    hello(sockets[1]);
    assert.equal(sockets[1].sent[0].op, 6);
    sockets[1].serverCloses(4009);
    await until(() => sockets.length === 3);
    hello(sockets[2]);
    assert.equal(sockets[2].sent[0].op, 2);
    g.stop();
  });

  it("a token or intents Discord won't take (4004, 4014): stops for good, and says so", async () => {
    const { g, sockets, hello } = gateway();
    g.start();
    hello(sockets[0]);
    sockets[0].serverCloses(4014);
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(sockets.length, 1);
    assert.equal(g.failed, true);
  });

  it("stopped, it doesn't connect again", async () => {
    const { g, sockets, hello } = gateway();
    g.start();
    hello(sockets[0]);
    g.stop();
    sockets[0].serverCloses(1000);
    await new Promise((r) => setTimeout(r, 20));
    assert.equal(sockets.length, 1);
    assert.equal(sockets[0].closed, 1000);
  });
});
