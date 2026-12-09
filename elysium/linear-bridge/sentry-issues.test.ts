// `node --test elysium/linear-bridge/`: Sentry's issues as Linear's, and back, against fakes of Sentry, Linear and GitHub
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import { describe, it } from "node:test";
import {
  bySelf,
  comeBack,
  deployedSha,
  descriptionOf,
  LinearIssues,
  priorityOf,
  pullRequestsIn,
  SentryIssues,
  sentryIdsIn,
  sentryIssuesConfigFromEnv,
  sentryUrl,
  titleOf,
  verifySentry,
} from "./sentry-issues.ts";
import type { LinearIssue, LinearState, SentryIssue, SentryIssueEvent, SentryIssuesConfig } from "./sentry-issues.ts";

const config: SentryIssuesConfig = sentryIssuesConfigFromEnv({ SENTRY_WEBHOOK_SECRET: "whsec", SENTRY_API_TOKEN: "tok" })!;

const STATES: LinearState[] = [
  { id: "s-triage", name: "Triage", type: "triage", position: 0 },
  { id: "s-backlog", name: "Backlog", type: "backlog", position: 1 },
  { id: "s-todo", name: "Todo", type: "unstarted", position: 2 },
  { id: "s-progress", name: "In Progress", type: "started", position: 3 },
  { id: "s-review", name: "In Review", type: "started", position: 4 },
  { id: "s-merged", name: "Merged", type: "started", position: 5 },
  { id: "s-done", name: "Done", type: "completed", position: 6 },
  { id: "s-canceled", name: "Canceled", type: "canceled", position: 7 },
  { id: "s-duplicate", name: "Duplicate", type: "duplicate", position: 8 },
];

function sentryIssue(overrides: Partial<SentryIssue> = {}): SentryIssue {
  return {
    id: "7001",
    shortId: "METAOS-4",
    title: "IllegalArgumentException: More than the maximum allowed number of locales",
    culprit: "org.apache.catalina.connector.Request in parseLocales",
    level: "error",
    status: "unresolved",
    substatus: "new",
    priority: "medium",
    issueCategory: "error",
    count: "8",
    userCount: 0,
    firstSeen: "2026-12-03T10:12:44.000000Z",
    lastSeen: "2026-12-03T12:40:01.000000Z",
    project: { slug: "metaos" },
    ...overrides,
  };
}

const URL_4 = sentryUrl("ogrodje", "7001");

function event(action: string, actor: SentryIssueEvent["actor"], issue = sentryIssue(), extra = {}): SentryIssueEvent {
  return { action, actor, data: { issue, ...extra } };
}
const ANA = { type: "user", id: 12, name: "Ana" };
const SENTRY = { type: "application", id: "sentry", name: "Sentry" };
const SELF = { type: "application", id: "0e4901aa-uuid", name: "Elysium Canvas MCP" };

// --- Fakes ------------------------------------------------------------------------------------------------------------

class FakeSentry {
  statuses = new Map<string, string>([["7001", "unresolved"]]);
  calls: string[] = [];
  comments: { id: string; text: string }[] = [];
  async issue(id: string) {
    return sentryIssue({ id, status: this.statuses.get(id) ?? "unresolved" });
  }
  async resolve(id: string) {
    this.calls.push(`resolve ${id}`);
    this.statuses.set(id, "resolved");
  }
  async archive(id: string) {
    this.calls.push(`archive ${id}`);
    this.statuses.set(id, "ignored");
  }
  async comment(id: string, text: string) {
    this.comments.push({ id, text });
  }
}

class FakeLinear {
  triage: string | null = "s-triage";
  issues: (LinearIssue & { title?: string; description?: string; priority?: number })[] = [];
  moves: { id: string; state: string }[] = [];
  comments: { id: string; body: string }[] = [];
  madeToday = 0;
  async team() {
    return { id: "team-og", key: "OG", triage: this.triage, states: STATES };
  }
  async withAttachment(url: string) {
    return this.issues.find((i) => i.attachments.includes(url)) ?? null;
  }
  async issue(id: string) {
    return this.issues.find((i) => i.id === id) ?? null;
  }
  async madeSince() {
    return this.madeToday;
  }
  async create(input: { title: string; description: string; priority: number; stateId: string | null; attachment: { url: string } }) {
    const n = 200 + this.issues.length;
    const state = STATES.find((s) => s.id === input.stateId) ?? STATES[1];
    const issue = {
      id: `i-${n}`,
      identifier: `OG-${n}`,
      url: `https://linear.app/ogrodje/issue/OG-${n}`,
      state: { id: state.id, name: state.name, type: state.type },
      attachments: [input.attachment.url],
      title: input.title,
      description: input.description,
      priority: input.priority,
    };
    this.issues.push(issue);
    this.madeToday += 1;
    return issue;
  }
  async move(id: string, stateId: string) {
    this.moves.push({ id, state: stateId });
    const issue = this.issues.find((i) => i.id === id);
    const state = STATES.find((s) => s.id === stateId)!;
    if (issue) issue.state = { id: state.id, name: state.name, type: state.type };
  }
  async comment(id: string, body: string) {
    this.comments.push({ id, body });
  }
  async merged() {
    return this.issues.filter((i) => i.state.name === "Merged");
  }
  /** An issue as it's there already */
  add(state: string, attachments: string[]) {
    const s = STATES.find((x) => x.name === state)!;
    const n = 100 + this.issues.length;
    const issue = {
      id: `i-${n}`,
      identifier: `OG-${n}`,
      url: `https://linear.app/ogrodje/issue/OG-${n}`,
      state: { id: s.id, name: s.name, type: s.type },
      attachments,
    };
    this.issues.push(issue);
    return issue;
  }
}

class FakeGitHub {
  pulls = new Map<string, { merged: boolean; merge_commit_sha: string | null }>();
  /** Commits a deploy has: compare(base, head) is `ahead` when base is among head's */
  history = new Map<string, string[]>();
  async pullRequest(repo: string, number: number) {
    return this.pulls.get(`${repo}#${number}`) ?? { merged: false, merge_commit_sha: null };
  }
  async compare(_repo: string, base: string, head: string) {
    if (base === head) return { status: "identical" };
    return { status: this.history.get(head)?.includes(base) ? "ahead" : "behind" };
  }
}

function sync(options: { limit?: number; analyse?: boolean } = {}) {
  const sentry = new FakeSentry();
  const linear = new FakeLinear();
  const github = new FakeGitHub();
  const analysed: { linear: string; sentry: string }[] = [];
  const s = new SentryIssues(
    { ...config, dailyLimit: options.limit ?? config.dailyLimit, analyse: options.analyse ?? true },
    sentry,
    // @ts-expect-error: the fake stands in for Linear
    linear,
    github,
    async (l: LinearIssue, i: SentryIssue) => {
      analysed.push({ linear: l.identifier, sentry: i.shortId });
    },
  );
  return { sentry, linear, github, analysed, sync: s };
}

// --- What's read and said ---------------------------------------------------------------------------------------------

describe("Sentry's webhooks and words", () => {
  const body = JSON.stringify({ action: "created", data: { issue: { id: "1" } } });
  const sign = (text: string, secret = "whsec") => createHmac("sha256", secret).update(text).digest("hex");

  it("Sentry's signature: the raw body's HMAC with the client secret", () => {
    assert.equal(verifySentry(Buffer.from(body), sign(body), "whsec"), true);
    assert.equal(verifySentry(Buffer.from(body), sign(body, "other"), "whsec"), false);
    assert.equal(verifySentry(Buffer.from(`${body} `), sign(body), "whsec"), false);
    assert.equal(verifySentry(Buffer.from(body), undefined, "whsec"), false);
  });

  it("its own doing is an integration's, not Sentry's nor a person's", () => {
    assert.equal(bySelf(event("resolved", SELF)), true);
    assert.equal(bySelf(event("unresolved", SENTRY)), false);
    assert.equal(bySelf(event("resolved", ANA)), false);
    assert.equal(bySelf(event("created", null)), false);
  });

  it("off without the integration's secret and token", () => {
    assert.equal(sentryIssuesConfigFromEnv({ SENTRY_WEBHOOK_SECRET: "x" }), undefined);
    assert.equal(config.apiUrl, "https://us.sentry.io");
    assert.equal(config.team, "OG");
    assert.equal(config.mergedState, "Merged");
  });

  it("a Sentry issue's link, and the Sentry issues and pull requests among a Linear issue's attachments", () => {
    assert.equal(URL_4, "https://ogrodje.sentry.io/issues/7001/");
    assert.deepEqual(
      sentryIdsIn(
        [
          "https://ogrodje.sentry.io/issues/7001/",
          "https://sentry.io/organizations/ogrodje/issues/7002/?project=1",
          "https://ogrodje.sentry.io/issues/7001/events/abc/",
          "https://other.sentry.io/issues/9/",
          "https://github.com/ogrodje/metaos/pull/168",
        ],
        "ogrodje",
      ),
      ["7001", "7002"],
    );
    assert.deepEqual(pullRequestsIn(["https://github.com/ogrodje/metaos/pull/168", "https://github.com/ogrodje/goo/pull/3#x", URL_4]), [
      { repo: "ogrodje/metaos", number: 168 },
      { repo: "ogrodje/goo", number: 3 },
    ]);
  });

  it("priority: urgent if fatal, else Sentry's own", () => {
    assert.equal(priorityOf(sentryIssue({ level: "fatal", priority: "low" })), 1);
    assert.equal(priorityOf(sentryIssue({ priority: "high" })), 2);
    assert.equal(priorityOf(sentryIssue({ priority: "medium" })), 3);
    assert.equal(priorityOf(sentryIssue({ priority: "low" })), 4);
    assert.equal(priorityOf(sentryIssue({ priority: null })), 0);
  });

  it("the title and the description: what it is, where, how often, and what's done with it", () => {
    assert.equal(titleOf(sentryIssue()), "METAOS-4: IllegalArgumentException: More than the maximum allowed number of locales");
    assert.equal(titleOf(sentryIssue({ title: "x".repeat(400) })).length, 250);
    const text = descriptionOf(sentryIssue({ issueCategory: "performance", title: "N+1 Query" }), URL_4, true);
    assert.match(text, /^\[METAOS-4\]\(https:\/\/ogrodje\.sentry\.io\/issues\/7001\/\) in Sentry: N\+1 Query/);
    assert.match(text, /performance issue, medium priority, project metaos/);
    assert.match(text, /8 events, 0 users, first seen 2026-12-03 10:12 UTC/);
    assert.match(text, /Elysium is looking into it/);
    assert.doesNotMatch(descriptionOf(sentryIssue(), URL_4, false), /looking into it/);
  });

  it("why it's back", () => {
    assert.match(comeBack(sentryIssue({ substatus: "regressed" }), URL_4), /regressed: it happened again/);
    assert.match(comeBack(sentryIssue({ substatus: "escalating" }), URL_4), /escalating/);
    assert.match(comeBack(sentryIssue({ substatus: "regressed" }), URL_4, "Ana"), /unresolved by Ana/);
  });

  it("a deploy: Build and Deploy succeeded on master of ogrodje/metaos, as the commit it deployed", () => {
    const run = (over: Record<string, unknown> = {}, payload: Record<string, unknown> = {}) => ({
      action: "completed",
      repository: { full_name: "ogrodje/metaos" },
      workflow_run: { name: "Build and Deploy", conclusion: "success", head_branch: "master", head_sha: "abc", ...over },
      ...payload,
    });
    assert.equal(deployedSha("workflow_run", run(), config.deploy), "abc");
    assert.equal(deployedSha("workflow_run", run({ conclusion: "failure" }), config.deploy), null);
    assert.equal(deployedSha("workflow_run", run({ head_branch: "elysium/x" }), config.deploy), null);
    assert.equal(deployedSha("workflow_run", run({ name: "Elysium's factory" }), config.deploy), null);
    assert.equal(deployedSha("workflow_run", run({}, { action: "requested" }), config.deploy), null);
    assert.equal(deployedSha("workflow_run", run({}, { repository: { full_name: "ogrodje/goo" } }), config.deploy), null);
    assert.equal(deployedSha("pull_request", run(), config.deploy), null);
  });
});

// --- From Sentry ------------------------------------------------------------------------------------------------------

describe("from Sentry", () => {
  it("a new issue is a Linear issue in triage, with the Sentry issue attached, Sentry told, and Elysium looking into it", async () => {
    const { sentry, linear, analysed, sync: s } = sync();
    await s.fromSentry(event("created", SENTRY, sentryIssue({ priority: "high" })));
    assert.equal(linear.issues.length, 1);
    const made = linear.issues[0];
    assert.equal(made.state.type, "triage");
    assert.deepEqual(made.attachments, [URL_4]);
    assert.equal(made.priority, 2);
    assert.match(made.title!, /^METAOS-4: /);
    assert.deepEqual(sentry.comments, [{ id: "7001", text: `In Linear as [OG-200](https://linear.app/ogrodje/issue/OG-200).` }]);
    assert.deepEqual(analysed, [{ linear: "OG-200", sentry: "METAOS-4" }]);
  });

  it("once: one that's in Linear already isn't made again", async () => {
    const { linear, analysed, sync: s } = sync();
    await s.fromSentry(event("created", SENTRY));
    await s.fromSentry(event("created", SENTRY));
    assert.equal(linear.issues.length, 1);
    assert.equal(analysed.length, 1);
  });

  it("whoever's to be told of a new one (Discord) is, once it's in Linear; when that fails, the rest goes on", async () => {
    const { sentry, analysed, sync: s } = sync();
    const told: string[] = [];
    s.onTaken = async (l, i) => {
      told.push(`${i.shortId} ${l.identifier}`);
      throw new Error("Discord is down");
    };
    await s.fromSentry(event("created", SENTRY));
    await s.fromSentry(event("created", SENTRY));
    assert.deepEqual(told, ["METAOS-4 OG-200"]);
    assert.equal(sentry.comments.length, 1);
    assert.equal(analysed.length, 1);
  });

  it("without triage, in the team's default state; without the look, when it's off", async () => {
    const { linear, analysed, sync: s } = sync({ analyse: false });
    linear.triage = null;
    await s.fromSentry(event("created", SENTRY));
    assert.equal(linear.issues[0].state.name, "Backlog");
    assert.equal(analysed.length, 0);
    assert.doesNotMatch(linear.issues[0].description!, /looking into it/);
  });

  it("at most so many a day: past that, it stays in Sentry, which says so", async () => {
    const { sentry, linear, analysed, sync: s } = sync({ limit: 2 });
    linear.madeToday = 2;
    await s.fromSentry(event("created", SENTRY));
    assert.equal(linear.issues.length, 0);
    assert.equal(analysed.length, 0);
    assert.match(sentry.comments[0].text, /Not taken to Linear: 2 new issues went there today/);
  });

  it("its own doing comes back as a webhook, and is left be", async () => {
    const { linear, sync: s } = sync();
    const issue = linear.add("Done", [URL_4]);
    await s.fromSentry(event("resolved", SELF));
    await s.fromSentry(event("archived", SELF));
    await s.fromSentry(event("created", SELF));
    assert.deepEqual(linear.moves, []);
    assert.equal(linear.issues.length, 1);
    assert.equal(issue.state.name, "Done");
  });

  it("regressed: a settled Linear issue is back in triage, with why", async () => {
    const { linear, sync: s } = sync();
    const issue = linear.add("Done", [URL_4]);
    await s.fromSentry(event("unresolved", SENTRY, sentryIssue({ substatus: "regressed", count: "9" })));
    assert.equal(issue.state.name, "Triage");
    assert.match(linear.comments[0].body, /is back in Sentry, regressed: it happened again after it was resolved\. 9 events/);
  });

  it("escalating while it's being worked on: only a comment; unresolved by a person: says who", async () => {
    const { linear, sync: s } = sync();
    const issue = linear.add("In Progress", [URL_4]);
    await s.fromSentry(event("unresolved", SENTRY, sentryIssue({ substatus: "escalating" })));
    assert.equal(issue.state.name, "In Progress");
    await s.fromSentry(event("unresolved", ANA, sentryIssue({ substatus: "regressed" })));
    assert.match(linear.comments[1].body, /unresolved by Ana/);
  });

  it("back without a Linear issue (e.g. over the day's limit then): it's made now", async () => {
    const { linear, sync: s } = sync();
    await s.fromSentry(event("unresolved", SENTRY, sentryIssue({ substatus: "regressed" })));
    assert.equal(linear.issues.length, 1);
    assert.equal(linear.issues[0].state.type, "triage");
  });

  it("back to triage, or without it to the team's first unstarted state", async () => {
    const { linear, sync: s } = sync();
    linear.triage = null;
    const issue = linear.add("Canceled", [URL_4]);
    await s.fromSentry(event("unresolved", SENTRY, sentryIssue({ substatus: "escalating" })));
    assert.equal(issue.state.name, "Todo");
  });

  it("resolved or archived by a person in Sentry: done or canceled in Linear, saying so", async () => {
    const { linear, sync: s } = sync();
    const issue = linear.add("Triage", [URL_4]);
    await s.fromSentry(event("resolved", ANA));
    assert.equal(issue.state.name, "Done");
    assert.match(linear.comments[0].body, /was resolved in Sentry by Ana, so this is Done/);

    const other = sync();
    const archived = other.linear.add("Backlog", [URL_4]);
    await other.sync.fromSentry(event("ignored", ANA));
    assert.equal(archived.state.name, "Canceled");
    // The old event name some installs still get
    const old = sync();
    const archivedToo = old.linear.add("Backlog", [URL_4]);
    await old.sync.fromSentry(event("archived", ANA));
    assert.equal(archivedToo.state.name, "Canceled");
  });

  it("resolved by Sentry itself: a person decides, so only a comment", async () => {
    const { linear, sync: s } = sync();
    const issue = linear.add("Todo", [URL_4]);
    await s.fromSentry(event("resolved", SENTRY, sentryIssue(), { resolution_type: "autoresolve" }));
    assert.equal(issue.state.name, "Todo");
    assert.match(linear.comments[0].body, /Sentry resolved .* by itself, as it hasn't happened for a while/);
  });

  it("settled in Sentry when it's settled in Linear already: nothing", async () => {
    const { linear, sync: s } = sync();
    linear.add("Done", [URL_4]);
    await s.fromSentry(event("resolved", ANA));
    await s.fromSentry(event("archived", ANA));
    assert.deepEqual(linear.moves, []);
    assert.deepEqual(linear.comments, []);
  });
});

// --- From Linear ------------------------------------------------------------------------------------------------------

describe("from Linear", () => {
  it("done: its Sentry issues resolved, with a comment there; one resolved already is left", async () => {
    const { sentry, linear, sync: s } = sync();
    sentry.statuses.set("7002", "resolved");
    const issue = linear.add("Done", [URL_4, sentryUrl("ogrodje", "7002"), "https://github.com/ogrodje/metaos/pull/9"]);
    await s.fromLinear(issue.id);
    assert.deepEqual(sentry.calls, ["resolve 7001"]);
    assert.match(sentry.comments[0].text, /^Resolved: \[OG-100\]\(https:\/\/linear\.app\/ogrodje\/issue\/OG-100\) is Done\./);
  });

  it("canceled: its Sentry issues archived until they escalate; done again changes nothing", async () => {
    const { sentry, linear, sync: s } = sync();
    const issue = linear.add("Canceled", [URL_4]);
    await s.fromLinear(issue.id);
    assert.deepEqual(sentry.calls, ["archive 7001"]);
    assert.match(sentry.comments[0].text, /^Archived until it escalates/);
    await s.fromLinear(issue.id);
    assert.deepEqual(sentry.calls, ["archive 7001"]);
  });

  it("any other state, a duplicate, or no Sentry issue: nothing", async () => {
    const { sentry, linear, sync: s } = sync();
    for (const state of ["Triage", "In Progress", "Merged", "Duplicate"]) await s.fromLinear(linear.add(state, [URL_4]).id);
    await s.fromLinear(linear.add("Done", ["https://github.com/ogrodje/metaos/pull/9"]).id);
    await s.fromLinear("nope");
    assert.deepEqual(sentry.calls, []);
  });
});

// --- From GitHub: a deploy -------------------------------------------------------------------------------------------

describe("a deploy", () => {
  it("makes done what it has of what's merged, and so resolves their Sentry issues", async () => {
    const { sentry, linear, github, sync: s } = sync();
    const live = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/168", URL_4]);
    const later = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/170"]);
    github.pulls.set("ogrodje/metaos#168", { merged: true, merge_commit_sha: "m168" });
    github.pulls.set("ogrodje/metaos#170", { merged: true, merge_commit_sha: "m170" });
    github.history.set("d1", ["m168"]);

    assert.deepEqual(await s.deployed("d1"), [live.identifier]);
    assert.equal(live.state.name, "Done");
    assert.equal(later.state.name, "Merged");
    assert.deepEqual(sentry.calls, ["resolve 7001"]);
  });

  it("a deploy of the merge commit itself; one that skipped a run (a newer one replaced it) has both", async () => {
    const { linear, github, sync: s } = sync();
    const a = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/1"]);
    const b = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/2"]);
    github.pulls.set("ogrodje/metaos#1", { merged: true, merge_commit_sha: "m1" });
    github.pulls.set("ogrodje/metaos#2", { merged: true, merge_commit_sha: "m2" });
    github.history.set("m2", ["m1"]);
    assert.deepEqual(await s.deployed("m2"), [a.identifier, b.identifier]);
  });

  it("another repository's pull request has no deploy here: merged is done; unmerged, or none, isn't", async () => {
    const { linear, github, sync: s } = sync();
    const goo = linear.add("Merged", ["https://github.com/ogrodje/goo/pull/3"]);
    const open = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/4"]);
    const none = linear.add("Merged", []);
    github.pulls.set("ogrodje/goo#3", { merged: true, merge_commit_sha: "g3" });
    assert.deepEqual(await s.deployed("d9"), [goo.identifier]);
    assert.equal(open.state.name, "Merged");
    assert.equal(none.state.name, "Merged");
  });

  it("needs every merged pull request of it to be live", async () => {
    const { linear, github, sync: s } = sync();
    const issue = linear.add("Merged", ["https://github.com/ogrodje/metaos/pull/5", "https://github.com/ogrodje/metaos/pull/6"]);
    github.pulls.set("ogrodje/metaos#5", { merged: true, merge_commit_sha: "m5" });
    github.pulls.set("ogrodje/metaos#6", { merged: true, merge_commit_sha: "m6" });
    github.history.set("d5", ["m5"]);
    assert.deepEqual(await s.deployed("d5"), []);
    assert.equal(issue.state.name, "Merged");
  });
});

// --- Linear's GraphQL -------------------------------------------------------------------------------------------------

describe("Linear's side, over GraphQL", () => {
  class FakeGraphQL {
    calls: { query: string; variables: Record<string, unknown> }[] = [];
    labels: Record<string, string> = { bug: "label-bug" };
    async graphql<T>(query: string, variables: Record<string, unknown>): Promise<T> {
      this.calls.push({ query, variables });
      const answer = (data: unknown) => data as T;
      if (query.includes("teams(")) {
        return answer({
          teams: { nodes: [{ id: "team-og", key: "OG", triageEnabled: true, triageIssueState: { id: "s-triage" }, states: { nodes: STATES } }] },
        });
      }
      if (query.includes("issueLabels(")) {
        const id = this.labels[String(variables.name).toLowerCase()];
        return answer({ issueLabels: { nodes: id ? [{ id, name: variables.name }] : [] } });
      }
      if (query.includes("issueLabelCreate")) return answer({ issueLabelCreate: { issueLabel: { id: "label-sentry" } } });
      if (query.includes("issueCreate")) {
        return answer({ issueCreate: { issue: { id: "i-1", identifier: "OG-1", url: "https://linear.app/ogrodje/issue/OG-1" } } });
      }
      if (query.includes("attachmentCreate")) return answer({ attachmentCreate: { success: true } });
      if (query.includes("issue(id:")) {
        return answer({
          issue: {
            id: "i-1",
            identifier: "OG-1",
            url: "https://linear.app/ogrodje/issue/OG-1",
            state: { id: "s-triage", name: "Triage", type: "triage" },
            attachments: { nodes: [{ url: URL_4 }] },
          },
        });
      }
      if (query.includes("attachmentsForURL")) return answer({ attachmentsForURL: { nodes: [{ issue: null }] } });
      throw new Error(`unexpected: ${query}`);
    }
  }

  it("makes its label once, adds Bug, creates the issue in triage and attaches the Sentry issue", async () => {
    const api = new FakeGraphQL();
    const linear = new LinearIssues(api, config);
    const team = await linear.team();
    assert.equal(team.triage, "s-triage");
    const made = await linear.create({
      title: "METAOS-4: x",
      description: "d",
      priority: 3,
      stateId: team.triage,
      attachment: { url: URL_4, title: "METAOS-4", subtitle: "where" },
    });
    assert.equal(made.identifier, "OG-1");
    assert.deepEqual(made.attachments, [URL_4]);
    const create = api.calls.find((c) => c.query.includes("issueCreate"))!;
    assert.deepEqual(create.variables.input, {
      teamId: "team-og",
      title: "METAOS-4: x",
      description: "d",
      priority: 3,
      labelIds: ["label-sentry", "label-bug"],
      stateId: "s-triage",
    });
    const attach = api.calls.find((c) => c.query.includes("attachmentCreate"))!;
    assert.deepEqual(attach.variables.input, { issueId: "i-1", url: URL_4, title: "METAOS-4", subtitle: "where" });
    await linear.labels();
    await linear.team();
    assert.equal(api.calls.filter((c) => c.query.includes("issueLabelCreate")).length, 1);
    assert.equal(api.calls.filter((c) => c.query.includes("teams(")).length, 1);
  });

  it("an attachment on no issue (deleted) is no issue", async () => {
    assert.equal(await new LinearIssues(new FakeGraphQL(), config).withAttachment(URL_4), null);
  });
});
