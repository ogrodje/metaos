// The Canvases' settings (settings.ts), against a fake Canvas and Linear: `node --test elysium/canvas-settings/`.
import assert from "node:assert/strict";
import { createServer } from "node:http";
import type { IncomingMessage, Server } from "node:http";
import type { AddressInfo } from "node:net";
import { describe, it } from "node:test";
import { configFromEnv, MEMORY_INDEX, run } from "./settings.ts";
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

type Call = { method: string; path: string; key?: string; body: any };

/**
 * A Canvas that knows no MCP servers yet, has no active agent profile and no files, unless told otherwise. `files` is
 * its filesystem: what's there, and what uploads write (each multipart body whole)
 */
async function fakeCanvas(state: {
  mcp: Set<string>;
  active?: string;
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
    litellm: { url: "http://litellm:4000", key: "llm-key", model: "litellm_proxy/anthropic/claude-sonnet-5-5", profile: "claude-sonnet-5-5" },
    github: { token: "gh-token", login: "elysium-og", mcpUrl: "https://api.githubcopilot.com/mcp/" },
    linear: { clientId: "lin-id", clientSecret: linearSecret, tokenUrl: linearUrl, mcpUrl: "https://mcp.linear.app/mcp" },
    previews: { url: "http://manager.previews:8080", token: "pv-token" },
    metaosMcpUrl: "http://linear-bridge:8080/mcp/metaos",
    memorySkill: configFromEnv(fullEnv).memorySkill,
  };
}

const close = (...servers: Server[]) => servers.forEach((s) => s.close());

describe("a Canvas' settings", () => {
  it("a new Canvas: the LLM and an agent profile, Elysium's secrets, and the three MCP servers added", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      assert.equal(linear.asked[0].get("scope"), "read,write,app:assignable,app:mentionable");
      assert.ok(canvas.calls.every((c) => c.key === "key-team"));

      const paths = canvas.calls.map((c) => `${c.method} ${c.path}`);
      assert.deepEqual(paths.slice(0, 6), [
        "POST /api/profiles/claude-sonnet-5-5",
        "POST /api/profiles/claude-sonnet-5-5/activate",
        "GET /api/settings",
        "GET /api/agent-profiles",
        "POST /api/agent-profiles/default",
        "POST /api/agent-profiles/ap-1/activate",
      ]);
      assert.equal(canvas.calls[0].body.llm.api_key, "llm-key");

      const secrets = canvas.calls.filter((c) => c.path === "/api/settings/secrets").map((c) => [c.body.name, c.body.value]);
      assert.deepEqual(Object.fromEntries(secrets), {
        GITHUB_TOKEN: "gh-token",
        PREVIEWS_URL: "http://manager.previews:8080",
        PREVIEWS_TOKEN: "pv-token",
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
      ]);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("again: the profile it has stays active, and the MCP servers it has are updated, not added twice", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set(["github", "linear", "metaos"]), active: "ap-9", secretsGone: true });
    try {
      assert.equal(await run(configFor([{ name: "team", url: canvas.url }], linear.url)), true);
      const paths = canvas.calls.map((c) => `${c.method} ${c.path}`);
      assert.ok(!paths.some((p) => p.includes("agent-profiles")));
      assert.ok(!paths.some((p) => p.startsWith("POST /api/settings/mcp/")));
      assert.equal(paths.filter((p) => p.startsWith("PATCH /api/settings/mcp/")).length, 3);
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
      assert.deepEqual(uploads, [`/api/file/upload?path=${SKILL}`]);
    } finally {
      close(linear.server, canvas.server);
    }
  });

  it("without the skill's file, no memory at all", async () => {
    const linear = await fakeLinear();
    const canvas = await fakeCanvas({ mcp: new Set() });
    try {
      const config = { ...configFor([{ name: "team", url: canvas.url }], linear.url), memorySkill: undefined };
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
});
