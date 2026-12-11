// Every Canvas' settings that Elysium gives it (infra/elysium/README.md, "Elysium in GitHub and Linear"), which Canvas
// keeps, encrypted, on its volume rather than in Kubernetes: so neither Terraform nor set_secrets.sh, but its API.
//
//   LLMs (Customize > LLM, and a    Claude's and OpenAI's latest (LLMS), a profile each, through LiteLLM with its key;
//   conversation's model):          claude-sonnet-5-5 active where none is, so a person's choice stays; the agent
//                                   profile using it
//   Secrets (Settings > Secrets),   GITHUB_TOKEN, elysium-og's, which git and gh push, open and merge PRs with;
//   exported to every agent:        PREVIEWS_URL/PREVIEWS_TOKEN: the previews' manager, for MetaOS' preview/preview.sh;
//                                   DISCORD_EVENTS_DAILY_WEBHOOK, the Discord channel the team's automation "Daily
//                                   event summary" posts to, while the cluster has one (removed when it hasn't)
//   MCP servers (Customize > MCP):  github, GitHub's hosted server as elysium-og; linear, Linear's as the app Elysium,
//                                   with a new client-credentials token each run; metaos, MetaOS' (Ogrodje's) as
//                                   Keycloak's service account elysium, through the bridge, which holds its token;
//                                   sentry, Sentry's (organization ogrodje) with the Sentry token Elysium Canvas
//                                   MCP, through the bridge too; fencer, Fencer's (read only) with its service
//                                   account's token, from Canvas itself, as GitHub's, while the cluster has one
//   Memory (user skills, on its     agent-memory, how its agents keep what they learned (agent-memory.md, written
//   volume, in ~/.openhands):       again each run, in place of OpenHands' own skill by that name), and its index,
//                                   agent-memory-index, made once and then the agents'; the memories in memory/
//   Skills (user skills too):       sentry-issues, how to work on an issue that came from Sentry (sentry-issues.md),
//                                   written again each run
//
// The same in each Canvas, the team's and everyone's own; what a person connects themselves it leaves alone. A CronJob
// in the cluster (infra/elysium/factory/canvas_settings.tf), weekly, as Linear's token lasts 30 days, from what the
// cluster has already (the Canvases' session keys, LiteLLM's key, the bridge's GitHub and Linear secrets, the Canvases'
// own in canvas-secrets), so nothing
// leaves it; `just canvas-settings` runs it now. Idempotent. New conversations get the change; running ones keep what
// they started with. Node's own modules only, run as TypeScript by Node itself, from a ConfigMap, with agent-memory.md
// and the skills (SKILLS).

import { existsSync, readFileSync } from "node:fs";

// --- Configuration ---------------------------------------------------------------------------------------------------

export interface Target {
  name: string;
  /** Its API inside the cluster, e.g. http://canvas.factory.svc.cluster.local:8000 */
  url: string;
  key: string;
}

export interface Config {
  canvases: Target[];
  /** The LLMs' profiles, and the one a Canvas starts with */
  litellm: { url: string; key: string; profiles: Llm[]; active: string };
  github: { token: string; login: string; mcpUrl: string };
  linear: { clientId: string; clientSecret: string; tokenUrl: string; mcpUrl: string };
  previews?: { url: string; token: string };
  /** The bridge's route to MetaOS' MCP server, which signs in as Elysium */
  metaosMcpUrl?: string;
  /** The bridge's route to Sentry's MCP server, which holds Elysium's Sentry token */
  sentryMcpUrl?: string;
  /** Fencer's MCP server and its service account's token (fcr_), which Canvas sends as a Bearer itself */
  fencer?: { mcpUrl: string; token: string };
  /** The memory skill's text (agent-memory.md), `~/` for the Canvas' home */
  memorySkill?: string;
  /** The Discord webhook the daily event summary posts to (set_secrets.sh's canvas-secrets) */
  discordEventsWebhook?: string;
  /** Elysium's own skills, each by its name and text (SKILLS), written again each run */
  skills?: { name: string; text: string }[];
}

/** An LLM profile: its name in Canvas, and the model through LiteLLM */
export interface Llm {
  name: string;
  model: string;
}

/**
 * The LLMs every Canvas offers, each by its model's name, all through LiteLLM (infra/elysium/factory/litellm.tf, which
 * passes every `anthropic/<model>` and `openai/<model>` on, with the factory's keys): Claude's and OpenAI's latest of
 * each kind. A new one is a line here; LiteLLM needs nothing
 */
export const LLMS: Llm[] = [
  "anthropic/claude-sonnet-5-5",
  "anthropic/claude-fable-5-2",
  "anthropic/claude-opus-5-5",
  "anthropic/claude-haiku-5-5",
  "openai/gpt-6.2-sol",
  "openai/gpt-6.2-astra",
  "openai/gpt-6.1-terra",
  "openai/gpt-6-luna",
].map((model) => ({ name: model.split("/")[1], model: `litellm_proxy/${model}` }));

/** The memory skill's name, OpenHands' own one's, which a user skill of the same name replaces */
export const MEMORY_SKILL = "agent-memory";

/** The index as a Canvas starts with it, before its agents add to it */
export const MEMORY_INDEX = `# Memory: the index

Every memory in ~/.openhands/memory/, a line each, under its type (the skill agent-memory says how to add one). The
conversations keep this file; \`just canvas-settings\` only made it.

## People

## Feedback

## Project

## Reference
`;

const memorySkillFile = new URL("./agent-memory.md", import.meta.url);

/** Elysium's own skills, beside this file: a user skill each, with no triggers, so in every conversation's context */
export const SKILLS = ["sentry-issues"];

/** Elysium's install in Linear: the scopes of its client-credentials token (elysium/linear-bridge: LINEAR_SCOPES) */
const LINEAR_SCOPES = "read,write,app:assignable,app:mentionable";

export function configFromEnv(env: NodeJS.ProcessEnv): Config {
  const required = (name: string) => {
    const value = env[name];
    if (!value) throw new Error(`${name} is not set`);
    return value;
  };
  return {
    // The bridge's, which names each Canvas with its session key
    canvases: (JSON.parse(required("CANVASES")) as Target[]).map(({ name, url, key }) => ({ name, url, key })),
    litellm: {
      url: env.LITELLM_URL ?? "http://litellm.factory.svc.cluster.local:4000",
      key: required("LITELLM_MASTER_KEY"),
      profiles: LLMS,
      active: env.LLM_PROFILE ?? "claude-sonnet-5-5",
    },
    github: {
      token: required("GITHUB_TOKEN"),
      login: env.GITHUB_LOGIN ?? "elysium-og",
      mcpUrl: env.GITHUB_MCP_URL ?? "https://api.githubcopilot.com/mcp/",
    },
    linear: {
      clientId: required("LINEAR_CLIENT_ID"),
      clientSecret: required("LINEAR_CLIENT_SECRET"),
      tokenUrl: env.LINEAR_TOKEN_URL ?? "https://api.linear.app/oauth/token",
      mcpUrl: env.LINEAR_MCP_URL ?? "https://mcp.linear.app/mcp",
    },
    previews: env.PREVIEWS_URL && env.PREVIEWS_TOKEN ? { url: env.PREVIEWS_URL, token: env.PREVIEWS_TOKEN } : undefined,
    metaosMcpUrl: env.METAOS_MCP_URL || undefined,
    sentryMcpUrl: env.SENTRY_MCP_URL || undefined,
    fencer: env.FENCER_MCP_TOKEN
      ? { mcpUrl: env.FENCER_MCP_URL ?? "https://app.fencer.dev/mcp/", token: env.FENCER_MCP_TOKEN }
      : undefined,
    memorySkill: existsSync(memorySkillFile) ? readFileSync(memorySkillFile, "utf8") : undefined,
    discordEventsWebhook: env.DISCORD_EVENTS_DAILY_WEBHOOK || undefined,
    skills: SKILLS.flatMap((name) => {
      const file = new URL(`./${name}.md`, import.meta.url);
      return existsSync(file) ? [{ name, text: readFileSync(file, "utf8") }] : [];
    }),
  };
}

function log(message: string, fields: Record<string, unknown> = {}): void {
  console.log(JSON.stringify({ time: new Date().toISOString(), message, ...fields }));
}

// --- Linear ----------------------------------------------------------------------------------------------------------

/** A client-credentials token of the app Elysium: the app as actor, 30 days, no refresh; one for every Canvas */
export async function linearToken(config: Config["linear"]): Promise<string> {
  const response = await fetch(config.tokenUrl, {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "client_credentials",
      scope: LINEAR_SCOPES,
      client_id: config.clientId,
      client_secret: config.clientSecret,
    }),
  });
  const body = (await response.json().catch(() => ({}))) as { access_token?: string; error?: string };
  if (!response.ok || !body.access_token) {
    throw new Error(`Linear gave no token: ${response.status} ${body.error ?? ""} (is LINEAR_CLIENT_SECRET current?)`);
  }
  return body.access_token;
}

// --- A Canvas --------------------------------------------------------------------------------------------------------

export class Canvas {
  target: Target;
  constructor(target: Target) {
    this.target = target;
  }

  async call(method: string, path: string, body?: unknown): Promise<{ status: number; body: any }> {
    const response = await fetch(`${this.target.url}/api${path}`, {
      method,
      headers: { "Content-Type": "application/json", "X-Session-API-Key": this.target.key },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const text = await response.text();
    let parsed: unknown = text;
    try {
      parsed = text ? JSON.parse(text) : null;
    } catch {
      // not JSON: as it is
    }
    return { status: response.status, body: parsed };
  }

  /** call(), failing on a status that isn't 2xx */
  async ok(method: string, path: string, what: string, body?: unknown): Promise<any> {
    const result = await this.call(method, path, body);
    if (result.status < 200 || result.status >= 300) {
      throw new Error(`${this.target.name}: ${what}: HTTP ${result.status} ${JSON.stringify(result.body)}`);
    }
    return result.body;
  }

  /** A file into the Canvas' filesystem, at an absolute path, replacing what's there */
  async upload(path: string, content: string, what: string): Promise<void> {
    const form = new FormData();
    form.append("file", new Blob([content], { type: "text/markdown" }), path.split("/").pop());
    const response = await fetch(`${this.target.url}/api/file/upload?path=${encodeURIComponent(path)}`, {
      method: "POST",
      headers: { "X-Session-API-Key": this.target.key },
      body: form,
    });
    if (!response.ok) throw new Error(`${this.target.name}: ${what}: HTTP ${response.status} ${await response.text()}`);
  }
}

/** Secrets that earlier runs set, and this one removes */
export const RETIRED_SECRETS = ["GIT_AUTHOR_NAME", "GIT_COMMITTER_NAME", "GIT_AUTHOR_EMAIL", "GIT_COMMITTER_EMAIL"];

/** The Discord webhook of the team's automation "Daily event summary", whose prompt names it */
export const DISCORD_EVENTS_SECRET = "DISCORD_EVENTS_DAILY_WEBHOOK";

/** Everything above into one Canvas; what it set, for the log */
export async function settle(canvas: Canvas, config: Config, linear: string): Promise<string[]> {
  const done: string[] = [];
  const { litellm, github } = config;

  // The LLMs: a profile each, written anew; the default one active only where the Canvas has none active, or one it no
  // longer has, so the model a person chose stays. Then an agent profile using it (a new Canvas' server makes "default"
  // itself)
  for (const llm of litellm.profiles) {
    await canvas.ok("POST", `/profiles/${encodeURIComponent(llm.name)}`, `LLM profile ${llm.name}`, {
      llm: { model: llm.model, base_url: litellm.url, api_key: litellm.key, usage_id: "default" },
    });
  }
  done.push(`LLMs ${litellm.profiles.map((p) => p.name).join(", ")}`);
  const llms = await canvas.ok("GET", "/profiles", "LLM profiles");
  const active = llms?.active_profile;
  if (!active || !(llms?.profiles ?? []).some((p: any) => p.name === active)) {
    await canvas.ok("POST", `/profiles/${encodeURIComponent(litellm.active)}/activate`, "LLM profile activation");
    done.push(`LLM ${litellm.active} active`);
  }

  const settings = await canvas.ok("GET", "/settings", "settings");
  if (!settings?.active_agent_profile_id) {
    const profiles = await canvas.ok("GET", "/agent-profiles", "agent profiles");
    let id = (profiles?.profiles ?? []).find((p: any) => p.name === "default")?.id ??
      (profiles?.profiles ?? []).find((p: any) => p.profile?.name === "default")?.profile?.id;
    if (!id) {
      const created = await canvas.ok("POST", "/agent-profiles/default", "agent profile", {
        schema_version: 4,
        agent_kind: "openhands",
        name: "default",
        llm_profile_ref: litellm.active,
      });
      id = created?.id ?? created?.profile?.id;
    }
    await canvas.ok("POST", `/agent-profiles/${id}/activate`, "agent profile activation");
    done.push("agent profile");
  }

  // Exported to every agent. Canvas hides a secret's value wherever it appears in what an agent says, so only what's
  // secret: the git identity was one too, and every "Elysium" in a reply read <secret-hidden>. It's the pod's
  // /etc/gitconfig now (infra/elysium/factory/canvas/main.tf), and the old secrets are removed
  const secrets: [string, string, string][] = [
    ["GITHUB_TOKEN", github.token, `GitHub token of ${github.login} (Elysium): push, pull requests, issues and workflows on all of ogrodje`],
  ];
  if (config.previews) {
    secrets.push(
      ["PREVIEWS_URL", config.previews.url, "Elysium's previews' manager, for MetaOS' preview/preview.sh (up, ls, logs, down)"],
      ["PREVIEWS_TOKEN", config.previews.token, "The previews' manager's token, with PREVIEWS_URL"],
    );
  }
  if (config.discordEventsWebhook) {
    secrets.push([DISCORD_EVENTS_SECRET, config.discordEventsWebhook,
      "Discord webhook the automation Daily event summary posts today's events to; never anything else"]);
  }
  for (const [name, value, description] of secrets) {
    await canvas.ok("PUT", "/settings/secrets", `secret ${name}`, { name, value, description });
  }
  done.push(`secrets ${secrets.map(([n]) => n).join(", ")}`);
  // Without a webhook in the cluster, none in the Canvas either: emptying it there stops the summary posting
  const retired = config.discordEventsWebhook ? RETIRED_SECRETS : [...RETIRED_SECRETS, DISCORD_EVENTS_SECRET];
  for (const name of retired) {
    const removed = await canvas.call("DELETE", `/settings/secrets/${name}`);
    if (removed.status !== 404 && (removed.status < 200 || removed.status >= 300)) {
      throw new Error(`${canvas.target.name}: removing secret ${name}: HTTP ${removed.status} ${JSON.stringify(removed.body)}`);
    }
  }

  // MCP servers: updated if the Canvas has them, added if not
  const servers: [string, string, string | null][] = [
    ["github", github.mcpUrl, github.token],
    ["linear", config.linear.mcpUrl, linear],
  ];
  if (config.metaosMcpUrl) servers.push(["metaos", config.metaosMcpUrl, null]);
  if (config.sentryMcpUrl) servers.push(["sentry", config.sentryMcpUrl, null]);
  if (config.fencer) servers.push(["fencer", config.fencer.mcpUrl, config.fencer.token]);
  for (const [name, url, token] of servers) {
    const body = {
      url,
      transport: "http",
      enabled: true,
      auth: token ? { strategy: "bearer", value: token } : { strategy: "none" },
    };
    const patched = await canvas.call("PATCH", `/settings/mcp/${name}`, body);
    if (patched.status === 404) await canvas.ok("POST", `/settings/mcp/${name}`, `MCP server ${name}`, body);
    else if (patched.status < 200 || patched.status >= 300) {
      throw new Error(`${canvas.target.name}: MCP server ${name}: HTTP ${patched.status} ${JSON.stringify(patched.body)}`);
    }
  }
  done.push(`MCP ${servers.map(([n]) => n).join(", ")}`);

  // Memory and Elysium's skills: user skills, which every new conversation loads, always in its context, as they have
  // no triggers. The skills are ours and written again; the memory's index is the agents', so only made where there's none
  const own = config.skills ?? [];
  if (!config.memorySkill && !own.length) return done;
  const home = (await canvas.ok("GET", "/file/home", "home"))?.home;
  if (!home) throw new Error(`${canvas.target.name}: home: no home directory`);
  const absolute = (text: string) => text.replaceAll("~/", `${home}/`);
  const skills = `${home}/.openhands/skills`;
  const query = (path: string) => `?path=${encodeURIComponent(path)}`;

  for (const skill of own) await canvas.upload(`${skills}/${skill.name}.md`, absolute(skill.text), `skill ${skill.name}`);
  if (own.length) done.push(`skills ${own.map((s) => s.name).join(", ")}`);

  if (config.memorySkill) {
    await canvas.ok("POST", `/file/create_directory${query(`${home}/.openhands/memory`)}`, "memory's directory");
    await canvas.upload(`${skills}/${MEMORY_SKILL}.md`, absolute(config.memorySkill), "memory skill");
    const index = `${skills}/${MEMORY_SKILL}-index.md`;
    const found = await canvas.call("GET", `/file/download${query(index)}`);
    if (found.status === 404) {
      await canvas.upload(index, absolute(MEMORY_INDEX), "memory index");
      done.push("memory, with a new index");
    } else if (found.status < 200 || found.status >= 300) {
      throw new Error(`${canvas.target.name}: memory index: HTTP ${found.status} ${JSON.stringify(found.body)}`);
    } else {
      done.push("memory");
    }
  }
  return done;
}

/** Every Canvas, each on its own: one that fails doesn't stop the others, but fails the run */
export async function run(config: Config): Promise<boolean> {
  const linear = await linearToken(config.linear);
  let ok = true;
  for (const target of config.canvases) {
    try {
      const done = await settle(new Canvas(target), config, linear);
      log("settled", { canvas: target.name, done });
    } catch (error) {
      ok = false;
      log("failed", { canvas: target.name, error: String(error) });
    }
  }
  log("Linear's token lasts 30 days", { until: new Date(Date.now() + 30 * 86_400_000).toISOString().slice(0, 10) });
  return ok;
}

if (import.meta.main) {
  const ok = await run(configFromEnv(process.env)).catch((e) => {
    log("failed", { error: String(e) });
    return false;
  });
  process.exit(ok ? 0 : 1);
}
