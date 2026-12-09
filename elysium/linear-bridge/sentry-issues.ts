// Sentry's issues as Linear's, and back (infra/elysium/README.md, "Sentry's issues in Linear"), for the bridge
// (bridge.ts), which gives it what Sentry, Linear and GitHub send and its clients of them. Sentry says what's broken
// and whether it still is; Linear is where the team decides what's done about it; GitHub has the fix. So:
//
// - A new issue in Sentry is a Linear issue of team OG, in triage, labelled Sentry, with the Sentry issue attached,
//   once (found again by that attachment, so this keeps no state), and at most so many a day; Elysium looks into it
//   and says what it found there (bridge.ts, analyse).
// - One that comes back in Sentry (regressed, escalating, or unresolved by someone) is back in triage, with a comment;
//   one someone resolved or archived in Sentry is done or canceled in Linear.
// - A Linear issue done is its Sentry issues resolved; one canceled is theirs archived until they escalate.
// - Linear's GitHub integration moves an issue to Merged once its pull request is merged; once the deploy that has it
//   succeeds (GitHub's workflow_run of Build and Deploy on master), it's done. Done means it's live.
//
// What this does in Sentry it does as its internal integration (Elysium Canvas MCP), whose own changes come back as
// webhooks that it leaves be; and every change is made only where it isn't so already, so neither side echoes the
// other. Node's own modules only, as bridge.ts.

import { createHmac, timingSafeEqual } from "node:crypto";

// --- Configuration ---------------------------------------------------------------------------------------------------

export interface SentryIssuesConfig {
  /** The internal integration's client secret, which Sentry signs its webhooks with */
  webhookSecret: string;
  /** The internal integration's token, for Sentry's API */
  apiToken: string;
  /** Sentry's API, the organization's region's, e.g. https://us.sentry.io */
  apiUrl: string;
  /** The organization's slug, e.g. ogrodje: its issues are at https://ogrodje.sentry.io/issues/<id>/ */
  org: string;
  /** The Linear team the issues go to, by its key, e.g. OG */
  team: string;
  /** The label they get, made if there's none */
  label: string;
  /** The Linear state an issue waits in between its pull request's merge and its deploy */
  mergedState: string;
  /** New Linear issues a day, at most: Linear's free plan stops at 250 that aren't archived */
  dailyLimit: number;
  /** The deploy: a successful run of this workflow on this branch of this repository is what's merged, live */
  deploy: { repo: string; workflow: string; branch: string };
  /** Whether Elysium looks into each new issue (a conversation in the team's Canvas, its answer as a comment) */
  analyse: boolean;
}

export function sentryIssuesConfigFromEnv(env: NodeJS.ProcessEnv): SentryIssuesConfig | undefined {
  if (!env.SENTRY_WEBHOOK_SECRET || !env.SENTRY_API_TOKEN) return undefined;
  return {
    webhookSecret: env.SENTRY_WEBHOOK_SECRET,
    apiToken: env.SENTRY_API_TOKEN,
    apiUrl: (env.SENTRY_API_URL ?? "https://us.sentry.io").replace(/\/$/, ""),
    org: env.SENTRY_ORG ?? "ogrodje",
    team: env.LINEAR_TEAM ?? "OG",
    label: env.SENTRY_LABEL ?? "Sentry",
    mergedState: env.LINEAR_MERGED_STATE ?? "Merged",
    dailyLimit: Number(env.SENTRY_DAILY_LIMIT ?? 20),
    deploy: {
      repo: env.DEPLOY_REPO ?? "ogrodje/metaos",
      workflow: env.DEPLOY_WORKFLOW ?? "Build and Deploy",
      branch: env.DEPLOY_BRANCH ?? "master",
    },
    analyse: (env.SENTRY_ANALYSE ?? "true") !== "false",
  };
}

function log(message: string, fields: Record<string, unknown> = {}): void {
  console.log(JSON.stringify({ time: new Date().toISOString(), message, ...fields }));
}

// --- Sentry's webhook ------------------------------------------------------------------------------------------------

/** Sentry signs the raw body with HMAC-SHA256 of the integration's client secret, as hex, in `sentry-hook-signature`. */
export function verifySentry(rawBody: Buffer, signature: string | undefined, secret: string): boolean {
  if (!signature) return false;
  const expected = Buffer.from(createHmac("sha256", secret).update(rawBody).digest("hex"));
  const actual = Buffer.from(signature);
  return expected.length === actual.length && timingSafeEqual(expected, actual);
}

/** The parts of a Sentry issue the sync reads, as its webhooks and its API have it. */
export interface SentryIssue {
  id: string;
  shortId: string;
  title: string;
  culprit?: string | null;
  level?: string | null;
  status?: string | null;
  substatus?: string | null;
  priority?: string | null;
  issueCategory?: string | null;
  count?: string | number | null;
  userCount?: number | null;
  firstSeen?: string | null;
  lastSeen?: string | null;
  project?: { slug?: string | null } | null;
}

/**
 * An issue webhook (`sentry-hook-resource: issue`). Its actor is a user (`{type: "user", id, name}`), an integration
 * (`{type: "application", id: <its uuid>}`) or Sentry itself (`{type: "application", id: "sentry"}`: a regression,
 * an escalation, an archive that ran out, an auto-resolve).
 */
export interface SentryIssueEvent {
  action: string;
  actor?: { type?: string; id?: string | number; name?: string } | null;
  data: { issue: SentryIssue; resolution_type?: string };
}

/** Whether it's an integration's doing, so this one's own, which comes back as a webhook too: not Sentry's, nor a person's. */
export function bySelf(event: SentryIssueEvent): boolean {
  return event.actor?.type === "application" && String(event.actor.id) !== "sentry";
}

/** Whether a person did it, in Sentry's UI or with their token. */
function byPerson(event: SentryIssueEvent): boolean {
  return event.actor?.type === "user";
}

// --- Sentry's API, as the integration --------------------------------------------------------------------------------

export class SentryApi {
  #config: SentryIssuesConfig;

  constructor(config: SentryIssuesConfig) {
    this.#config = config;
  }

  async #request<T>(method: string, path: string, body?: unknown): Promise<T> {
    const response = await fetch(`${this.#config.apiUrl}/api/0/organizations/${this.#config.org}${path}`, {
      method,
      headers: {
        Authorization: `Bearer ${this.#config.apiToken}`,
        ...(body === undefined ? {} : { "Content-Type": "application/json" }),
      },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
    if (!response.ok) throw new Error(`Sentry ${method} ${path}: ${response.status} ${await response.text()}`);
    const text = await response.text();
    return (text ? JSON.parse(text) : null) as T;
  }

  issue(id: string): Promise<SentryIssue> {
    return this.#request("GET", `/issues/${id}/`);
  }

  async resolve(id: string): Promise<void> {
    await this.#request("PUT", `/issues/${id}/`, { status: "resolved", statusDetails: {} });
  }

  /** Archived until it escalates: it comes back, as a webhook, if it gets worse. */
  async archive(id: string): Promise<void> {
    await this.#request("PUT", `/issues/${id}/`, {
      status: "ignored",
      substatus: "archived_until_escalating",
      statusDetails: {},
    });
  }

  /** A comment on the issue: Sentry's notes, which its API has though its docs don't (`/notes/`, its UI's). */
  async comment(id: string, text: string): Promise<void> {
    await this.#request("POST", `/issues/${id}/notes/`, { text });
  }
}

// --- Linear, as the app Elysium --------------------------------------------------------------------------------------

/** What of Linear the sync needs: bridge.ts' Linear, which asks as Elysium. */
export interface GraphQL {
  graphql<T>(query: string, variables: Record<string, unknown>): Promise<T>;
}

export interface LinearState {
  id: string;
  name: string;
  type: string;
  position: number;
}

export interface LinearTeam {
  id: string;
  key: string;
  triage: string | null;
  states: LinearState[];
}

export interface LinearIssue {
  id: string;
  identifier: string;
  url: string;
  state: { id: string; name: string; type: string };
  attachments: string[];
}

const ISSUE_FIELDS = "id identifier url state { id name type } attachments { nodes { url } }";

type IssueNode = Omit<LinearIssue, "attachments"> & { attachments: { nodes: { url: string }[] } };

function issueOf(node: IssueNode): LinearIssue {
  return { ...node, attachments: node.attachments.nodes.map((a) => a.url) };
}

/** Linear's side of the sync: its team, its issues and their attachments. */
export class LinearIssues {
  #api: GraphQL;
  #config: SentryIssuesConfig;
  #team: { team: LinearTeam; at: number } | undefined;
  #labels: string[] | undefined;

  constructor(api: GraphQL, config: SentryIssuesConfig) {
    this.#api = api;
    this.#config = config;
  }

  /** The team, its triage state and its states, asked for again after an hour, as they're changed in Linear's UI. */
  async team(): Promise<LinearTeam> {
    if (this.#team && Date.now() - this.#team.at < 3_600_000) return this.#team.team;
    const data = await this.#api.graphql<{
      teams: {
        nodes: {
          id: string;
          key: string;
          triageEnabled: boolean;
          triageIssueState: { id: string } | null;
          states: { nodes: LinearState[] };
        }[];
      };
    }>(
      `query($key: String!) { teams(filter: { key: { eq: $key } }) { nodes {
         id key triageEnabled triageIssueState { id } states { nodes { id name type position } } } } }`,
      { key: this.#config.team },
    );
    const node = data.teams.nodes[0];
    if (!node) throw new Error(`Linear has no team ${this.#config.team}`);
    const team = {
      id: node.id,
      key: node.key,
      triage: node.triageEnabled ? (node.triageIssueState?.id ?? null) : null,
      states: node.states.nodes,
    };
    this.#team = { team, at: Date.now() };
    return team;
  }

  /** The labels a new issue gets: the sync's own, made if there's none, and Bug where the workspace has one. */
  async labels(): Promise<string[]> {
    if (this.#labels) return this.#labels;
    const find = async (name: string) =>
      (
        await this.#api.graphql<{ issueLabels: { nodes: { id: string; name: string }[] } }>(
          `query($name: String!) { issueLabels(filter: { name: { eqIgnoreCase: $name } }) { nodes { id name } } }`,
          { name },
        )
      ).issueLabels.nodes[0]?.id;
    let own = await find(this.#config.label);
    if (!own) {
      const made = await this.#api.graphql<{ issueLabelCreate: { issueLabel: { id: string } } }>(
        `mutation($input: IssueLabelCreateInput!) { issueLabelCreate(input: $input) { issueLabel { id } } }`,
        { input: { name: this.#config.label, color: "#362D59", description: "From Sentry, kept in step with it" } },
      );
      own = made.issueLabelCreate.issueLabel.id;
    }
    const bug = await find("Bug");
    this.#labels = bug ? [own, bug] : [own];
    return this.#labels;
  }

  /** The Linear issue a URL is attached to, if any. */
  async withAttachment(url: string): Promise<LinearIssue | null> {
    const data = await this.#api.graphql<{ attachmentsForURL: { nodes: { issue: IssueNode | null }[] } }>(
      `query($url: String!) { attachmentsForURL(url: $url) { nodes { issue { ${ISSUE_FIELDS} } } } }`,
      { url },
    );
    const node = data.attachmentsForURL.nodes.find((n) => n.issue)?.issue;
    return node ? issueOf(node) : null;
  }

  async issue(id: string): Promise<LinearIssue | null> {
    const data = await this.#api.graphql<{ issue: IssueNode | null }>(
      `query($id: String!) { issue(id: $id) { ${ISSUE_FIELDS} } }`,
      { id },
    );
    return data.issue ? issueOf(data.issue) : null;
  }

  /** How many of the sync's issues were made since `since`: its own label's, in its team. */
  async madeSince(since: Date): Promise<number> {
    const [label] = await this.labels();
    const team = await this.team();
    const data = await this.#api.graphql<{ issues: { nodes: { id: string }[] } }>(
      `query($team: ID!, $label: ID!, $since: DateTimeOrDuration!) {
         issues(first: 250, includeArchived: true, filter: {
           team: { id: { eq: $team } }, labels: { id: { eq: $label } }, createdAt: { gte: $since } }) { nodes { id } } }`,
      { team: team.id, label, since: since.toISOString() },
    );
    return data.issues.nodes.length;
  }

  async create(input: {
    title: string;
    description: string;
    priority: number;
    stateId: string | null;
    attachment: { url: string; title: string; subtitle: string };
  }): Promise<LinearIssue> {
    const team = await this.team();
    const labelIds = await this.labels();
    const made = await this.#api.graphql<{ issueCreate: { issue: { id: string; identifier: string; url: string } } }>(
      `mutation($input: IssueCreateInput!) { issueCreate(input: $input) { issue { id identifier url } } }`,
      {
        input: {
          teamId: team.id,
          title: input.title,
          description: input.description,
          priority: input.priority,
          labelIds,
          ...(input.stateId ? { stateId: input.stateId } : {}),
        },
      },
    );
    const issue = made.issueCreate.issue;
    await this.#api.graphql(
      `mutation($input: AttachmentCreateInput!) { attachmentCreate(input: $input) { success } }`,
      { input: { issueId: issue.id, ...input.attachment } },
    );
    return (await this.issue(issue.id)) ?? { ...issue, state: { id: "", name: "", type: "" }, attachments: [input.attachment.url] };
  }

  async move(issueId: string, stateId: string): Promise<void> {
    await this.#api.graphql(
      `mutation($id: String!, $stateId: String!) { issueUpdate(id: $id, input: { stateId: $stateId }) { success } }`,
      { id: issueId, stateId },
    );
  }

  async comment(issueId: string, body: string): Promise<void> {
    await this.#api.graphql(
      `mutation($input: CommentCreateInput!) { commentCreate(input: $input) { success } }`,
      { input: { issueId, body } },
    );
  }

  /** The team's issues waiting for their deploy, in the Merged state. */
  async merged(): Promise<LinearIssue[]> {
    const team = await this.team();
    const data = await this.#api.graphql<{ issues: { nodes: IssueNode[] } }>(
      `query($team: ID!, $state: String!) {
         issues(first: 100, filter: { team: { id: { eq: $team } }, state: { name: { eq: $state } } }) {
           nodes { ${ISSUE_FIELDS} } } }`,
      { team: team.id, state: this.#config.mergedState },
    );
    return data.issues.nodes.map(issueOf);
  }
}

// --- GitHub, as elysium-og -------------------------------------------------------------------------------------------

/** What of GitHub the deploy sweep needs: bridge.ts' GitHub. */
export interface PullRequests {
  pullRequest(repo: string, number: number): Promise<{ merged?: boolean; merge_commit_sha?: string | null }>;
  /** GitHub's compare of two commits: `ahead` or `identical` when `head` has `base` */
  compare(repo: string, base: string, head: string): Promise<{ status: string }>;
}

/** A successful run of the deploy workflow, from GitHub's `workflow_run` event, as the commit it deployed. */
export function deployedSha(event: string, payload: Record<string, any>, deploy: SentryIssuesConfig["deploy"]): string | null {
  if (event !== "workflow_run" || payload.action !== "completed") return null;
  const run = payload.workflow_run;
  if (payload.repository?.full_name !== deploy.repo || run?.name !== deploy.workflow) return null;
  if (run.conclusion !== "success" || run.head_branch !== deploy.branch) return null;
  return typeof run.head_sha === "string" ? run.head_sha : null;
}

// --- What's said where -----------------------------------------------------------------------------------------------

/** A Sentry issue's page, as its attachment in Linear has it: the same URL however the issue was come by. */
export function sentryUrl(org: string, id: string): string {
  return `https://${org}.sentry.io/issues/${id}/`;
}

/** The Sentry issues among a Linear issue's attachments, by their IDs. */
export function sentryIdsIn(attachments: string[], org: string): string[] {
  const pattern = new RegExp(`^https://(?:${org}\\.sentry\\.io|sentry\\.io/organizations/${org})/issues/(\\d+)`);
  return [...new Set(attachments.flatMap((url) => url.match(pattern)?.[1] ?? []))];
}

/** A Linear issue's pull requests, as Linear's GitHub integration attaches them: `owner/name` and number. */
export function pullRequestsIn(attachments: string[]): { repo: string; number: number }[] {
  return attachments.flatMap((url) => {
    const match = url.match(/^https:\/\/github\.com\/([\w.-]+\/[\w.-]+)\/pull\/(\d+)/);
    return match ? [{ repo: match[1], number: Number(match[2]) }] : [];
  });
}

/** Linear's priority for a Sentry issue: urgent if fatal, else Sentry's own priority, else none. */
export function priorityOf(issue: SentryIssue): number {
  if (issue.level === "fatal") return 1;
  return { high: 2, medium: 3, low: 4 }[issue.priority ?? ""] ?? 0;
}

function when(iso: string | null | undefined): string {
  return iso ? `${iso.slice(0, 16).replace("T", " ")} UTC` : "?";
}

function plural(n: number, one: string): string {
  return `${n} ${one}${n === 1 ? "" : "s"}`;
}

function counts(issue: SentryIssue): string {
  return `${plural(Number(issue.count ?? 0), "event")}, ${plural(issue.userCount ?? 0, "user")}`;
}

/** The title of the Linear issue: Sentry's short ID and title, within Linear's length. */
export function titleOf(issue: SentryIssue): string {
  const title = `${issue.shortId}: ${issue.title}`;
  return title.length <= 250 ? title : `${title.slice(0, 249)}…`;
}

/** What the Linear issue says of the Sentry issue, and what's done with it. */
export function descriptionOf(issue: SentryIssue, url: string, analyse: boolean): string {
  const kind = issue.issueCategory && issue.issueCategory !== "error" ? `${issue.issueCategory} issue` : (issue.level ?? "error");
  return [
    `[${issue.shortId}](${url}) in Sentry: ${issue.title}`,
    "",
    `- **Where:** ${issue.culprit ? `\`${issue.culprit}\`` : "?"}`,
    `- **What:** ${kind}${issue.priority ? `, ${issue.priority} priority` : ""}${issue.project?.slug ? `, project ${issue.project.slug}` : ""}`,
    `- **How often:** ${counts(issue)}, first seen ${when(issue.firstSeen)}`,
    "",
    (analyse ? "Elysium is looking into it, and says what it found in a comment. " : "") +
      "Delegate it to Elysium to have it fixed, or take it yourself. Canceling it archives it in Sentry until it " +
      "escalates; once its fix is deployed, it's done, and resolved in Sentry. Should Sentry see it again, it's back " +
      "in triage.",
  ].join("\n");
}

/** Why a Linear issue is back: Sentry's word for it, or who unresolved it (which Sentry calls regressed too). */
export function comeBack(issue: SentryIssue, url: string, person?: string): string {
  const why = person
    ? `unresolved by ${person}`
    : issue.substatus === "regressed"
      ? "regressed: it happened again after it was resolved"
      : issue.substatus === "escalating"
        ? "escalating: it happens far more than it did"
        : "unresolved again";
  return `[${issue.shortId}](${url}) is back in Sentry, ${why}. ${counts(issue)}, last seen ${when(issue.lastSeen)}.`;
}

// --- The sync --------------------------------------------------------------------------------------------------------

/** How the bridge has Elysium look into a new issue: a conversation whose answer is a comment on the Linear issue. */
export type Analyse = (linear: LinearIssue, sentry: SentryIssue, url: string) => Promise<void>;

/** The start of the day in UTC, which the daily limit counts from. */
function today(now: Date): Date {
  return new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate()));
}

export class SentryIssues {
  readonly config: SentryIssuesConfig;
  #sentry: Pick<SentryApi, "issue" | "resolve" | "archive" | "comment">;
  #linear: LinearIssues;
  #github: PullRequests | null;
  #analyse: Analyse | null;
  #now: () => Date;
  /** Told of each new issue once it's in Linear, e.g. to say so on Discord (bridge.ts); what it throws is only logged */
  onTaken: Analyse | null = null;

  constructor(
    config: SentryIssuesConfig,
    sentry: Pick<SentryApi, "issue" | "resolve" | "archive" | "comment">,
    linear: LinearIssues,
    github: PullRequests | null,
    analyse: Analyse | null,
    now = () => new Date(),
  ) {
    this.config = config;
    this.#sentry = sentry;
    this.#linear = linear;
    this.#github = github;
    this.#analyse = analyse;
    this.#now = now;
  }

  // --- From Sentry

  async fromSentry(event: SentryIssueEvent): Promise<void> {
    const issue = event.data?.issue;
    if (!issue?.id) return;
    if (bySelf(event)) return log("sentry: its own", { action: event.action, issue: issue.shortId });
    log("sentry", { action: event.action, issue: issue.shortId, actor: event.actor?.type ?? null });
    const url = sentryUrl(this.config.org, issue.id);
    if (event.action === "created") await this.#take(issue, url);
    else if (event.action === "unresolved") await this.#back(issue, url, byPerson(event) ? (event.actor?.name ?? "someone") : undefined);
    else if (event.action === "resolved") await this.#settled(issue, url, "completed", event);
    else if (event.action === "archived" || event.action === "ignored") await this.#settled(issue, url, "canceled", event);
  }

  /** A new issue in Sentry: its Linear issue, once, within the day's limit. */
  async #take(issue: SentryIssue, url: string): Promise<LinearIssue | null> {
    const existing = await this.#linear.withAttachment(url);
    if (existing) return existing;
    const made = await this.#linear.madeSince(today(this.#now()));
    if (made >= this.config.dailyLimit) {
      log("sentry: over the day's limit", { issue: issue.shortId, made });
      await this.#sentry
        .comment(
          issue.id,
          `Not taken to Linear: ${made} new issues went there today already, the most a day. It will be if it comes ` +
            "back; or create it there by hand.",
        )
        .catch((e) => log("sentry comment", { issue: issue.shortId, error: String(e) }));
      return null;
    }
    const team = await this.#linear.team();
    const linear = await this.#linear.create({
      title: titleOf(issue),
      description: descriptionOf(issue, url, this.config.analyse && !!this.#analyse),
      priority: priorityOf(issue),
      stateId: team.triage,
      attachment: { url, title: issue.shortId, subtitle: issue.culprit ?? issue.title },
    });
    log("sentry: in linear", { issue: issue.shortId, linear: linear.identifier });
    if (this.onTaken) await this.onTaken(linear, issue, url).catch((e) => log("sentry: taken", { issue: issue.shortId, error: String(e) }));
    await this.#sentry
      .comment(issue.id, `In Linear as [${linear.identifier}](${linear.url}).`)
      .catch((e) => log("sentry comment", { issue: issue.shortId, error: String(e) }));
    if (this.config.analyse && this.#analyse) {
      await this.#analyse(linear, issue, url).catch((e) => log("analyse", { issue: issue.shortId, error: String(e) }));
    }
    return linear;
  }

  /** Back in Sentry: its Linear issue back in triage, if it was settled, with a word why; or made, if it has none. */
  async #back(issue: SentryIssue, url: string, person?: string): Promise<void> {
    const linear = await this.#linear.withAttachment(url);
    if (!linear) {
      await this.#take(issue, url);
      return;
    }
    if (["completed", "canceled", "duplicate"].includes(linear.state.type)) {
      await this.#linear.move(linear.id, await this.#reopened());
    }
    await this.#linear.comment(linear.id, comeBack(issue, url, person));
  }

  /** Where an issue goes back to: triage, or without it the team's first unstarted state. */
  async #reopened(): Promise<string> {
    const team = await this.#linear.team();
    if (team.triage) return team.triage;
    const first = [...team.states].filter((s) => s.type === "unstarted").sort((a, b) => a.position - b.position)[0];
    if (!first) throw new Error(`Linear team ${team.key} has no unstarted state`);
    return first.id;
  }

  /**
   * Resolved or archived in Sentry by a person: its Linear issue done or canceled, if it's open. Sentry's own resolve
   * (it hasn't happened for a while, as the project's set to) only says so there: a person decides.
   */
  async #settled(issue: SentryIssue, url: string, type: "completed" | "canceled", event: SentryIssueEvent): Promise<void> {
    const linear = await this.#linear.withAttachment(url);
    if (!linear || ["completed", "canceled", "duplicate"].includes(linear.state.type)) return;
    if (!byPerson(event)) {
      await this.#linear.comment(
        linear.id,
        `Sentry ${type === "completed" ? "resolved" : "archived"} [${issue.shortId}](${url}) by itself` +
          `${event.data.resolution_type === "autoresolve" ? ", as it hasn't happened for a while" : ""}. Close this if that's so.`,
      );
      return;
    }
    const team = await this.#linear.team();
    const state = [...team.states].filter((s) => s.type === type).sort((a, b) => a.position - b.position)[0];
    if (!state) return;
    await this.#linear.move(linear.id, state.id);
    const who = event.actor?.name ? ` by ${event.actor.name}` : "";
    await this.#linear.comment(
      linear.id,
      `[${issue.shortId}](${url}) was ${type === "completed" ? "resolved" : "archived"} in Sentry${who}, so this is ${state.name}.`,
    );
  }

  // --- From Linear

  /** A Linear issue whose state changed: done is its Sentry issues resolved, canceled is them archived. */
  async fromLinear(issueId: string): Promise<void> {
    const linear = await this.#linear.issue(issueId);
    if (!linear) return;
    const ids = sentryIdsIn(linear.attachments, this.config.org);
    if (!ids.length) return;
    const type = linear.state.type;
    if (type !== "completed" && type !== "canceled") return;
    log("linear", { issue: linear.identifier, state: linear.state.name, sentry: ids });
    for (const id of ids) {
      const sentry = await this.#sentry.issue(id);
      if (type === "completed" && sentry.status !== "resolved") {
        await this.#sentry.resolve(id);
        await this.#sentry
          .comment(id, `Resolved: [${linear.identifier}](${linear.url}) is ${linear.state.name}.`)
          .catch((e) => log("sentry comment", { id, error: String(e) }));
      } else if (type === "canceled" && sentry.status === "unresolved") {
        await this.#sentry.archive(id);
        await this.#sentry
          .comment(id, `Archived until it escalates: [${linear.identifier}](${linear.url}) was ${linear.state.name.toLowerCase()}.`)
          .catch((e) => log("sentry comment", { id, error: String(e) }));
      }
    }
  }

  // --- From GitHub: a deploy

  /**
   * A deploy that succeeded: the team's issues in Merged whose merged pull requests it has are done, so, through
   * fromLinear, resolved in Sentry. Pull requests of other repositories have no deploy here: merged is done for them.
   */
  async deployed(sha: string): Promise<string[]> {
    const github = this.#github;
    if (!github) return [];
    const team = await this.#linear.team();
    const done = [...team.states].filter((s) => s.type === "completed").sort((a, b) => a.position - b.position)[0];
    if (!done) return [];
    const moved: string[] = [];
    for (const issue of await this.#linear.merged()) {
      const pulls = pullRequestsIn(issue.attachments);
      if (!pulls.length) continue;
      let merged = 0;
      let live = true;
      for (const pull of pulls) {
        const pr = await github.pullRequest(pull.repo, pull.number);
        if (!pr.merged || !pr.merge_commit_sha) continue;
        merged += 1;
        if (pull.repo !== this.config.deploy.repo) continue;
        const { status } = await github.compare(pull.repo, pr.merge_commit_sha, sha);
        if (status !== "ahead" && status !== "identical") live = false;
      }
      if (!merged || !live) continue;
      await this.#linear.move(issue.id, done.id);
      moved.push(issue.identifier);
      await this.fromLinear(issue.id).catch((e) => log("deployed: sentry", { issue: issue.identifier, error: String(e) }));
    }
    if (moved.length) log("deployed", { sha, done: moved });
    return moved;
  }
}

/** Elysium's first message when it looks into a new issue for triage: a note, not a fix. */
export function analysisPrompt(linear: LinearIssue, sentry: SentryIssue, url: string): string {
  return [
    `You are Elysium, Ogrodje's software agent. Sentry reported a new issue, ${sentry.shortId} (${url}): ` +
      `"${sentry.title}"${sentry.culprit ? `, in \`${sentry.culprit}\`` : ""}. It's Linear issue ${linear.identifier} ` +
      `(${linear.url}), in triage, where a person decides what's done about it. Your part is a short note for them on ` +
      "what's wrong; your last message is posted on the Linear issue for you.",
    "",
    "How to work:",
    "- Read the issue with the `sentry` tools: its latest events, the stack trace, breadcrumbs, tags and trace, how often " +
      "and since when. Look at more than one event.",
    "- The code is in GitHub's `ogrodje` organization: `gh repo clone ogrodje/metaos` in this conversation's working " +
      "directory.",
    "- Change nothing: no branches, commits or pull requests, and nothing in Sentry or Linear.",
    "- End with the note, in Markdown, in 200 words or fewer: what happens and where (file and line), why, which kind it " +
      "is (our bug; a caller's mistake, which MetaOS shouldn't report rather than fix; a dependency's; the " +
      "infrastructure's; noise), how sure you are, and what a fix would be and how big. If you can't tell, say what's " +
      "missing.",
  ].join("\n");
}
