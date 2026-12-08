// Elysium's bridge from Linear, GitHub and Discord to Agent Canvas (infra/elysium/README.md, "The bridge"), what Cyrus
// is on nuc8. Two ways in, and Discord's (the sixth, below):
//
// - Linear: someone delegates an issue to Elysium or mentions it, and Linear sends an agent session event. The bridge
//   starts a conversation for it in that person's own Canvas, and reports back to the session: a thought at once, each
//   of the agent's steps as an action, its last message as the response. A reply in the session goes to the same
//   conversation; Stop interrupts it.
// - GitHub: someone mentions @elysium-og on a pull request (a comment, a review, a review comment) or requests changes
//   on one Elysium opened. The bridge reacts with 👀, continues the conversation the pull request came from if it's in
//   that person's Canvas, or starts one there, and posts the agent's last message on the pull request.
//
// And a third thing: MetaOS' MCP server for the Canvases' agents, at /mcp/metaos inside the cluster only, which the
// bridge passes on to with a token of Elysium's own service account (Keycloak's client elysium), new before the last
// runs out: so no agent holds a MetaOS credential, and none runs out under a long conversation. Sentry's, likewise, at
// /mcp/sentry, with a Sentry personal token "Elysium Canvas MCP" (organization ogrodje), which acts as its owner.
//
// And a fourth: a pull request of MetaOS' merged or closed, from the same webhook, is its branch's preview done with,
// which the previews' manager (elysium/previews) is told, so it's stopped and cleared.
//
// And a fifth: Sentry's issues as Linear's, and back (sentry-issues.ts): Sentry's webhooks at /sentry/webhook, Linear's
// issue changes through the same webhook as its agent sessions, and GitHub's deploys (workflow_run) through the org's.
// Elysium looks into each new one in the team's Canvas, and says what it found on the Linear issue.
//
// And a sixth: Discord (discord.ts), over its Gateway alone, so with no address of its own. `/elysium task` or a new post
// in the tasks forum starts a conversation in the asker's Canvas, by their Discord ID; its thread gets one status
// message, edited as the agent works, with Stop, then the agent's last message; a reply in the thread goes to the same
// conversation. `/elysium status` and `/elysium previews` say what's running, and the deploys, new Sentry issues and
// Elysium's looks into them are posted to a channel of their own.
//
// Only for the people in FACTORY_USERS, each in their own Canvas, with its agent profile (its LLM, MCP servers and
// secrets, so their accounts): someone else's request runs nowhere, and never in the team's. A session on an issue
// Elysium worked on before is a fork of that conversation, so it goes on with what it learned. The bridge keeps no state
// of its own: a conversation's ID is its Linear session's, and its tags say which issue, pull request and Discord thread
// it's on, so a restart picks up the running ones again from Canvas (resumeRunning). This file, sentry-issues.ts and
// discord.ts, Node's own modules only, run as TypeScript by Node itself, so they need no build: Terraform puts them into
// a ConfigMap (infra/elysium/factory/linear-bridge.tf).

import { createHmac, randomUUID, timingSafeEqual } from "node:crypto";
import { createServer } from "node:http";
import type { IncomingMessage, Server, ServerResponse } from "node:http";
import {
  analysisPrompt,
  deployedSha,
  LinearIssues,
  SentryApi,
  SentryIssues,
  sentryIssuesConfigFromEnv,
  verifySentry,
} from "./sentry-issues.ts";
import type { LinearIssue, SentryIssue, SentryIssueEvent, SentryIssuesConfig } from "./sentry-issues.ts";
import {
  actionRow,
  button,
  ButtonStyle,
  Callback,
  codeSpan,
  container,
  CONTENT_LIMIT,
  Discord,
  EPHEMERAL,
  Gateway,
  Intents,
  InteractionType,
  IS_COMPONENTS_V2,
  linkButton,
  separator,
  splitText,
  text,
} from "./discord.ts";
import type { Component, DiscordApi, MessageBody } from "./discord.ts";

// --- Configuration ---------------------------------------------------------------------------------------------------

/** One Canvas: the team's, or a person's (infra/elysium/factory: one per FACTORY_USERS entry, and the team's). */
export interface CanvasTarget {
  name: string;
  /** Its API inside the cluster, e.g. http://canvas-oto.factory.svc.cluster.local:8000 */
  url: string;
  key: string;
  /** Canvas as its people open it, for links to its conversations, e.g. https://agent-oto.ogrodje.dev/canvas */
  publicUrl: string;
  /** Whose Canvas it is, by Linear email, GitHub login and Discord user ID: their requests run here. The team's has none */
  emails: string[];
  github: string[];
  discord: string[];
}

export interface Config {
  port: number;
  linearWebhookSecret: string;
  linearClientId: string;
  linearClientSecret: string;
  /** GitHub's side, off without them: the org webhook's secret, and Elysium's token (elysium-og's) to answer with */
  githubWebhookSecret?: string;
  githubToken?: string;
  /** Elysium on GitHub, whom a mention asks */
  githubLogin: string;
  canvases: CanvasTarget[];
  /** MetaOS' MCP server and Elysium's service account in its Keycloak; the /mcp/metaos route is off without them */
  metaos?: MetaOSConfig;
  /** Sentry's MCP server and Elysium's token there; the /mcp/sentry route is off without them */
  sentry?: SentryConfig;
  /** The previews' manager (elysium/previews), told when a pull request of MetaOS' closes, so its preview is cleared */
  previews?: { url: string; token: string };
  /** Sentry's issues as Linear's, and back (sentry-issues.ts); the /sentry/webhook route is off without it */
  sentryIssues?: SentryIssuesConfig;
  /** Elysium's Discord bot; off without its token */
  discord?: DiscordConfig;
  /** Hard cost ceiling of one conversation, in USD */
  maxBudgetPerRun: number;
  /** Hard cost ceiling of Elysium's look into a new Sentry issue, in USD */
  maxBudgetPerAnalysis: number;
  pollMs: number;
}

export interface SentryConfig {
  /** e.g. https://mcp.sentry.dev/mcp/ogrodje, the organization's */
  mcpUrl: string;
  /** A personal token of Sentry's, e.g. sntryu_... */
  token: string;
}

export interface DiscordConfig {
  token: string;
  /** The guild (server) its commands are in, and whose messages it reads */
  guildId: string;
  /** The forum whose posts are tasks, where `/elysium task` makes its posts; without it, only replies and status */
  tasksChannelId?: string;
  /** Where deploys, new Sentry issues and Elysium's looks into them are posted; nothing is, without it */
  notifyChannelId?: string;
  /** The Linear team whose identifiers (e.g. OG-123) a task may name, to go on from earlier work on the issue */
  linearTeam: string;
  /** The deploy whose runs are posted: this workflow, on this branch of this repository */
  deploy: { repo: string; workflow: string; branch: string };
}

export interface MetaOSConfig {
  /** e.g. https://ogrodje.si/mcp */
  mcpUrl: string;
  /** Keycloak's token endpoint, e.g. https://metaos-auth.ogrodje.si/realms/metaos/protocol/openid-connect/token */
  tokenUrl: string;
  clientId: string;
  clientSecret: string;
}

export function configFromEnv(env: NodeJS.ProcessEnv): Config {
  const need = (name: string): string => {
    const value = env[name];
    if (!value) throw new Error(`${name} is not set`);
    return value;
  };
  return {
    port: Number(env.PORT ?? 8080),
    linearWebhookSecret: need("LINEAR_WEBHOOK_SECRET"),
    linearClientId: need("LINEAR_CLIENT_ID"),
    linearClientSecret: need("LINEAR_CLIENT_SECRET"),
    githubWebhookSecret: env.GITHUB_WEBHOOK_SECRET || undefined,
    githubToken: env.GITHUB_TOKEN || undefined,
    githubLogin: env.GITHUB_LOGIN ?? "elysium-og",
    // [{name, url, key, publicUrl, emails, github, discord}], from Terraform (infra/elysium/factory/linear-bridge.tf)
    canvases: (JSON.parse(need("CANVASES")) as CanvasTarget[]).map((c) => ({
      ...c,
      url: c.url.replace(/\/$/, ""),
      publicUrl: c.publicUrl.replace(/\/$/, ""),
      emails: c.emails.map((e) => e.toLowerCase()),
      github: (c.github ?? []).map((l) => l.toLowerCase()),
      discord: (c.discord ?? []).filter((id) => id),
    })),
    metaos:
      env.METAOS_MCP_URL && env.METAOS_TOKEN_URL && env.METAOS_CLIENT_ID && env.METAOS_CLIENT_SECRET
        ? {
            mcpUrl: env.METAOS_MCP_URL,
            tokenUrl: env.METAOS_TOKEN_URL,
            clientId: env.METAOS_CLIENT_ID,
            clientSecret: env.METAOS_CLIENT_SECRET,
          }
        : undefined,
    sentry: env.SENTRY_MCP_URL && env.SENTRY_MCP_TOKEN ? { mcpUrl: env.SENTRY_MCP_URL, token: env.SENTRY_MCP_TOKEN } : undefined,
    previews: env.PREVIEWS_URL && env.PREVIEWS_TOKEN ? { url: env.PREVIEWS_URL, token: env.PREVIEWS_TOKEN } : undefined,
    sentryIssues: sentryIssuesConfigFromEnv(env),
    discord: env.DISCORD_BOT_TOKEN
      ? {
          token: env.DISCORD_BOT_TOKEN,
          guildId: need("DISCORD_GUILD_ID"),
          tasksChannelId: env.DISCORD_TASKS_CHANNEL_ID || undefined,
          notifyChannelId: env.DISCORD_NOTIFY_CHANNEL_ID || undefined,
          linearTeam: env.LINEAR_TEAM ?? "OG",
          deploy: {
            repo: env.DEPLOY_REPO ?? "ogrodje/metaos",
            workflow: env.DEPLOY_WORKFLOW ?? "Build and Deploy",
            branch: env.DEPLOY_BRANCH ?? "master",
          },
        }
      : undefined,
    maxBudgetPerRun: Number(env.MAX_BUDGET_PER_RUN ?? 10),
    maxBudgetPerAnalysis: Number(env.MAX_BUDGET_PER_ANALYSIS ?? 3),
    pollMs: Number(env.POLL_MS ?? 3000),
  };
}

function log(message: string, fields: Record<string, unknown> = {}): void {
  console.log(JSON.stringify({ time: new Date().toISOString(), message, ...fields }));
}

function hmacMatches(rawBody: Buffer, given: string, secret: string, prefix = ""): boolean {
  const expected = Buffer.from(prefix + createHmac("sha256", secret).update(rawBody).digest("hex"));
  const actual = Buffer.from(given);
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}

// --- Linear's webhook ------------------------------------------------------------------------------------------------

/** The parts of Linear's AgentSessionEventWebhookPayload the bridge reads (@linear/sdk, webhooks). */
export interface AgentSessionEvent {
  type: string;
  action: string;
  webhookId: string;
  webhookTimestamp: number;
  promptContext?: string | null;
  agentSession: {
    id: string;
    url?: string | null;
    /** Who delegated the issue or wrote the comment that mentions Elysium */
    creator?: { id: string; name: string; email: string } | null;
    issue?: { id: string; identifier: string; title: string; url: string } | null;
  };
  agentActivity?: { id?: string; content?: { type?: string; body?: string } | null; signal?: string | null } | null;
}

/** The parts of Linear's data webhook for an issue (type `Issue`) the bridge reads: which issue, and what changed. */
export interface LinearIssueEvent {
  type: "Issue";
  action: string;
  webhookTimestamp: number;
  data?: { id?: string; stateId?: string };
  updatedFrom?: Record<string, unknown>;
}

/**
 * What a Linear event is, to do it once though Linear retries it: its session, what happened, and for a reply its
 * activity. Not its `webhookId`, which is the webhook's, the same in every delivery.
 */
export function linearEventKey(event: AgentSessionEvent): string {
  return `linear:${event.action}:${event.agentSession.id}:${event.agentActivity?.id ?? ""}`;
}

/** Linear signs the raw body with HMAC-SHA256, as hex, in `linear-signature`; the timestamp must be within a minute. */
export function verifyWebhook(rawBody: Buffer, signature: string | undefined, secret: string, now = Date.now()): boolean {
  if (!signature || !hmacMatches(rawBody, signature, secret)) return false;
  let timestamp: unknown;
  try {
    timestamp = JSON.parse(rawBody.toString("utf8")).webhookTimestamp;
  } catch {
    return false;
  }
  return typeof timestamp === "number" && Number.isFinite(timestamp) && Math.abs(now - timestamp) <= 60_000;
}

// --- Linear's API, as the app Elysium --------------------------------------------------------------------------------

/** Elysium's install in Linear: the same in every token (elysium/canvas-settings', the justfile's) */
export const LINEAR_SCOPES = "read,write,app:assignable,app:mentionable";

/** A Linear agent activity's content: https://linear.app/developers/agent-interaction */
export type ActivityContent =
  | { type: "thought"; body: string }
  | { type: "action"; action: string; parameter: string; result?: string }
  | { type: "response"; body: string }
  | { type: "error"; body: string }
  | { type: "elicitation"; body: string };

export class Linear {
  #config: Config;
  #token: string | undefined;
  #expiresAt = 0;

  constructor(config: Config) {
    this.#config = config;
  }

  /**
   * A client-credentials token (the app as actor, 30 days), renewed a day before it ends. Its scopes are Elysium's
   * install: with app:assignable and app:mentionable, Linear makes it an Agent, which can be delegated issues and
   * mentioned. Every token is asked for with the same ones (LINEAR_SCOPES), as Linear doesn't change an install's scopes.
   */
  async #accessToken(): Promise<string> {
    if (this.#token && Date.now() < this.#expiresAt - 86_400_000) return this.#token;
    const response = await fetch("https://api.linear.app/oauth/token", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "client_credentials",
        scope: LINEAR_SCOPES,
        client_id: this.#config.linearClientId,
        client_secret: this.#config.linearClientSecret,
      }),
    });
    const body = (await response.json()) as { access_token?: string; expires_in?: number; error?: string };
    if (!response.ok || !body.access_token) throw new Error(`Linear token: ${response.status} ${body.error ?? ""}`);
    this.#token = body.access_token;
    this.#expiresAt = Date.now() + (body.expires_in ?? 86_400) * 1000;
    return this.#token;
  }

  async graphql<T>(query: string, variables: Record<string, unknown>, retried = false): Promise<T> {
    const response = await fetch("https://api.linear.app/graphql", {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${await this.#accessToken()}` },
      body: JSON.stringify({ query, variables }),
    });
    if (response.status === 401 && !retried) {
      this.#token = undefined;
      return this.graphql(query, variables, true);
    }
    const body = (await response.json()) as { data?: T; errors?: { message: string }[] };
    if (!response.ok || body.errors?.length) {
      throw new Error(`Linear: ${response.status} ${(body.errors ?? []).map((e) => e.message).join("; ")}`);
    }
    return body.data as T;
  }

  async activity(sessionId: string, content: ActivityContent, ephemeral = false): Promise<void> {
    await this.graphql(
      `mutation($input: AgentActivityCreateInput!) { agentActivityCreate(input: $input) { success } }`,
      { input: { agentSessionId: sessionId, content, ...(ephemeral ? { ephemeral } : {}) } },
    );
  }

  /** The link on the session to its conversation in Canvas. */
  async link(sessionId: string, url: string): Promise<void> {
    await this.graphql(
      `mutation($id: String!, $input: AgentSessionUpdateInput!) { agentSessionUpdate(id: $id, input: $input) { success } }`,
      { id: sessionId, input: { externalUrls: [{ label: "Open in Elysium", url }] } },
    );
  }

  async comment(issueId: string, body: string): Promise<void> {
    await this.graphql(`mutation($input: CommentCreateInput!) { commentCreate(input: $input) { success } }`, {
      input: { issueId, body },
    });
  }

  /** As Linear asks of agents: an issue not yet started, completed or canceled moves to the team's first started state. */
  async markStarted(issueId: string): Promise<void> {
    const data = await this.graphql<{
      issue: { state: { type: string }; team: { states: { nodes: { id: string; position: number }[] } } };
    }>(
      `query($id: String!) { issue(id: $id) { state { type } team { states(filter: { type: { eq: "started" } }) {
         nodes { id position } } } } }`,
      { id: issueId },
    );
    if (["started", "completed", "canceled"].includes(data.issue.state.type)) return;
    const first = [...data.issue.team.states.nodes].sort((a, b) => a.position - b.position)[0];
    if (!first) return;
    await this.graphql(
      `mutation($id: String!, $stateId: String!) { issueUpdate(id: $id, input: { stateId: $stateId }) { success } }`,
      { id: issueId, stateId: first.id },
    );
  }
}

// --- GitHub's webhook ------------------------------------------------------------------------------------------------

/** GitHub signs the raw body with HMAC-SHA256 too, as `sha256=<hex>` in `x-hub-signature-256`. */
export function verifyGitHub(rawBody: Buffer, signature: string | undefined, secret: string): boolean {
  return !!signature && hmacMatches(rawBody, signature, secret, "sha256=");
}

/** Someone asking Elysium for something on a pull request. */
export interface GitHubRequest {
  delivery: string;
  /** owner/name */
  repo: string;
  number: number;
  /** Who asked, by GitHub login */
  author: string;
  kind: "comment" | "review" | "review comment";
  body: string;
  url: string;
  /** What to react 👀 to (a review has no reactions) */
  reaction?: { on: "issue" | "pull"; id: number };
  /** A review comment's place */
  path?: string;
  line?: number | null;
  diffHunk?: string;
}

// The parts of GitHub's issue_comment, pull_request_review and pull_request_review_comment payloads the bridge reads
interface GitHubUser {
  login: string;
  type?: string;
}
interface GitHubPayload {
  action?: string;
  sender?: GitHubUser;
  repository?: { full_name: string };
  issue?: { number: number; pull_request?: unknown };
  pull_request?: { number: number; user?: GitHubUser };
  comment?: {
    id: number;
    body?: string | null;
    html_url: string;
    path?: string;
    line?: number | null;
    original_line?: number | null;
    diff_hunk?: string;
  };
  review?: { body?: string | null; state?: string; html_url: string };
}

/**
 * Whether a GitHub event asks Elysium for something: a comment, review or review comment that mentions it (by its
 * login, as a word), or changes requested on a pull request it opened. Never its own, nor a bot's.
 */
export function requestOf(event: string, delivery: string, payload: GitHubPayload, elysium: string): GitHubRequest | null {
  const sender = payload.sender;
  const repo = payload.repository?.full_name;
  if (!sender || !repo || sender.type === "Bot" || sender.login.toLowerCase() === elysium.toLowerCase()) return null;
  const login = elysium.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const mentions = (body: string | null | undefined) => new RegExp(`(^|[^\\w-])@${login}(?![\\w-])`, "i").test(body ?? "");
  const asked = { delivery, repo, author: sender.login };

  if (event === "issue_comment") {
    const { issue, comment } = payload;
    if (payload.action !== "created" || !issue?.pull_request || !comment || !mentions(comment.body)) return null;
    return {
      ...asked,
      number: issue.number,
      kind: "comment",
      body: comment.body ?? "",
      url: comment.html_url,
      reaction: { on: "issue", id: comment.id },
    };
  }
  if (event === "pull_request_review") {
    const { review, pull_request: pr } = payload;
    if (payload.action !== "submitted" || !review || !pr) return null;
    const onElysiums = pr.user?.login.toLowerCase() === elysium.toLowerCase();
    if (!mentions(review.body) && !(onElysiums && review.state?.toLowerCase() === "changes_requested")) return null;
    return { ...asked, number: pr.number, kind: "review", body: review.body ?? "", url: review.html_url };
  }
  if (event === "pull_request_review_comment") {
    const { comment, pull_request: pr } = payload;
    if (payload.action !== "created" || !comment || !pr || !mentions(comment.body)) return null;
    return {
      ...asked,
      number: pr.number,
      kind: "review comment",
      body: comment.body ?? "",
      url: comment.html_url,
      reaction: { on: "pull", id: comment.id },
      path: comment.path,
      line: comment.line ?? comment.original_line ?? null,
      diffHunk: comment.diff_hunk,
    };
  }
  return null;
}

// --- GitHub's API, as elysium-og -------------------------------------------------------------------------------------

export interface PullRequest {
  number: number;
  title: string;
  html_url: string;
  user: { login: string };
  head: { ref: string; repo: { full_name: string } | null };
  base: { repo: { full_name: string } };
  merged?: boolean;
  merge_commit_sha?: string | null;
}

export class GitHub {
  #token: string;

  constructor(token: string) {
    this.#token = token;
  }

  async #request<T>(method: string, path: string, body?: unknown): Promise<T> {
    const response = await fetch(`https://api.github.com${path}`, {
      method,
      headers: {
        Accept: "application/vnd.github+json",
        Authorization: `Bearer ${this.#token}`,
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "elysium-bridge",
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (!response.ok) throw new Error(`GitHub ${method} ${path}: ${response.status} ${await response.text()}`);
    const text = await response.text();
    return (text ? JSON.parse(text) : null) as T;
  }

  pullRequest(repo: string, number: number): Promise<PullRequest> {
    return this.#request("GET", `/repos/${repo}/pulls/${number}`);
  }

  /** Whether `head` has `base`: GitHub's `ahead` or `identical` */
  compare(repo: string, base: string, head: string): Promise<{ status: string }> {
    return this.#request("GET", `/repos/${repo}/compare/${base}...${head}`);
  }

  async react(repo: string, on: "issue" | "pull", commentId: number, content = "eyes"): Promise<void> {
    await this.#request("POST", `/repos/${repo}/${on === "issue" ? "issues" : "pulls"}/comments/${commentId}/reactions`, {
      content,
    });
  }

  async comment(repo: string, number: number, body: string): Promise<void> {
    await this.#request("POST", `/repos/${repo}/issues/${number}/comments`, { body });
  }
}

// --- Previews --------------------------------------------------------------------------------------------------------

/**
 * The branch whose pull request was merged or closed, if it's MetaOS' own (not a fork's, whose branch names aren't
 * ours): its preview is done with (elysium/previews).
 */
export function closedBranch(event: string, payload: Record<string, any>): string | null {
  if (event !== "pull_request" || payload.action !== "closed") return null;
  const pr = payload.pull_request;
  if (payload.repository?.full_name !== "ogrodje/metaos" || pr?.head?.repo?.full_name !== "ogrodje/metaos") return null;
  return pr.head.ref ?? null;
}

export async function previewsDone(previews: { url: string; token: string }, branch: string): Promise<void> {
  const response = await fetch(`${previews.url}/closed`, {
    method: "POST",
    headers: { Authorization: `Bearer ${previews.token}`, "Content-Type": "application/json" },
    body: JSON.stringify({ branch }),
  });
  const body = (await response.json().catch(() => ({}))) as { down?: number[]; error?: string };
  if (!response.ok) throw new Error(`previews: ${response.status} ${body.error ?? ""}`);
  if (body.down?.length) log("previews done with", { branch, slots: body.down });
}

// --- MetaOS' MCP server, as Elysium's service account ----------------------------------------------------------------

/** What of an MCP request and response is passed on (Streamable HTTP): not the agent's own Authorization, if any */
const MCP_REQUEST_HEADERS = ["content-type", "accept", "mcp-session-id", "mcp-protocol-version", "last-event-id"];
const MCP_RESPONSE_HEADERS = ["content-type", "mcp-session-id", "cache-control"];

export class MetaOS {
  #config: MetaOSConfig;
  #token: string | undefined;
  #expiresAt = 0;

  constructor(config: MetaOSConfig) {
    this.#config = config;
  }

  /** A client-credentials token of Keycloak's client elysium, new a minute before the last one runs out. */
  async #accessToken(): Promise<string> {
    if (this.#token && Date.now() < this.#expiresAt - 60_000) return this.#token;
    const response = await fetch(this.#config.tokenUrl, {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        grant_type: "client_credentials",
        client_id: this.#config.clientId,
        client_secret: this.#config.clientSecret,
      }),
    });
    const body = (await response.json()) as { access_token?: string; expires_in?: number; error?: string };
    if (!response.ok || !body.access_token) throw new Error(`MetaOS token: ${response.status} ${body.error ?? ""}`);
    this.#token = body.access_token;
    this.#expiresAt = Date.now() + (body.expires_in ?? 300) * 1000;
    return this.#token;
  }

  /** The agent's MCP request, on to MetaOS with the token; its answer back as it comes, a stream of events too. */
  async proxy(request: IncomingMessage, response: ServerResponse, body: Buffer, retried = false): Promise<void> {
    const upstream = await fetch(this.#config.mcpUrl, mcpRequest(request, body, `Bearer ${await this.#accessToken()}`));
    // A token MetaOS turned down (e.g. Keycloak's keys rotated): once more with a new one
    if (upstream.status === 401 && !retried) {
      await upstream.body?.cancel();
      this.#token = undefined;
      return this.proxy(request, response, body, true);
    }
    await relay(upstream, response);
  }
}

// --- Sentry's MCP server, with Elysium's Sentry token ----------------------------------------------------------------

export class Sentry {
  #config: SentryConfig;

  constructor(config: SentryConfig) {
    this.#config = config;
  }

  /**
   * The agent's MCP request, on to Sentry's hosted server with Elysium's token as `Sentry-Bearer`: Sentry keeps
   * `Bearer` for its own OAuth's tokens, and passes this one on to its API as it is. It doesn't run out.
   */
  async proxy(request: IncomingMessage, response: ServerResponse, body: Buffer): Promise<void> {
    await relay(await fetch(this.#config.mcpUrl, mcpRequest(request, body, `Sentry-Bearer ${this.#config.token}`)), response);
  }
}

/** The agent's MCP request as it's passed on: its MCP headers, but the bridge's Authorization in place of its own */
function mcpRequest(request: IncomingMessage, body: Buffer, authorization: string): RequestInit {
  const headers: Record<string, string> = { Authorization: authorization };
  for (const name of MCP_REQUEST_HEADERS) {
    const value = header(request, name);
    if (value) headers[name] = value;
  }
  const method = request.method ?? "GET";
  return { method, headers, body: ["GET", "HEAD", "DELETE"].includes(method) ? undefined : body };
}

/** The answer back to the agent as it comes, a stream of events too, with MCP's own headers only */
async function relay(upstream: Response, response: ServerResponse): Promise<void> {
  const out: Record<string, string> = {};
  for (const name of MCP_RESPONSE_HEADERS) {
    const value = upstream.headers.get(name);
    if (value) out[name] = value;
  }
  response.writeHead(upstream.status, out);
  if (upstream.body) for await (const chunk of upstream.body) response.write(chunk);
  response.end();
}

// --- Canvas' API -----------------------------------------------------------------------------------------------------

export interface CanvasEvent {
  id: string;
  kind: string;
  timestamp: string;
  source?: string;
  tool_name?: string;
  summary?: string | null;
  key?: string;
  value?: unknown;
  llm_message?: { role: string; content: { type: string; text?: string }[] };
  error?: string;
  detail?: string;
}

export interface Conversation {
  id: string;
  execution_status: string;
  title?: string | null;
  tags?: Record<string, string>;
}

/**
 * A conversation's title as Canvas takes it: 200 characters at most, counted as Python counts them (code points), or
 * it refuses the conversation (422). A Linear issue's title is up to 255, a Sentry issue's longer, so it's cut short.
 */
export function canvasTitle(title: string): string {
  const characters = [...title];
  return characters.length <= 200 ? title : `${characters.slice(0, 199).join("")}…`;
}

export class Canvas {
  readonly target: CanvasTarget;
  #maxBudgetPerRun: number;

  constructor(target: CanvasTarget, maxBudgetPerRun: number) {
    this.target = target;
    this.#maxBudgetPerRun = maxBudgetPerRun;
  }

  async #request<T>(method: string, path: string, body?: unknown): Promise<{ status: number; body: T }> {
    const response = await fetch(`${this.target.url}/api${path}`, {
      method,
      headers: { "Content-Type": "application/json", "X-Session-API-Key": this.target.key },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    const text = await response.text();
    return { status: response.status, body: (text ? JSON.parse(text) : null) as T };
  }

  async #ok<T>(method: string, path: string, body?: unknown): Promise<T> {
    const result = await this.#request<T>(method, path, body);
    if (result.status >= 300) {
      throw new Error(`Canvas ${this.target.name} ${method} ${path}: ${result.status} ${JSON.stringify(result.body)}`);
    }
    return result.body;
  }

  /** The conversation, or null if Canvas has none with this ID. */
  async conversation(id: string): Promise<Conversation | null> {
    const result = await this.#request<Conversation>("GET", `/conversations/${id}`);
    if (result.status === 404) return null;
    if (result.status >= 300) throw new Error(`Canvas GET conversation: ${result.status}`);
    return result.body;
  }

  /**
   * A new conversation with Canvas' active agent profile, so with its LLM and MCP servers, under `id`, and its secrets
   * (Settings > Secrets), as Canvas' UI gives them: each by reference, which the agent-server looks up itself when the
   * agent needs it (a LookupSecret), so their values never pass through here.
   */
  async start(id: string, prompt: string, title: string, tags: Record<string, string>, budget?: number): Promise<void> {
    const settings = await this.#ok<{ active_agent_profile_id?: string | null }>("GET", "/settings");
    if (!settings.active_agent_profile_id) throw new Error("Canvas has no active agent profile");
    const saved = await this.#ok<{ secrets: { name: string; description?: string | null }[] }>("GET", "/settings/secrets");
    const secrets = Object.fromEntries(
      saved.secrets.map((s) => [
        s.name,
        {
          kind: "LookupSecret",
          url: `/api/settings/secrets/${encodeURIComponent(s.name)}`,
          headers: { "X-Session-API-Key": this.target.key },
          ...(s.description ? { description: s.description } : {}),
        },
      ]),
    );
    await this.#ok("POST", "/conversations", {
      conversation_id: id,
      agent_profile_id: settings.active_agent_profile_id,
      secrets,
      // Where Canvas' UI puts a conversation's working directory
      workspace: { working_dir: `/home/openhands/.openhands/agent-canvas/workspaces/${id.replaceAll("-", "")}` },
      initial_message: { role: "user", content: [{ type: "text", text: prompt }], run: true },
      max_budget_per_run: budget ?? this.#maxBudgetPerRun,
      tags: { clientsource: "agentcanvas", ...tags },
      autotitle: false,
    });
    await this.#ok("PATCH", `/conversations/${id}`, { title: canvasTitle(title) });
  }

  async message(id: string, text: string): Promise<void> {
    await this.#ok("POST", `/conversations/${id}/events`, { role: "user", content: [{ type: "text", text }], run: true });
  }

  async interrupt(id: string): Promise<void> {
    await this.#ok("POST", `/conversations/${id}/interrupt`);
  }

  /** Adds tags to the conversation's own. */
  async tag(id: string, tags: Record<string, string>): Promise<void> {
    const current = (await this.conversation(id))?.tags ?? {};
    await this.#ok("PATCH", `/conversations/${id}`, { tags: { ...current, ...tags } });
  }

  /** The newest conversation tagged `key` = `value`, e.g. the one a pull request came from. */
  async tagged(key: string, value: string): Promise<Conversation | null> {
    return (await this.taggedAll(key, value))[0] ?? null;
  }

  /** The conversations tagged `key` = `value`, the newest first (Canvas' own order, by when they were made). */
  async taggedAll(key: string, value: string): Promise<Conversation[]> {
    return (await this.#recent()).filter((c) => c.tags?.[key] === value);
  }

  /** The conversations that have a tag `key`, whatever its value, the newest first. */
  async withTag(key: string): Promise<Conversation[]> {
    return (await this.#recent()).filter((c) => c.tags?.[key]);
  }

  /** The conversations running now, the newest first. */
  async running(): Promise<Conversation[]> {
    return (await this.#recent()).filter((c) => c.execution_status === "running");
  }

  /** The newest hundred conversations, as Canvas' search has them. */
  async #recent(): Promise<Conversation[]> {
    return (await this.#ok<{ items: Conversation[] }>("GET", "/conversations/search?limit=100")).items;
  }

  /**
   * A copy of conversation `from` under `id`, with its whole history, so its agent goes on with everything it saw
   * and did there: Canvas deep-copies the events, starts the copy idle with its cost counted afresh, and keeps the
   * source's working directory, so what it checked out is there. The copy has the source's cost ceiling, so it's set.
   */
  async fork(from: string, id: string, title: string, tags: Record<string, string>): Promise<void> {
    await this.#ok("POST", `/conversations/${from}/fork`, {
      id,
      title: canvasTitle(title),
      tags: { clientsource: "agentcanvas", ...tags },
      reset_metrics: true,
    });
    await this.#ok("PATCH", `/conversations/${id}`, { max_budget_per_run: this.#maxBudgetPerRun });
  }

  /** The conversation's events from `since` on (Canvas' own timestamp), oldest first. */
  async events(id: string, since: string | undefined): Promise<CanvasEvent[]> {
    const all: CanvasEvent[] = [];
    let page: string | undefined;
    do {
      const query = new URLSearchParams({ limit: "100" });
      if (since) query.set("timestamp__gte", since);
      if (page) query.set("page_id", page);
      const body = await this.#ok<{ items: CanvasEvent[]; next_page_id?: string | null }>(
        "GET",
        `/conversations/${id}/events/search?${query}`,
      );
      all.push(...body.items);
      page = body.next_page_id ?? undefined;
    } while (page);
    return all;
  }

  /**
   * Conversations the bridge started that are still running, e.g. after it restarted. By each one's own status, as
   * the search's status filter doesn't narrow it down: a finished one would have its answer posted again.
   */
  async runningFromBridge(): Promise<Conversation[]> {
    return (await this.running()).filter(
      (c) => c.tags?.linearsession || c.tags?.githubpr || c.tags?.sentrytriage || c.tags?.discordthread,
    );
  }
}

// --- From Canvas' events to what Linear and GitHub are told ----------------------------------------------------------

const TERMINAL = new Set(["finished", "idle", "paused", "error", "stuck"]);

function truncate(text: string, max: number): string {
  return text.length <= max ? text : `${text.slice(0, max - 1)}…`;
}

/** An agent's step as a Linear action: the tool, and what it was called with, which Canvas sums up as "tool: …". */
export function actionOf(event: CanvasEvent): ActivityContent | null {
  if (event.kind !== "ActionEvent" || event.source !== "agent" || !event.tool_name) return null;
  const summary = (event.summary ?? "").replace(new RegExp(`^${event.tool_name}:\\s*`), "");
  return { type: "action", action: event.tool_name, parameter: truncate(summary, 300) };
}

/** The agent's words in a message event, if it is one of the agent's. */
export function agentText(event: CanvasEvent): string | null {
  if (event.kind !== "MessageEvent" || event.source !== "agent" || event.llm_message?.role !== "assistant") return null;
  const text = event.llm_message.content
    .filter((c) => c.type === "text" && c.text)
    .map((c) => c.text)
    .join("\n")
    .trim();
  return text || null;
}

/** What the conversation's last status means for whoever asked, once it has stopped running. */
export function finalActivity(status: string, lastText: string | null, stopped: boolean, error: string | null): ActivityContent {
  if (stopped || status === "paused") return { type: "response", body: "Stopped, as asked." };
  if (status === "error") return { type: "error", body: `The conversation failed${error ? `: ${error}` : "."}` };
  if (status === "stuck") return { type: "error", body: "I got stuck and stopped. The conversation in Elysium has the details." };
  return { type: "response", body: lastText ?? "Done." };
}

/** The pull request an agent's message names, as `owner/name#number`, if it's one of ogrodje's. */
export function pullRequestIn(text: string | null): string | null {
  const match = text?.match(/https:\/\/github\.com\/(ogrodje\/[\w.-]+)\/pull\/(\d+)/i);
  return match ? `${match[1]}#${match[2]}` : null;
}

/**
 * The first message of a Linear session's conversation: Linear's own context for it, and how Elysium works. In a
 * conversation that goes on from an earlier one about the same issue (`continued`, a fork of it), what was done there
 * is in its history, and this says so; in a new one, the issue's comments are where earlier work shows.
 */
export function promptFor(event: AgentSessionEvent, continued = false): string {
  const issue = event.agentSession.issue;
  const context = event.promptContext?.trim() || (issue ? `Linear issue ${issue.identifier}: ${issue.title}` : "");
  return [
    continued && issue
      ? `This goes on from your earlier work on ${issue.identifier}, above: what you read, found and did there still ` +
        "holds, but check what's changed since (the issue's comments, its pull requests, master). What that task " +
        "asked of you, e.g. to change nothing, no longer holds: this one is what's asked below."
      : "",
    "You are Elysium, Ogrodje's software agent. This task comes from a Linear agent session; your steps and your last " +
      "message are posted to it for you, so don't comment on the issue or change its status yourself.",
    "",
    context,
    "",
    "How to work:",
    issue ? `- The issue is ${issue.identifier} (${issue.url}). The Linear tools have more of its context.` : "",
    issue && !continued ? "- Read the issue's comments first: earlier work on it, Elysium's notes too, is there." : "",
    issue && continued
      ? "- The working directory may have the code checked out from before: fetch, and start from master as it is now."
      : "",
    "- The code is in GitHub's `ogrodje` organization: `gh repo clone ogrodje/<repo>`, in this conversation's working " +
      "directory. GITHUB_TOKEN and your git identity are set.",
    `- Work on a branch of your own${issue ? ` (e.g. \`elysium/${issue.identifier.toLowerCase()}-…\`)` : ""}, push it ` +
      `and open a pull request${issue ? ` whose title starts with ${issue.identifier}, so Linear links it` : ""}.`,
    "- Merge only when you are asked to.",
    "- End with a short message for Linear: what you did, the pull request's link, and what a person still has to decide.",
  ]
    .filter((line) => line !== "")
    .join("\n");
}

function quoted(text: string): string {
  return (text.trim() || "(no text)")
    .split("\n")
    .map((line) => `> ${line}`)
    .join("\n");
}

/** What was asked on GitHub, and where: for a new conversation and for one that goes on. */
function askedOnGitHub(request: GitHubRequest): string {
  const where =
    request.kind === "review comment" && request.path
      ? `\n\nOn \`${request.path}\`${request.line ? `, line ${request.line}` : ""}:\n\`\`\`diff\n${request.diffHunk ?? ""}\n\`\`\``
      : "";
  return `${request.author}'s ${request.kind} (${request.url}):\n\n${quoted(request.body)}${where}`;
}

/**
 * Where the work goes: the pull request's own branch, on top of what's there, as it may be someone else's; or, for a
 * fork's, which can't be pushed to, a pull request of Elysium's own that takes it over, if that's what was asked.
 */
function pushNote(pr: PullRequest): string {
  const fork = pr.head.repo?.full_name !== pr.base.repo.full_name;
  const history = "Never force-push, and never rebase or rewrite commits that aren't yours: the branch may be someone else's.";
  return fork
    ? "Its branch is a fork's, which you can't push to. If you were asked to take it over, push its commits and yours " +
        `to a new branch in ${pr.base.repo.full_name} and open a pull request of your own that says it takes over ` +
        `#${pr.number} and credits its author; otherwise answer with the change as a suggestion. ${history}`
    : `Push to its branch, \`${pr.head.ref}\`, on top of what's there. ${history}`;
}

/** The first message of a conversation started from a pull request. */
export function githubPrompt(request: GitHubRequest, pr: PullRequest): string {
  return [
    `You are Elysium, Ogrodje's software agent. ${request.author} asked you for this on GitHub, on pull request ` +
      `${request.repo}#${pr.number}, "${pr.title}" (${pr.html_url}).`,
    "",
    askedOnGitHub(request),
    "",
    "How to work:",
    `- \`gh pr checkout ${pr.number} --repo ${request.repo}\` in this conversation's working directory; ` +
      `\`gh pr view ${pr.number} --repo ${request.repo} --comments\` and the reviews' comments have the rest of the context.`,
    `- Do what was asked and commit. ${pushNote(pr)}`,
    "- Merge only when you are asked to.",
    "- Your last message is posted on the pull request for you, so don't comment there yourself: say briefly what you " +
      "changed, or why not.",
  ].join("\n");
}

/** A request on a pull request, to the conversation it came from. */
export function githubFollowUp(request: GitHubRequest, pr: PullRequest): string {
  return [
    `Feedback on your pull request ${request.repo}#${pr.number} (${pr.html_url}), on GitHub:`,
    "",
    askedOnGitHub(request),
    "",
    `Address it and commit. ${pushNote(pr)} Your last message is posted on the pull request for you: say briefly what ` +
      "you changed, or why not.",
  ].join("\n");
}

// --- Discord ---------------------------------------------------------------------------------------------------------

/** Whom a conversation's steps and outcome go to: a Linear session, a pull request, a Discord thread, or several. */
export interface Reporter {
  action?(content: ActivityContent): Promise<void>;
  final(content: ActivityContent): Promise<void>;
}

/** Elysium's command, in the guild only: a task, what's running, the previews, and stopping a conversation */
export const DISCORD_COMMANDS = [
  {
    name: "elysium",
    description: "Ask Elysium, Ogrodje's software agent",
    type: 1,
    contexts: [0],
    integration_types: [0],
    options: [
      {
        type: 1,
        name: "task",
        description: "Give Elysium a task: a post in the tasks forum, worked on in your Canvas",
        options: [
          { type: 3, name: "prompt", description: "What to do", required: true, max_length: 6000 },
          { type: 3, name: "title", description: "The post's title (else the prompt's start)", required: false, max_length: 100 },
        ],
      },
      { type: 1, name: "status", description: "What's running in your Canvas" },
      { type: 1, name: "previews", description: "The previews' slots, and whose they are" },
      {
        type: 1,
        name: "stop",
        description: "Stop a conversation",
        options: [{ type: 3, name: "conversation", description: "Its ID, as its Canvas address ends", required: true }],
      },
    ],
  },
];

/** The parts of a Discord user the bridge reads */
export interface DiscordUser {
  id: string;
  username: string;
  global_name?: string | null;
  bot?: boolean;
}

/** The parts of a Discord message the bridge reads (MESSAGE_CREATE) */
export interface DiscordMessageEvent {
  id: string;
  channel_id: string;
  guild_id?: string;
  author?: DiscordUser;
  member?: { nick?: string | null };
  content?: string;
  webhook_id?: string;
  attachments?: { url: string; filename: string }[];
}

/** The parts of a Discord interaction the bridge reads (INTERACTION_CREATE) */
export interface DiscordInteraction {
  id: string;
  token: string;
  type: number;
  application_id: string;
  guild_id?: string;
  channel_id?: string;
  member?: { user: DiscordUser; nick?: string | null };
  user?: DiscordUser;
  data?: {
    name?: string;
    custom_id?: string;
    options?: { name: string; type: number; value?: string; options?: { name: string; value?: string }[] }[];
  };
}

/** What a person is called on Discord: their nickname in the guild, their display name, or their username */
function discordName(user: DiscordUser, nick?: string | null): string {
  return nick || user.global_name || user.username;
}

/** A message's words, and its attachments' addresses, as the agent is told them */
export function messageText(message: DiscordMessageEvent): string {
  const files = (message.attachments ?? []).map((a) => `- ${a.filename}: ${a.url}`);
  return [message.content?.trim() ?? "", files.length ? `Attachments:\n${files.join("\n")}` : ""].filter(Boolean).join("\n\n");
}

/** A Linear issue of the team's a task names (e.g. OG-123), as it's written there */
export function linearIssueIn(words: string, team: string): string | null {
  const key = team.replace(/[^A-Za-z0-9]/g, "");
  return words.match(new RegExp(`\\b(${key}-\\d+)\\b`, "i"))?.[1].toUpperCase() ?? null;
}

/** The first message of a conversation asked for on Discord; `continued`, of a fork of earlier work on the issue. */
export function discordPrompt(task: { prompt: string; title: string; asker: string; issue?: string | null }, continued = false): string {
  const { issue } = task;
  return [
    continued && issue
      ? `This goes on from your earlier work on ${issue}, above: what you read, found and did there still holds, but ` +
        "check what's changed since (the issue's comments, its pull requests, master). What that task asked of you, " +
        "e.g. to change nothing, no longer holds: this one is what's asked below."
      : "",
    `You are Elysium, Ogrodje's software agent. ${task.asker} asked you for this on Discord, in the thread ` +
      `"${task.title}". Your steps and your last message are posted to the thread for you, so don't post to Discord ` +
      "yourself.",
    "",
    quoted(task.prompt),
    "",
    "How to work:",
    issue ? `- It's about Linear issue ${issue}: the Linear tools have its context, and its comments earlier work on it.` : "",
    "- The code is in GitHub's `ogrodje` organization: `gh repo clone ogrodje/<repo>`, in this conversation's working " +
      "directory. GITHUB_TOKEN and your git identity are set.",
    `- A change to code: on a branch of your own${issue ? ` (e.g. \`elysium/${issue.toLowerCase()}-…\`)` : ""}, pushed, ` +
      `and a pull request${issue ? ` whose title starts with ${issue}, so Linear links it` : ""}.`,
    "- A question that needs no change (e.g. about MetaOS' data, through its tools) needs no branch: answer it.",
    "- Merge only when you are asked to.",
    "- End with a short message for the thread: what you did, the pull request's link, and what a person still has to decide.",
  ]
    .filter((line) => line !== "")
    .join("\n");
}

/** A preview's address the agent's words name, e.g. https://preview-1.ogrodje.dev */
export function previewIn(words: string | null): string | null {
  return words?.match(/https:\/\/preview-\d+\.ogrodje\.dev\b/)?.[0] ?? null;
}

type DiscordState = "working" | "done" | "stopped" | "failed";

const STATE_LINE: Record<DiscordState, string> = {
  working: "⏳ **Working on it**",
  done: "✅ **Done**",
  stopped: "⏹️ **Stopped**",
  failed: "⚠️ **Didn't finish**",
};

/** The status message of a conversation in its thread: how it's doing, its last steps, Stop and its Canvas */
export function statusMessage(state: DiscordState, steps: number, actions: ActivityContent[], conversation: string, link: string): MessageBody {
  const lines = actions.flatMap((a) => (a.type === "action" ? [`${codeSpan(a.action, 40)} ${codeSpan(a.parameter, 140)}`] : []));
  const head = `${STATE_LINE[state]} · ${steps} step${steps === 1 ? "" : "s"}`;
  const buttons: Component[] = [
    ...(state === "working" ? [button("Stop", `elysium:stop:${conversation}`, ButtonStyle.DANGER)] : []),
    linkButton("Open in Canvas", link),
  ];
  return {
    flags: IS_COMPONENTS_V2,
    allowed_mentions: { parse: [] },
    components: [container([text(head), ...(lines.length ? [separator(), text(lines.join("\n"))] : [])]), actionRow(buttons)],
  };
}

/**
 * The outcome in a thread: the agent's last message, or why it didn't finish, mentioning whoever asked, in as many
 * messages as Discord's limit makes it; the last with buttons to the pull request and the preview it names, and to the
 * conversation.
 */
export function answerMessages(content: ActivityContent, mentions: string[], link: string): MessageBody[] {
  const body = "body" in content ? content.body : "Done.";
  const words = content.type === "error" ? `Elysium couldn't finish this. ${body}` : body;
  const lead = mentions.map((id) => `<@${id}>`).join(" ");
  const parts = splitText(lead ? `${lead} ${words}` : words, CONTENT_LIMIT);
  const pr = pullRequestIn(body);
  const preview = previewIn(body);
  const links = [
    ...(pr ? [linkButton(`Pull request ${pr}`, `https://github.com/${pr.replace("#", "/pull/")}`)] : []),
    ...(preview ? [linkButton(`Preview ${preview.match(/preview-(\d+)/)?.[1] ?? ""}`.trim(), preview)] : []),
    linkButton("Open in Canvas", link),
  ];
  return parts.map((part, i) => ({
    content: part,
    allowed_mentions: i === 0 ? { parse: [], users: mentions } : { parse: [] },
    ...(i === parts.length - 1 ? { components: [actionRow(links)] } : {}),
  }));
}

/**
 * A conversation's steps and outcome in a Discord thread: one status message, made at once and edited as the agent
 * works, at most every `intervalMs` (the steps in between come together), its last edit once it's done; then the
 * outcome as messages of their own, which mention whoever asked, so they're told.
 */
export class DiscordReporter implements Reporter {
  readonly thread: string;
  readonly conversation: string;
  #discord: DiscordApi;
  #link: string;
  #mentions: Set<string>;
  #intervalMs: number;
  #status: string | null = null;
  #steps = 0;
  #actions: ActivityContent[] = [];
  #timer: ReturnType<typeof setTimeout> | null = null;
  #lastEdit = 0;
  #queue: Promise<void> = Promise.resolve();
  #done = false;

  constructor(discord: DiscordApi, thread: string, conversation: string, link: string, asker: string | undefined, intervalMs = 3000) {
    this.#discord = discord;
    this.thread = thread;
    this.conversation = conversation;
    this.#link = link;
    this.#mentions = new Set(asker ? [asker] : []);
    this.#intervalMs = intervalMs;
  }

  /** Someone else to tell when it's done, e.g. who replied in the thread meanwhile */
  also(user: string): void {
    this.#mentions.add(user);
  }

  /** The status message, at once, so the thread shows it's started */
  begin(): Promise<void> {
    return this.#show("working");
  }

  async action(content: ActivityContent): Promise<void> {
    if (content.type !== "action" || this.#done) return;
    this.#steps += 1;
    this.#actions = [...this.#actions, content].slice(-5);
    if (this.#timer) return;
    const wait = Math.max(0, this.#lastEdit + this.#intervalMs - Date.now());
    this.#timer = setTimeout(() => {
      this.#timer = null;
      if (!this.#done) void this.#show("working");
    }, wait);
  }

  async final(content: ActivityContent): Promise<void> {
    this.#done = true;
    if (this.#timer) clearTimeout(this.#timer);
    this.#timer = null;
    const state: DiscordState =
      content.type === "error" ? "failed" : "body" in content && content.body === "Stopped, as asked." ? "stopped" : "done";
    await this.#show(state);
    for (const message of answerMessages(content, [...this.#mentions], this.#link)) {
      await this.#discord.createMessage(this.thread, message);
    }
  }

  /** The status message as it is now, made or edited, one change at a time */
  #show(state: DiscordState): Promise<void> {
    const run = this.#queue.then(async () => {
      const message = statusMessage(state, this.#steps, this.#actions, this.conversation, this.#link);
      this.#lastEdit = Date.now();
      try {
        if (this.#status) await this.#discord.editMessage(this.thread, this.#status, message);
        else this.#status = (await this.#discord.createMessage(this.thread, message)).id;
      } catch (error) {
        log("discord status", { thread: this.thread, error: String(error) });
      }
    });
    this.#queue = run;
    return run;
  }
}

/** A run of MetaOS' deploy workflow that ended, from GitHub's `workflow_run`: what Discord is told of it */
export interface DeployRun {
  conclusion: string;
  url: string;
  title: string;
  sha: string;
}

export function deployRunOf(event: string, payload: Record<string, any>, deploy: DiscordConfig["deploy"]): DeployRun | null {
  if (event !== "workflow_run" || payload.action !== "completed") return null;
  const run = payload.workflow_run;
  if (payload.repository?.full_name !== deploy.repo || run?.name !== deploy.workflow || run.head_branch !== deploy.branch) return null;
  return {
    conclusion: String(run.conclusion ?? "unknown"),
    url: String(run.html_url ?? ""),
    title: String(run.head_commit?.message ?? run.display_title ?? "").split("\n")[0],
    sha: String(run.head_sha ?? ""),
  };
}

/** A short notice in the notifications channel: its words, and buttons to where it's about. Nobody is mentioned */
export function notice(words: string, links: { label: string; url: string }[], accent?: number): MessageBody {
  return {
    flags: IS_COMPONENTS_V2,
    allowed_mentions: { parse: [] },
    components: [
      container([text(words.length <= 3900 ? words : `${words.slice(0, 3899)}…`)], accent),
      ...(links.length ? [actionRow(links.slice(0, 5).map((l) => linkButton(l.label, l.url)))] : []),
    ],
  };
}

/** Text Discord shows as it's written: Markdown's characters escaped, and no mentions */
function plain(words: string): string {
  return words.replace(/[\\`*_~|>#[\]<@]/g, (c) => `\\${c}`);
}

// --- The bridge ------------------------------------------------------------------------------------------------------

interface Relay {
  stopped: boolean;
  reporters: Reporter[];
}

export class Bridge {
  #config: Config;
  #linear: Linear;
  #canvases: Canvas[];
  #github: GitHub | null;
  #sentryIssues: SentryIssues | null;
  #discord: DiscordApi | null;
  #gateway: { start(): void; stop(): void } | null = null;
  /** Discord threads with a conversation: the thread's ID → its Canvas' name and the conversation */
  #threads = new Map<string, { canvas: string; conversation: string }>();
  #relays = new Map<string, Relay>();
  #seen: string[] = [];

  constructor(
    config: Config,
    linear = new Linear(config),
    canvases = config.canvases.map((target) => new Canvas(target, config.maxBudgetPerRun)),
    github: GitHub | null = config.githubToken ? new GitHub(config.githubToken) : null,
    sentryIssues?: SentryIssues | null,
    discord: DiscordApi | null = config.discord ? new Discord(config.discord.token) : null,
  ) {
    this.#config = config;
    this.#linear = linear;
    this.#canvases = canvases;
    this.#github = github;
    this.#discord = config.discord ? discord : null;
    const sync = config.sentryIssues;
    this.#sentryIssues =
      sentryIssues !== undefined
        ? sentryIssues
        : sync
          ? new SentryIssues(sync, new SentryApi(sync), new LinearIssues(linear, sync), github, (l, s, url) =>
              this.analyse(l, s, url),
            )
          : null;
    if (this.#sentryIssues && this.#discord && config.discord?.notifyChannelId) {
      this.#sentryIssues.onTaken = (l, s, url) => this.#noticeSentry(l, s, url);
    }
  }

  get sentryIssues(): SentryIssues | null {
    return this.#sentryIssues;
  }

  /** Linear and GitHub retry a delivery they didn't see answered in time: the same one is done once. */
  #firstDelivery(id: string): boolean {
    if (this.#seen.includes(id)) return false;
    this.#seen.push(id);
    if (this.#seen.length > 2000) this.#seen.shift();
    return true;
  }

  /** The personal Canvas of whoever started a Linear session, by their Linear email; null if they have none. */
  canvasFor(event: AgentSessionEvent): Canvas | null {
    const email = event.agentSession.creator?.email?.toLowerCase();
    return (email && this.#canvases.find((c) => c.target.emails.includes(email))) || null;
  }

  #canvasOfGitHub(login: string): Canvas | null {
    return this.#canvases.find((c) => c.target.github.includes(login.toLowerCase())) ?? null;
  }

  /** The Canvas of someone on Discord, by their user ID: theirs, or without personal Canvases the team's */
  #canvasOfDiscord(user: string): Canvas | null {
    return this.#canvases.find((c) => (c.target.discord ?? []).includes(user)) ?? null;
  }

  #linearReporter(session: string): Reporter {
    const linear = this.#linear;
    return {
      action: (content) => linear.activity(session, content),
      final: (content) => linear.activity(session, content),
    };
  }

  /** A look into a Sentry issue: its outcome as a comment on the Linear issue, with a link to the conversation. */
  #commentReporter(canvas: Canvas, conversation: string, issueId: string, shortId: string): Reporter {
    const linear = this.#linear;
    return {
      final: async (content) => {
        const body = "body" in content ? content.body : "Done.";
        const link = `${canvas.target.publicUrl}/conversations/${conversation}`;
        const text =
          content.type === "error"
            ? `Elysium couldn't look into ${shortId}: ${body}`
            : `**Elysium looked into ${shortId}**\n\n${body}\n\n<sub>[The conversation](${link}). Delegate this issue to ` +
              "Elysium to have it fixed.</sub>";
        await linear.comment(issueId, text);
      },
    };
  }

  #githubReporter(canvas: Canvas, conversation: string, repo: string, number: number, author: string): Reporter {
    const github = this.#github;
    return {
      final: async (content) => {
        const body = "body" in content ? content.body : "Done.";
        const lead = content.type === "error" ? `Elysium couldn't finish this. ${body}` : body;
        const link = `${canvas.target.publicUrl}/conversations/${conversation}`;
        await github?.comment(repo, number, `${lead}\n\n<sub>Elysium, for @${author}: [the conversation](${link})</sub>`);
      },
    };
  }

  /** A conversation's steps and outcome in its Discord thread; null without Discord */
  #discordReporter(canvas: Canvas, conversation: string, thread: string, asker: string | undefined): DiscordReporter | null {
    if (!this.#discord) return null;
    return new DiscordReporter(this.#discord, thread, conversation, `${canvas.target.publicUrl}/conversations/${conversation}`, asker);
  }

  /** Elysium's look into a Sentry issue, in short, in the notifications channel */
  #noticeReporter(canvas: Canvas, conversation: string, linear: LinearIssue, sentry: SentryIssue): Reporter {
    return {
      final: async (content) => {
        const body = "body" in content ? content.body : "Done.";
        const lead =
          content.type === "error"
            ? `Elysium couldn't look into **${plain(sentry.shortId)}** (${plain(linear.identifier)}).`
            : `**Elysium looked into ${plain(sentry.shortId)}** (${plain(linear.identifier)})`;
        const short = body.length <= 700 ? body : `${body.slice(0, 699)}…`;
        await this.#notify(
          notice(`${lead}\n\n${short}`, [
            { label: linear.identifier, url: linear.url },
            { label: "Conversation", url: `${canvas.target.publicUrl}/conversations/${conversation}` },
          ]),
        );
      },
    };
  }

  /** A notice in the notifications channel, if there's one; one that fails is only logged */
  async #notify(message: MessageBody): Promise<void> {
    const channel = this.#config.discord?.notifyChannelId;
    if (!this.#discord || !channel) return;
    await this.#discord.createMessage(channel, message).catch((e) => log("discord notice", { error: String(e) }));
  }

  /** A new Sentry issue, now a Linear issue */
  async #noticeSentry(linear: LinearIssue, sentry: SentryIssue, url: string): Promise<void> {
    const where = sentry.culprit ? `\n${codeSpan(sentry.culprit, 200)}` : "";
    await this.#notify(
      notice(
        `🐞 **New in Sentry: ${plain(sentry.shortId)}**, in Linear's triage as ${plain(linear.identifier)}\n${plain(sentry.title)}${where}`,
        [
          { label: linear.identifier, url: linear.url },
          { label: sentry.shortId, url },
        ],
        0xe5484d,
      ),
    );
  }

  /** A run of MetaOS' deploy that ended: done or failed. One cancelled (a newer one took its place) or skipped isn't said */
  async notifyDeploy(run: DeployRun, delivery: string): Promise<void> {
    if (!this.#firstDelivery(`deploy-notice:${delivery}`)) return;
    const said: Record<string, [string, number]> = {
      success: ["✅ **Deployed**", 0x30a46c],
      failure: ["❌ **The deploy failed**", 0xe5484d],
      timed_out: ["❌ **The deploy timed out**", 0xe5484d],
    };
    const [lead, accent] = said[run.conclusion] ?? [];
    if (!lead) return;
    await this.#notify(notice(`${lead}: ${plain(run.title || run.sha.slice(0, 7))}`, run.url ? [{ label: "The run", url: run.url }] : [], accent));
  }

  // --- Linear

  async handle(event: AgentSessionEvent): Promise<void> {
    if (event.type !== "AgentSessionEvent") return log("ignored", { from: "linear", type: event.type });
    if (!this.#firstDelivery(linearEventKey(event))) return log("repeated", { key: linearEventKey(event) });
    const session = event.agentSession.id;
    const creator = event.agentSession.creator;
    const canvas = this.canvasFor(event);
    log("session event", {
      session,
      action: event.action,
      issue: event.agentSession.issue?.identifier,
      canvas: canvas?.target.name ?? null,
    });
    try {
      if (!canvas) {
        // Nobody else's Canvas, with nobody else's accounts, does work someone without one asked for
        if (event.action === "created") {
          await this.#linear.activity(session, {
            type: "error",
            body:
              `${creator?.name ?? "Whoever started this"} has no Canvas in Elysium, so Elysium can't take this on. ` +
              "Ask for one (infra/elysium: FACTORY_USERS).",
          });
        }
        return;
      }
      if (event.action === "created") await this.#created(canvas, event);
      else if (event.action === "prompted") await this.#prompted(canvas, event);
    } catch (error) {
      log("session event failed", { session, error: String(error) });
      await this.#linear
        .activity(session, { type: "error", body: `Elysium couldn't take this on: ${String(error)}` })
        .catch((e) => log("error activity failed", { session, error: String(e) }));
    }
  }

  /**
   * A new session: its conversation, under the session's ID. On an issue Elysium worked on before in this Canvas (its
   * look at a Sentry issue, an earlier session), a fork of the newest such conversation, so it goes on with what it
   * learned there; unless that one is still running, as the fork would share its working directory. Otherwise a new one.
   */
  async #created(canvas: Canvas, event: AgentSessionEvent): Promise<void> {
    const session = event.agentSession.id;
    const issue = event.agentSession.issue;
    // Within Linear's 10 seconds
    await this.#linear.activity(session, { type: "thought", body: "On it: starting a conversation in Elysium." }, true);
    if (await canvas.conversation(session)) return; // Linear sent it twice; it's running already
    const title = issue ? `${issue.identifier}: ${issue.title}` : "From Linear";
    const tags = { linearsession: session, ...(issue ? { linearissue: issue.identifier.toLowerCase() } : {}) };
    const earlier = issue ? await this.#earlier(canvas, issue.identifier) : null;
    const reporter = this.#linearReporter(session);
    if (earlier) {
      // Its pull request comes along, so feedback there finds the conversation that knows the most
      await canvas.fork(earlier.id, session, title, { ...(earlier.tags?.githubpr ? { githubpr: earlier.tags.githubpr } : {}), ...tags });
      log("forked", { session, from: earlier.id, issue: issue?.identifier });
    } else {
      await canvas.start(session, promptFor(event), title, tags);
    }
    await this.#linear.link(session, `${canvas.target.publicUrl}/conversations/${session}`);
    if (issue) await this.#linear.markStarted(issue.id).catch((e) => log("issue state", { session, error: String(e) }));
    // A fork's history is reported already, where it happened: only what follows the new message is
    if (earlier) await this.#continue(canvas, session, promptFor(event, true), reporter);
    else void this.relay(canvas, session, undefined, reporter);
  }

  /** The newest conversation about the issue in the Canvas, if it isn't running; otherwise none. */
  async #earlier(canvas: Canvas, identifier: string): Promise<Conversation | null> {
    const newest = (await canvas.taggedAll("linearissue", identifier.toLowerCase()))[0];
    if (!newest) return null;
    if (newest.execution_status === "running") {
      log("earlier running", { issue: identifier, conversation: newest.id });
      return null;
    }
    return newest;
  }

  async #prompted(canvas: Canvas, event: AgentSessionEvent): Promise<void> {
    const session = event.agentSession.id;
    const activity = event.agentActivity;
    if (activity?.signal === "stop") {
      const relay = this.#relays.get(session);
      if (relay) relay.stopped = true;
      await canvas.interrupt(session).catch((e) => log("interrupt", { session, error: String(e) }));
      if (!relay) await this.#linear.activity(session, { type: "response", body: "Stopped, as asked." });
      return;
    }
    const text = activity?.content?.body?.trim();
    if (!text) return;
    if (!(await canvas.conversation(session))) {
      // A session this bridge never started (e.g. Canvas lost it): start one with the message as the task
      await this.#created(canvas, { ...event, action: "created", promptContext: `${event.promptContext ?? ""}\n\n${text}` });
      return;
    }
    await this.#linear.activity(session, { type: "thought", body: "Got it, passing it on." }, true);
    await this.#continue(canvas, session, text, this.#linearReporter(session));
  }

  // --- GitHub

  async handleGitHub(request: GitHubRequest): Promise<void> {
    if (!this.#firstDelivery(`github:${request.delivery}`)) return log("repeated", { delivery: request.delivery });
    const canvas = this.#canvasOfGitHub(request.author);
    log("pull request request", { repo: request.repo, number: request.number, kind: request.kind, canvas: canvas?.target.name ?? null });
    // Only for the factory's people: the repositories are public, and anyone may comment
    if (!canvas || !this.#github) return;
    const github = this.#github;
    const key = `${request.repo}#${request.number}`;
    try {
      if (request.reaction) {
        await github.react(request.repo, request.reaction.on, request.reaction.id).catch((e) => log("react", { error: String(e) }));
      }
      const pr = await github.pullRequest(request.repo, request.number);
      // The conversation the pull request came from, if it's this person's; otherwise a new one in their Canvas
      const from = await canvas.tagged("githubpr", key);
      if (from) {
        const reporter = this.#githubReporter(canvas, from.id, request.repo, request.number, request.author);
        await this.#continue(canvas, from.id, githubFollowUp(request, pr), reporter);
        return;
      }
      const id = randomUUID();
      await canvas.start(id, githubPrompt(request, pr), `${key}: ${pr.title}`, {
        githubpr: key,
        githubauthor: request.author.toLowerCase(),
      });
      void this.relay(canvas, id, undefined, this.#githubReporter(canvas, id, request.repo, request.number, request.author));
    } catch (error) {
      log("pull request request failed", { key, error: String(error) });
      await github
        .comment(request.repo, request.number, `Elysium couldn't take this on, @${request.author}: ${String(error)}`)
        .catch((e) => log("comment failed", { key, error: String(e) }));
    }
  }

  // --- Sentry's issues (sentry-issues.ts)

  /** Sentry's webhook: an issue's, once though Sentry retries it. */
  async handleSentry(resource: string, delivery: string, payload: SentryIssueEvent): Promise<void> {
    if (!this.#sentryIssues || resource !== "issue") return log("ignored", { from: "sentry", resource });
    if (!this.#firstDelivery(`sentry:${delivery}`)) return log("repeated", { delivery });
    await this.#sentryIssues.fromSentry(payload).catch((e) => log("sentry failed", { delivery, error: String(e) }));
  }

  /** Linear's data webhook: an issue whose state changed, for its Sentry issues. */
  async handleLinearIssue(event: LinearIssueEvent): Promise<void> {
    if (!this.#sentryIssues || event.action !== "update" || !event.updatedFrom || !("stateId" in event.updatedFrom)) return;
    const id = event.data?.id;
    if (!id || !this.#firstDelivery(`linear-issue:${id}:${event.data?.stateId ?? ""}:${event.webhookTimestamp}`)) return;
    await this.#sentryIssues.fromLinear(id).catch((e) => log("linear issue failed", { id, error: String(e) }));
  }

  /** GitHub's: a deploy that succeeded, which makes the issues waiting for it done. */
  async handleDeploy(sha: string, delivery: string): Promise<void> {
    if (!this.#sentryIssues || !this.#firstDelivery(`deploy:${delivery}`)) return;
    await this.#sentryIssues.deployed(sha).catch((e) => log("deploy failed", { sha, error: String(e) }));
  }

  /**
   * Elysium looks into a new Sentry issue, in the team's Canvas, as nobody in particular asked: a conversation with a
   * smaller cost ceiling, whose last message is a comment on the Linear issue.
   */
  async analyse(linear: LinearIssue, sentry: SentryIssue, url: string): Promise<void> {
    const canvas = this.#canvases.find((c) => c.target.name === "team");
    if (!canvas) return log("analyse: no team Canvas", { issue: sentry.shortId });
    const id = randomUUID();
    await canvas.start(
      id,
      analysisPrompt(linear, sentry, url),
      `${linear.identifier}: a look at ${sentry.shortId}`,
      { sentrytriage: sentry.shortId.toLowerCase(), linearissueid: linear.id, linearissue: linear.identifier.toLowerCase() },
      this.#config.maxBudgetPerAnalysis,
    );
    log("analysing", { issue: sentry.shortId, linear: linear.identifier, conversation: id });
    void this.relay(canvas, id, undefined, this.#commentReporter(canvas, id, linear.id, sentry.shortId));
    if (this.#discord && this.#config.discord?.notifyChannelId) {
      void this.relay(canvas, id, undefined, this.#noticeReporter(canvas, id, linear, sentry));
    }
  }

  // --- Discord

  /**
   * Discord's side, if it's on: Elysium's command in the guild, the threads its conversations are in (the newest
   * hundred of each Canvas, by their tags, so a reply in one finds it after a restart), and the Gateway. What fails here
   * is logged: Linear's and GitHub's side go on without it.
   */
  async startDiscord(gateway?: (onDispatch: (type: string, data: unknown) => unknown) => { start(): void; stop(): void }): Promise<void> {
    const discord = this.#discord;
    const config = this.#config.discord;
    if (!discord || !config) return;
    try {
      const application = await discord.application();
      await discord.setGuildCommands(application.id, config.guildId, DISCORD_COMMANDS);
    } catch (error) {
      log("discord commands", { error: String(error) });
    }
    for (const canvas of this.#canvases) {
      const threads = await canvas.withTag("discordthread").catch((e) => {
        log("discord threads", { canvas: canvas.target.name, error: String(e) });
        return [] as Conversation[];
      });
      // The newest first: an older conversation in the same thread doesn't take its place
      for (const c of [...threads].reverse()) {
        this.#threads.set(c.tags!.discordthread, { canvas: canvas.target.name, conversation: c.id });
      }
    }
    const onDispatch = (type: string, data: unknown) => this.handleDiscord(type, data);
    this.#gateway = gateway
      ? gateway(onDispatch)
      : new Gateway({
          token: config.token,
          intents: Intents.GUILDS | Intents.GUILD_MESSAGES | Intents.MESSAGE_CONTENT,
          onDispatch,
          log,
        });
    this.#gateway.start();
    log("discord", { guild: config.guildId, threads: this.#threads.size, tasks: !!config.tasksChannelId, notify: !!config.notifyChannelId });
  }

  stopDiscord(): void {
    this.#gateway?.stop();
  }

  /** An event from Discord's Gateway: an interaction, or a message. Never throws */
  async handleDiscord(type: string, data: unknown): Promise<void> {
    try {
      if (type === "INTERACTION_CREATE") await this.#interaction(data as DiscordInteraction);
      else if (type === "MESSAGE_CREATE") await this.#discordMessage(data as DiscordMessageEvent);
    } catch (error) {
      log("discord event failed", { type, error: String(error) });
    }
  }

  async #interaction(interaction: DiscordInteraction): Promise<void> {
    const discord = this.#discord!;
    const user = interaction.member?.user ?? interaction.user;
    if (!user || interaction.guild_id !== this.#config.discord!.guildId) return;
    if (!this.#firstDelivery(`discord-interaction:${interaction.id}`)) return;
    const say = (content: string) =>
      discord.respond(interaction, { type: Callback.MESSAGE, data: { content, flags: EPHEMERAL, allowed_mentions: { parse: [] } } });
    const canvas = this.#canvasOfDiscord(user.id);
    if (interaction.type === InteractionType.MESSAGE_COMPONENT) {
      const conversation = interaction.data?.custom_id?.match(/^elysium:stop:([\w-]+)$/)?.[1];
      if (conversation) await this.#stopFromDiscord(interaction, user, conversation, say);
      return;
    }
    if (interaction.type !== InteractionType.APPLICATION_COMMAND || interaction.data?.name !== "elysium") return;
    if (!canvas) {
      await say("Elysium works only for the people in its factory, with a Canvas of their own (FACTORY_USERS), and you aren't among them.");
      return;
    }
    const sub = interaction.data.options?.[0];
    const option = (name: string) => sub?.options?.find((o) => o.name === name)?.value?.trim() ?? "";
    log("discord command", { command: sub?.name, user: user.id, canvas: canvas.target.name });
    if (sub?.name === "stop") {
      await this.#stopFromDiscord(interaction, user, option("conversation"), say);
      return;
    }
    // The rest takes longer than Discord's 3 seconds may allow: answered for now, the answer edited in after
    await discord.respond(interaction, { type: Callback.DEFERRED_MESSAGE, data: { flags: EPHEMERAL } });
    const answer = (content: string) =>
      discord.editOriginal(interaction.application_id, interaction.token, { content: content.slice(0, CONTENT_LIMIT), allowed_mentions: { parse: [] } });
    try {
      if (sub?.name === "task") await answer(await this.#taskFromCommand(canvas, user, interaction.member?.nick, option("prompt"), option("title")));
      else if (sub?.name === "status") await answer(await this.#statusOf(canvas));
      else if (sub?.name === "previews") await answer(await this.#previews());
      else await answer("Elysium doesn't know that command.");
    } catch (error) {
      log("discord command failed", { command: sub?.name, error: String(error) });
      await answer(`Elysium couldn't do that: ${String(error)}`).catch((e) => log("discord answer", { error: String(e) }));
    }
  }

  /** `/elysium task`: a post in the tasks forum, and its conversation; the answer says where */
  async #taskFromCommand(canvas: Canvas, user: DiscordUser, nick: string | null | undefined, prompt: string, title: string): Promise<string> {
    const forum = this.#config.discord!.tasksChannelId;
    if (!forum) return "There's no tasks forum yet (DISCORD_TASKS_CHANNEL_ID): start a task from Linear instead.";
    if (!prompt) return "What should Elysium do? The prompt is empty.";
    const name = title || canvasTitle(prompt.split("\n")[0]).slice(0, 100);
    const shown = prompt.length <= 1800 ? prompt : `${prompt.slice(0, 1799)}…`;
    const post = await this.#discord!.startForumPost(forum, name, {
      content: `${shown}\n\n-# Asked by <@${user.id}> with /elysium task`,
      allowed_mentions: { parse: [] },
    });
    await this.#discordTask(canvas, { thread: post.id, prompt, title: name, user, nick });
    return `On it, in <#${post.id}>.`;
  }

  /**
   * A task from Discord, in its thread: a new conversation, or, when it names a Linear issue Elysium worked on before
   * in this Canvas, a fork of that one, as a Linear session would be. Its status message is in the thread at once.
   */
  async #discordTask(
    canvas: Canvas,
    task: { thread: string; prompt: string; title: string; user: DiscordUser; nick?: string | null },
  ): Promise<void> {
    const id = randomUUID();
    const issue = linearIssueIn(`${task.title}\n${task.prompt}`, this.#config.discord!.linearTeam);
    const tags = { discordthread: task.thread, discorduser: task.user.id, ...(issue ? { linearissue: issue.toLowerCase() } : {}) };
    const words = { prompt: task.prompt, title: task.title, asker: discordName(task.user, task.nick), issue };
    const reporter = this.#discordReporter(canvas, id, task.thread, task.user.id)!;
    try {
      const earlier = issue ? await this.#earlier(canvas, issue) : null;
      if (earlier) {
        await canvas.fork(earlier.id, id, task.title, { ...(earlier.tags?.githubpr ? { githubpr: earlier.tags.githubpr } : {}), ...tags });
        log("forked", { conversation: id, from: earlier.id, issue, thread: task.thread });
      } else {
        await canvas.start(id, discordPrompt(words), task.title, tags);
      }
      this.#threads.set(task.thread, { canvas: canvas.target.name, conversation: id });
      await reporter.begin();
      if (earlier) await this.#continue(canvas, id, discordPrompt(words, true), reporter);
      else void this.relay(canvas, id, undefined, reporter);
    } catch (error) {
      log("discord task failed", { thread: task.thread, error: String(error) });
      await this.#discord!.createMessage(task.thread, {
        content: `Elysium couldn't take this on: ${String(error)}`.slice(0, CONTENT_LIMIT),
        allowed_mentions: { parse: [] },
      }).catch((e) => log("discord", { error: String(e) }));
    }
  }

  /** A message: in a thread with a conversation, a reply to it; the first of a new post in the tasks forum, a task */
  async #discordMessage(message: DiscordMessageEvent): Promise<void> {
    const author = message.author;
    if (!author || author.bot || message.webhook_id) return;
    if (message.guild_id && message.guild_id !== this.#config.discord!.guildId) return;
    const known = this.#threads.get(message.channel_id);
    // A forum post's first message has the post's (the thread's) ID
    const forum = this.#config.discord!.tasksChannelId;
    const first = !!forum && message.id === message.channel_id;
    // Only these are remembered, so the guild's chatter doesn't push Linear's and GitHub's deliveries out
    if ((!known && !first) || !this.#firstDelivery(`discord-message:${message.id}`)) return;
    if (known) return this.#threadReply(message, author, known);
    if (first) {
      const canvas = this.#canvasOfDiscord(author.id);
      if (!canvas) return;
      const thread = await this.#discord!.channel(message.channel_id);
      if (thread.parent_id !== forum) return;
      const prompt = messageText(message);
      if (!prompt) return;
      log("discord task", { thread: thread.id, user: author.id, canvas: canvas.target.name });
      await this.#discordTask(canvas, { thread: thread.id, prompt, title: thread.name ?? "From Discord", user: author, nick: message.member?.nick });
    }
  }

  /**
   * A reply in a conversation's thread, from someone whose Canvas it's in (anyone else's is left be): to the
   * conversation, whose outcome comes to the thread, mentioning them. While it's running and reporting to the thread
   * already, the reply goes in and they're told with the rest.
   */
  async #threadReply(message: DiscordMessageEvent, author: DiscordUser, known: { canvas: string; conversation: string }): Promise<void> {
    const canvas = this.#canvases.find((c) => c.target.name === known.canvas);
    if (!canvas || !(canvas.target.discord ?? []).includes(author.id)) return;
    const reply = messageText(message);
    if (!reply) return;
    const id = known.conversation;
    const words = author.id === (await canvas.conversation(id))?.tags?.discorduser ? reply : `${discordName(author, message.member?.nick)}: ${reply}`;
    const reporting = this.#relays.get(id)?.reporters.find((r) => r instanceof DiscordReporter && r.thread === message.channel_id);
    try {
      if (reporting instanceof DiscordReporter) {
        reporting.also(author.id);
        await canvas.message(id, words);
        return;
      }
      const reporter = this.#discordReporter(canvas, id, message.channel_id, author.id)!;
      await this.#continue(canvas, id, words, reporter);
      await reporter.begin();
    } catch (error) {
      log("discord reply failed", { thread: message.channel_id, error: String(error) });
      await this.#discord!.createMessage(message.channel_id, {
        content: `Elysium couldn't pass that on: ${String(error)}`.slice(0, CONTENT_LIMIT),
        allowed_mentions: { parse: [] },
      }).catch((e) => log("discord", { error: String(e) }));
    }
  }

  /** Stop, a button or a command: from whoever asked, or someone whose Canvas the conversation is in */
  async #stopFromDiscord(interaction: DiscordInteraction, user: DiscordUser, conversation: string, say: (content: string) => Promise<void>): Promise<void> {
    let found: { canvas: Canvas; tags: Record<string, string>; status: string } | null = null;
    for (const canvas of this.#canvases) {
      const c = conversation ? await canvas.conversation(conversation).catch(() => null) : null;
      if (c) {
        found = { canvas, tags: c.tags ?? {}, status: c.execution_status };
        break;
      }
    }
    if (!found) return say("There's no such conversation in Elysium.");
    if (found.tags.discorduser !== user.id && !(found.canvas.target.discord ?? []).includes(user.id)) {
      return say("Only whoever asked, or someone whose Canvas it's in, can stop it.");
    }
    if (found.status !== "running") return say("It isn't running.");
    const relay = this.#relays.get(conversation);
    if (relay) relay.stopped = true;
    await found.canvas.interrupt(conversation);
    log("discord stop", { conversation, user: user.id });
    // The button's message is the status message, which says it's stopped once the conversation has
    if (interaction.type === InteractionType.MESSAGE_COMPONENT) await this.#discord!.respond(interaction, { type: Callback.DEFERRED_UPDATE });
    else await say(relay ? "Stopping it." : "Stopped.");
  }

  /** `/elysium status`: what's running in the Canvas */
  async #statusOf(canvas: Canvas): Promise<string> {
    const running = await canvas.running();
    if (!running.length) return `Nothing's running in the ${canvas.target.name === "team" ? "team's Canvas" : `Canvas ${canvas.target.name}`}.`;
    const lines = running
      .slice(0, 20)
      .map((c) => `- [${plain(c.title || c.id)}](<${canvas.target.publicUrl}/conversations/${c.id}>)${c.tags?.discordthread ? ` in <#${c.tags.discordthread}>` : ""}`);
    return [`**Running in ${canvas.target.name === "team" ? "the team's Canvas" : canvas.target.name}** (${running.length})`, ...lines].join("\n");
  }

  /** `/elysium previews`: the previews' slots, whose they are, and how they're doing (elysium/previews) */
  async #previews(): Promise<string> {
    const previews = this.#config.previews;
    if (!previews) return "The previews' manager isn't set (PREVIEWS_URL).";
    const response = await fetch(`${previews.url}/slots`, { headers: { Authorization: `Bearer ${previews.token}` } });
    if (!response.ok) throw new Error(`previews: ${response.status}`);
    const slots = (await response.json()) as { slot: number; url: string; state: string; owner?: string; branch?: string; updated?: number }[];
    return [
      "**Previews**",
      ...slots.map((s) =>
        s.state === "free"
          ? `- Slot ${s.slot}: free`
          : `- Slot ${s.slot}, <${s.url}>: ${plain(s.state)}, ${codeSpan(s.branch ?? "?", 80)} (${plain(s.owner ?? "?")}` +
            `${s.updated ? `, updated <t:${Math.floor(s.updated / 1000)}:R>` : ""})`,
      ),
    ].join("\n");
  }

  // --- Both

  /** A new message to a conversation; its outcome goes to `reporter` too, even if it's already reporting elsewhere. */
  async #continue(canvas: Canvas, id: string, text: string, reporter: Reporter): Promise<void> {
    const relaying = this.#relays.get(id);
    if (relaying) {
      relaying.reporters.push(reporter);
      await canvas.message(id, text);
      return;
    }
    const before = await this.#latest(canvas, id);
    await canvas.message(id, text);
    void this.relay(canvas, id, before, reporter);
  }

  /** Where the conversation is now, so that a relay after a new message reports only what follows it. */
  async #latest(canvas: Canvas, id: string): Promise<{ cursor: string; seen: string[] } | undefined> {
    const last = (await canvas.events(id, undefined)).at(-1);
    return last && { cursor: last.timestamp, seen: [last.id] };
  }

  /**
   * Reports the conversation's steps until it stops running, then its last message or error, to `reporter` and any
   * added meanwhile. From `start` on (the events up to it already reported or not to be), or, without it, from the
   * conversation's beginning. A pull request its last message names is tagged on it, so feedback there finds it.
   */
  async relay(canvas: Canvas, id: string, start: { cursor: string; seen: string[] } | undefined, reporter: Reporter): Promise<void> {
    const running = this.#relays.get(id);
    if (running) {
      running.reporters.push(reporter);
      return;
    }
    const relay: Relay = { stopped: false, reporters: [reporter] };
    this.#relays.set(id, relay);
    const seen = new Set<string>(start?.seen);
    let cursor = start?.cursor;
    let lastText: string | null = null;
    let error: string | null = null;
    let sawRunning = false;
    const began = Date.now();
    const report = async (content: ActivityContent) => {
      for (const r of relay.reporters) await r.final(content).catch((e) => log("report", { id, error: String(e) }));
    };
    try {
      for (;;) {
        // A run that never starts, or never ends, stops being reported on
        const waited = Date.now() - began;
        if ((!sawRunning && waited > 5 * 60_000) || waited > 12 * 3_600_000) {
          await report({ type: "error", body: "The conversation in Elysium didn't finish in time; it may still be there to look at." });
          return;
        }
        await new Promise((resolve) => setTimeout(resolve, this.#config.pollMs));
        for (const event of await canvas.events(id, cursor)) {
          if (seen.has(event.id)) continue;
          seen.add(event.id);
          cursor = event.timestamp;
          const action = actionOf(event);
          if (action) {
            for (const r of relay.reporters) await r.action?.(action).catch((e) => log("action", { id, error: String(e) }));
          }
          lastText = agentText(event) ?? lastText;
          if (event.kind.endsWith("ErrorEvent")) error = event.error ?? event.detail ?? error;
        }
        const conversation = await canvas.conversation(id);
        const status = conversation?.execution_status ?? "error";
        if (status === "running") sawRunning = true;
        // A new message can take a moment to start the run: idle before it has run once isn't the end
        if (TERMINAL.has(status) && (sawRunning || status !== "idle" || relay.stopped)) {
          this.#relays.delete(id); // a message from now on starts a relay of its own
          await report(finalActivity(status, lastText, relay.stopped, error));
          const pr = pullRequestIn(lastText);
          if (pr && conversation && conversation.tags?.githubpr !== pr) {
            await canvas.tag(id, { githubpr: pr }).catch((e) => log("tag", { id, error: String(e) }));
          }
          log("reported", { id, status, canvas: canvas.target.name, pr });
          return;
        }
      }
    } catch (e) {
      log("relay failed", { id, error: String(e) });
      await report({ type: "error", body: `Lost track of the conversation: ${String(e)}` });
    } finally {
      if (this.#relays.get(id) === relay) this.#relays.delete(id);
    }
  }

  /** After a restart: report the outcome of the conversations the bridge started that are still running. */
  async resumeRunning(): Promise<void> {
    for (const canvas of this.#canvases) {
      const running = await canvas.runningFromBridge().catch((e) => {
        log("resume failed", { canvas: canvas.target.name, error: String(e) });
        return [];
      });
      for (const conversation of running) {
        const tags = conversation.tags ?? {};
        const [repo, number] = (tags.githubpr ?? "").split("#");
        const reporter = tags.linearsession
          ? this.#linearReporter(tags.linearsession)
          : tags.githubauthor && repo && number
            ? this.#githubReporter(canvas, conversation.id, repo, Number(number), tags.githubauthor)
            : tags.sentrytriage && tags.linearissueid
              ? this.#commentReporter(canvas, conversation.id, tags.linearissueid, tags.sentrytriage.toUpperCase())
              : tags.discordthread
                ? this.#discordReporter(canvas, conversation.id, tags.discordthread, tags.discorduser)
                : null;
        if (!reporter) continue;
        // A new status message in the thread: the one before the restart isn't edited any more
        if (reporter instanceof DiscordReporter) await reporter.begin();
        log("resuming", { id: conversation.id, canvas: canvas.target.name });
        // What happened while the bridge was down isn't reported step by step, only the outcome
        void this.relay(canvas, conversation.id, await this.#latest(canvas, conversation.id), reporter);
      }
    }
  }
}

// --- HTTP ------------------------------------------------------------------------------------------------------------

const MAX_BODY = 5 * 1024 * 1024;

async function readBody(request: IncomingMessage): Promise<Buffer | null> {
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of request) {
    size += (chunk as Buffer).length;
    if (size > MAX_BODY) return null;
    chunks.push(chunk as Buffer);
  }
  return Buffer.concat(chunks);
}

function header(request: IncomingMessage, name: string): string | undefined {
  const value = request.headers[name];
  return Array.isArray(value) ? value[0] : value;
}

export function server(
  config: Config,
  bridge: Bridge,
  metaos: MetaOS | null = config.metaos ? new MetaOS(config.metaos) : null,
  sentry: Sentry | null = config.sentry ? new Sentry(config.sentry) : null,
): Server {
  return createServer(async (request: IncomingMessage, response: ServerResponse) => {
    const reply = (status: number, text: string) => response.writeHead(status, { "Content-Type": "text/plain" }).end(text);
    if (request.method === "GET" && request.url === "/healthz") return reply(200, "ok");
    // MetaOS' and Sentry's MCP servers, for the Canvases only: the tunnel doesn't route them, NetworkPolicy lets only
    // them reach them, and anything that came through Cloudflare anyway is turned away
    const mcp = [
      { path: "/mcp/metaos", name: "MetaOS", upstream: metaos },
      { path: "/mcp/sentry", name: "Sentry", upstream: sentry },
    ].find(({ path, upstream }) => upstream && (request.url === path || request.url?.startsWith(`${path}?`)));
    if (mcp?.upstream) {
      if (header(request, "cf-connecting-ip") || header(request, "cf-ray")) return reply(404, "not found");
      const body = await readBody(request);
      if (!body) return reply(413, "too large");
      try {
        await mcp.upstream.proxy(request, response, body);
      } catch (error) {
        log(`${mcp.name} proxy failed`, { error: String(error) });
        if (!response.headersSent) reply(502, `${mcp.name} isn't answering`);
        else response.end();
      }
      return;
    }
    const github = request.url === "/github/webhook" && config.githubWebhookSecret;
    const sentryHook = request.url === "/sentry/webhook" && config.sentryIssues;
    if (request.method !== "POST" || (request.url !== "/linear/webhook" && !github && !sentryHook)) {
      return reply(404, "not found");
    }
    const body = await readBody(request);
    if (!body) return reply(413, "too large");
    const remote = header(request, "cf-connecting-ip") ?? request.socket.remoteAddress;

    if (sentryHook) {
      if (!verifySentry(body, header(request, "sentry-hook-signature"), config.sentryIssues!.webhookSecret)) {
        log("rejected webhook", { from: "sentry", remote });
        return reply(401, "invalid signature");
      }
      // Sentry wants the answer within a second; the work follows it
      reply(200, "ok");
      const resource = header(request, "sentry-hook-resource") ?? "";
      const delivery = header(request, "request-id") ?? randomUUID();
      void bridge.handleSentry(resource, delivery, JSON.parse(body.toString("utf8")) as SentryIssueEvent);
      return;
    }

    if (github) {
      if (!verifyGitHub(body, header(request, "x-hub-signature-256"), config.githubWebhookSecret!)) {
        log("rejected webhook", { from: "github", remote });
        return reply(401, "invalid signature");
      }
      const event = header(request, "x-github-event") ?? "";
      const payload = JSON.parse(body.toString("utf8"));
      // A pull request merged or closed: its branch's preview is done with
      // A deploy that succeeded: the issues waiting for it are done (sentry-issues.ts)
      // A deploy that ended, done or failed: said on Discord, if there's a channel for it
      const run = config.discord?.notifyChannelId ? deployRunOf(event, payload, config.discord.deploy) : null;
      if (run) void bridge.notifyDeploy(run, header(request, "x-github-delivery") ?? randomUUID());
      const deployed = config.sentryIssues ? deployedSha(event, payload, config.sentryIssues.deploy) : null;
      if (deployed) {
        reply(202, "deploy noted");
        void bridge.handleDeploy(deployed, header(request, "x-github-delivery") ?? randomUUID());
        return;
      }
      const closed = config.previews ? closedBranch(event, payload) : null;
      if (closed) {
        reply(202, "previews told");
        void previewsDone(config.previews!, closed).catch((e) => log("previews failed", { branch: closed, error: String(e) }));
        return;
      }
      const asked = requestOf(event, header(request, "x-github-delivery") ?? randomUUID(), payload, config.githubLogin);
      reply(202, asked ? "on it" : "nothing to do");
      if (asked) void bridge.handleGitHub(asked);
      return;
    }

    if (!verifyWebhook(body, header(request, "linear-signature"), config.linearWebhookSecret)) {
      log("rejected webhook", { from: "linear", remote });
      return reply(401, "invalid signature");
    }
    // Linear wants the answer within 5 seconds; the work follows it
    reply(200, "ok");
    const event = JSON.parse(body.toString("utf8")) as AgentSessionEvent | LinearIssueEvent;
    if (event.type === "Issue") void bridge.handleLinearIssue(event as LinearIssueEvent);
    else void bridge.handle(event as AgentSessionEvent);
  });
}

if (import.meta.main) {
  const config = configFromEnv(process.env);
  const bridge = new Bridge(config);
  const http = server(config, bridge);
  http.listen(config.port, () =>
    log("listening", {
      port: config.port,
      github: !!config.githubWebhookSecret,
      metaos: !!config.metaos,
      sentryIssues: !!config.sentryIssues,
      discord: !!config.discord,
    }),
  );
  // Discord first, so a resumed conversation's thread is known, and a reply in it finds it
  bridge
    .startDiscord()
    .catch((e) => log("discord failed", { error: String(e) }))
    .then(() => bridge.resumeRunning())
    .catch((e) => log("resume failed", { error: String(e) }));
  process.on("SIGTERM", () => {
    bridge.stopDiscord();
    http.close(() => process.exit(0));
  });
}
