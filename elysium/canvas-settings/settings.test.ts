// The Canvases' settings (settings.ts), against a fake Canvas and Linear: `node --test elysium/canvas-settings/`.
import assert from "node:assert/strict";
import { createServer } from "node:http";
import type { IncomingMessage, Server } from "node:http";
import type { AddressInfo } from "node:net";
import { describe, it } from "node:test";
import { configFromEnv, LLMS, MEMORY_INDEX, run } from "./settings.ts";
import type { Config } from "./settings.ts";

/** What configFromEnv requires, so it reads agent-memory.md as the CronJob does */
const fullEnv = {
  CANVASES: "[]",
  LITELLM_MASTER_KEY: "k",
  GITHUB_TOKEN: "t",
  LINEAR_CLIENT_ID: "i",
  LINEAR_CLIENT_SECRET: "s",
};

const SKILL = "/home/openhands/.openhands/skills/agent-memory.md";
const INDEX = "/home/openhands/.openhands/skills/agent-memory-index.md";
const SENTRY_SKILL = "/home/openhands/.openhands/skills/sentry-issues.md";

type Call = { method: string; path: string; key?: string; body: any };

/**
 * A Canvas that knows no MCP servers yet, has no LLM profiles, no active agent profile and no files, unless told
 * otherwise. `files` is its filesystem: what's there, and what uploads write (each multipart body whole)
 */
async function fakeCanvas(state: {
  mcp: Set<string>;
  active?: string;
  llms?: Set<string>;
  activeLlm?: string;
  failSecrets?: boolean;
  secretsGone?: boolean;
  files?: Map<string, string>;
}) {
  const calls: Call[] = [];
  const files = state.files ?? new Map<string, string>();
  const server = createServer(async (request: IncomingMessage, response) => {
    let text = "";
    for await (const chunk of request) text += chunk;
    const json = String(request.headers["content-type"] ?? "").includes("json");
    const call = { method: request.method!, path: request.url!, key: request.headers["x-session-api-key"] as string, body: text && json ? JSON.parse(text) : text || null };
    calls.push(call);
    const reply = (status: number, body: unknown = {}) => response.writeHead(status, { "Content-Type": "application/json" }).end(JSON.stringify(body));
    const url = new URL(call.path, "http://canvas");
    const file = url.searchParams.get("path");
    if (call.method === "GET" && url.pathname === "/api/file/home") return reply(200, { home: "/home/openhands", favorites: [] });
    if (call.method === "POST" && url.pathname === "/api/file/create_directory") return reply(200, { success: true });
    if (call.method === "POST" && url.pathname === "/api/file/upload") {
      files.set(file!, text);
      return reply(200, { file_size: text.length });
    }
    if (call.method === "GET" && url.pathname === "/api/file/download") {
      return files.has(file!) ? response.writeHead(200).end(files.get(file!)) : reply(404, { detail: "File not found" });
    }
    const llms = (state.llms ??= new Set());
    const profile = url.pathname.match(/^\/api\/profiles\/([^/]+)(\/activate)?$/);
    if (call.method === "GET" && url.pathname === "/api/profiles") {
      return reply(200, { profiles: [...llms].map((name) => ({ name })), active_profile: state.activeLlm ?? null });
    }
    if (profile && call.method === "POST") {
      const name = decodeURIComponent(profile[1]);
      if (profile[2]) state.activeLlm = name;
      else llms.add(name);
      return reply(200);
    }
    const mcp = call.path.match(/^\/api\/settings\/mcp\/(\w+)$/);
    if (call.method === "GET" && call.path === "/api/settings") return reply(200, { active_agent_profile_id: state.active ?? null });
    if (call.method === "GET" && call.path === "/api/agent-profiles") return reply(200, { profiles: [] });
    if (call.method === "POST" && call.path === "/api/agent-profiles/default") return reply(200, { id: "ap-1" });
    if (call.method === "PUT" && call.path === "/api/settings/secrets") return reply(state.failSecrets ? 500 : 200);
    if (call.method === "DELETE" && call.path.startsWith("/api/settings/secrets/")) return reply(state.secretsGone ? 404 : 200);
    if (mcp && call.method === "PATCH") return state.mcp.has(mcp[1]) ? reply(200) : reply(404, { detail: "no such server" });
    if (mcp && call.method === "POST") {
      state.mcp.add(mcp[1]);
      return reply(201);
    }
    return reply(200);
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  return { calls, files, server, url: `http://127.0.0.1:${(server.address() as AddressInfo).port}` };
}

async function fakeLinear() {
  const asked: URLSearchParams[] = [];
  const server = createServer(async (request, response) => {
    let text = "";
    for await (const chunk of request) text += chunk;
    const form = new URLSearchParams(text);
    asked.push(form);
    if (form.get("client_secret") !== "lin-secret") return response.writeHead(401).end(JSON.stringify({ error: "invalid_client" }));
    response.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ access_token: "lin-token", expires_in: 2592000 }));
  });
  await new Promise<void>((r) => server.listen(0, "127.0.0.1", r));
  return { asked, server, url: `http://127.0.0.1:${(server.address() as AddressInfo).port}/oauth/token` };
}

function configFor(canvases: { name: string; url: string }[], linearUrl: string, linearSecret = "lin-secret"): Config {
  return {
    canvases: canvases.map((c) => ({ ...c, key: `key-${c.name}` })),
    litellm: { url: "http://litellm:4000", key: "llm-key", profiles: LLMS, active: "claude-sonnet-5-5" },
    github: { token: "gh-token", login: "elysium-og", mcpUrl: "https://api.githubcopilot.com/mcp/" },
    linear: { clientId: "lin-id", clientSecret: linearSecret, tokenUrl: linearUrl, mcpUrl: "https://mcp.linear.app/mcp" },
    previews: { url: "http://manager.previews:8080", token: "pv-token" },
    metaosMcpUrl: "http://linear-bridge:8080/mcp/metaos",
    sentryMcpUrl: "http://linear-bridge:8080/mcp/sentry",
    fencer: { mcpUrl: "https://app.fencer.dev/mcp/", token: "fcr_elysium" },
    memorySkill: configFromEnv(fullEnv).memorySkill,
    discordEventsWebhook: "https://discord.example/api/webhooks/1/daily",
    skills: configFromEnv(fullEnv).skills,
  };
}

const close = (...servers: Server[]) => servers.forEach((s) => s.close());

describe("a Canvas' settings", () => {
  it("a new Canvas: the LLMs, Sonnet active, an agent profile, Elysium's secrets, and the MCP servers added", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      assert.equal(linear.asked[0].get("scope"), "read,write,app:assignable,app:mentionable");
      assert.ok(canvas.calls.every((c) => c.key === "key-team"));

      const paths = canvas.calls.map((c) => `${c.method} ${decodeURIComponent(c.path)}`);
      assert.deepEqual(paths.slice(0, 14), [
        "POST /api/profiles/claude-sonnet-5-5",
        "POST /api/profiles/claude-fable-5-2",
        "POST /api/profiles/claude-opus-5-5",
        "POST /api/profiles/claude-haiku-5-5",
        "POST /api/profiles/gpt-6.2-sol",
        "POST /api/profiles/gpt-6.2-astra",
        "POST /api/profiles/gpt-6.1-terra",
        "POST /api/profiles/gpt-6-luna",
        "GET /api/profiles",
        "POST /api/profiles/claude-sonnet-5-5/activate",
        "GET /api/settings",
        "GET /api/agent-profiles",
        "POST /api/agent-profiles/default",
        "POST /api/agent-profiles/ap-1/activate",
      ]);
      const llm = (name: string) => canvas.calls.find((c) => decodeURIComponent(c.path) === `/api/profiles/${name}`)!.body.llm;
      assert.deepEqual(llm("claude-fable-5-2"), {
        model: "litellm_proxy/anthropic/claude-fable-5-2",
        base_url: "http://litellm:4000",
        api_key: "llm-key",
        usage_id: "default",
      });
      assert.equal(llm("gpt-6.2-sol").model, "litellm_proxy/openai/gpt-6.2-sol");
      assert.equal(canvas.calls.find((c) => c.path === "/api/agent-profiles/default")!.body.llm_profile_ref, "claude-sonnet-5-5");

      const secrets = canvas.calls.filter((c) => c.path === "/api/settings/secrets").map((c) => [c.body.name, c.body.value]);
      assert.deepEqual(Object.fromEntries(secrets), {
        GITHUB_TOKEN: "gh-token",
        PREVIEWS_URL: "http://manager.previews:8080",
        PREVIEWS_TOKEN: "pv-token",
        DISCORD_EVENTS_DAILY_WEBHOOK: "https://discord.example/api/webhooks/1/daily",
      });

      // The git identity isn't a secret any more, which Canvas would hide in replies: what earlier runs set is removed
      const removed = canvas.calls.filter((c) => c.method === "DELETE").map((c) => c.path);
      assert.deepEqual(removed, [
        "/api/settings/secrets/GIT_AUTHOR_NAME",
        "/api/settings/secrets/GIT_COMMITTER_NAME",
        "/api/settings/secrets/GIT_AUTHOR_EMAIL",
        "/api/settings/secrets/GIT_COMMITTER_EMAIL",
      ]);

      const added = canvas.calls.filter((c) => c.method === "POST" && c.path.startsWith("/api/settings/mcp/"));
      assert.deepEqual(added.map((c) => [c.path.split("/").pop(), c.body.auth]), [
        ["github", { strategy: "bearer", value: "gh-token" }],
        ["linear", { strategy: "bearer", value: "lin-token" }],
        ["metaos", { strategy: "none" }],
        ["sentry", { strategy: "none" }],
        ["fencer", { strategy: "bearer", value: "fcr_elysium" }],
      ]);
      // Sentry's through the bridge, which holds its token: no agent does
      const sentry = added.find((c) => c.path.endsWith("/sentry"));
      assert.equal(sentry?.body.url, "http://linear-bridge:8080/mcp/sentry");
      // Fencer's straight from Canvas, which sends its token as a Bearer; not an agent's secret
      assert.equal(added.find((c) => c.path.endsWith("/fencer"))?.body.url, "https://app.fencer.dev/mcp/");
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("again: the model and profile a person chose stay active, and the MCP servers it has are updated, not added twice", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({
      mcp: new Set(["github", "linear", "metaos", "sentry", "fencer"]),
      active: "ap-9",
      secretsGone: true,
      llms: new Set(["claude-sonnet-5-5", "claude-fable-5-2"]),
      activeLlm: "claude-fable-5-2",
    });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      const paths = canvas.calls.map((c) => `${c.method} ${c.path}`);
      assert.ok(!paths.some((p) => p.endsWith("/activate")));
      assert.ok(!paths.some((p) => p.includes("agent-profiles")));
      assert.ok(!paths.some((p) => p.startsWith("POST /api/settings/mcp/")));
      assert.equal(paths.filter((p) => p.startsWith("PATCH /api/settings/mcp/")).length, 5);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("without a Discord webhook in the cluster, the Canvas' is removed, so the summary stops posting", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set(), secretsGone: true });
    try {
      const config = { ...configFor([{ name: "team", url: canvas.url }], linear.url), discordEventsWebhook: undefined };
      assert.equal(await run(config), true);
      const set = canvas.calls.filter((c) => c.path === "/api/settings/secrets").map((c) => c.body.name);
      assert.ok(!set.includes("DISCORD_EVENTS_DAILY_WEBHOOK"));
      const removed = canvas.calls.filter((c) => c.method === "DELETE").map((c) => c.path);
      assert.ok(removed.includes("/api/settings/secrets/DISCORD_EVENTS_DAILY_WEBHOOK"));
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("the webhook from the environment, and none when it's empty, as set_secrets.sh leaves it without one", () => {
    assert.equal(configFromEnv({ ...fullEnv, DISCORD_EVENTS_DAILY_WEBHOOK: "https://d/x" }).discordEventsWebhook, "https://d/x");
    assert.equal(configFromEnv({ ...fullEnv, DISCORD_EVENTS_DAILY_WEBHOOK: "" }).discordEventsWebhook, undefined);
  });

  it("an active model the Canvas no longer has: the default active again", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set(), active: "ap-9", activeLlm: "claude-sonnet-4-6" });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      const activated = canvas.calls.filter((c) => c.path.endsWith("/activate")).map((c) => c.path);
      assert.deepEqual(activated, ["/api/profiles/claude-sonnet-5-5/activate"]);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("memory: the skill, with the Canvas' own paths, its directory, and an index where there was none", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      const paths = canvas.calls.map((c) => `${c.method} ${decodeURIComponent(c.path)}`);
      assert.ok(paths.includes("POST /api/file/create_directory?path=/home/openhands/.openhands/memory"));

      const skill = canvas.files.get(SKILL)!;
      assert.match(skill, /^# Memory$/m);
      assert.match(skill, /\/home\/openhands\/\.openhands\/memory\/<name>\.md/);
      assert.doesNotMatch(skill, /~\//);
      assert.ok(canvas.files.get(INDEX)!.includes(MEMORY_INDEX.split("\n")[0]));
      assert.doesNotMatch(canvas.files.get(INDEX)!, /~\//);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("memory again: the skill written anew, the index the agents keep left as it is", async () => {
    const linear = await fakeLinear();
    const files = new Map([[SKILL, "an older skill"], [INDEX, "the agents' index"]]);
    const canvas = await fakeCanvas({ mcp: new Set(), files });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      assert.match(files.get(SKILL)!, /^# Memory$/m);
      assert.equal(files.get(INDEX), "the agents' index");
      const uploads = canvas.calls.filter((c) => c.path.startsWith("/api/file/upload")).map((c) => decodeURIComponent(c.path));
      assert.deepEqual(uploads, [`/api/file/upload?path=${SENTRY_SKILL}`, `/api/file/upload?path=${SKILL}`]);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("Elysium's skills: sentry-issues, written each run, without memory too", async () => {
    const linear = await fakeLinear();
    const files = new Map([[SENTRY_SKILL, "an older one"]]);
    const canvas = await fakeCanvas({ mcp: new Set(), files });
    try {
      const config = { ...configFor([{ name: "team", url: canvas.url }], linear.url), memorySkill: undefined };
      assert.equal(await run(config), true);
      assert.match(files.get(SENTRY_SKILL)!, /^# Issues from Sentry$/m);
      assert.ok(!canvas.calls.some((c) => decodeURIComponent(c.path).includes(".openhands/memory")));
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("without the skills' files, no memory nor skills at all", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      const config = { ...configFor([{ name: "team", url: canvas.url }], linear.url), memorySkill: undefined, skills: [] };
      assert.equal(await run(config), true);
      assert.ok(!canvas.calls.some((c) => c.path.startsWith("/api/file/")));
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("one Canvas failing fails the run, but the others are still done", async () => {
    const linear = await fakeLinear();
    const broken = await fakeCanvas({ mcp: new Set(), failSecrets: true });
    const fine = await fakeCanvas({ mcp: new Set() });
    try {
      const config = configFor([{ name: "oto", url: broken.url }, { name: "team", url: fine.url }], linear.url);
      assert.equal(await run(config), false);
      assert.ok(fine.calls.some((c) => c.path === "/api/settings/mcp/metaos"));
    } finally {
      close(linear.server, broken.server, fine.server);
    }
  });

  it("a Linear secret that's no longer current stops it before any Canvas is touched", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      await assert.rejects(run(configFor([{ name: "team", url: canvas.url }], linear.url, "old")), /LINEAR_CLIENT_SECRET/);
      assert.equal(canvas.calls.length, 0);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("Fencer's only with its token, at its hosted server unless told another", () => {
    assert.equal(configFromEnv(fullEnv).fencer, undefined);
    assert.deepEqual(configFromEnv({ ...fullEnv, FENCER_MCP_TOKEN: "fcr_x" }).fencer, {
      mcpUrl: "https://app.fencer.dev/mcp/",
      token: "fcr_x",
    });
  });
});
