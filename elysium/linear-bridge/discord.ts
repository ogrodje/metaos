// Discord, for Elysium's bot (bridge.ts; infra/elysium/README.md, "Elysium in Discord"): its REST API, with the rate
// limits Discord sets per route, its Gateway, the websocket that tells the bot what happens (messages, and
// interactions too, as the bot has no interactions URL), and the components its messages are made of. Node's own
// modules only (fetch, WebSocket), as the rest of the bridge, so nothing to install or build.
//
// https://docs.discord.com/developers/topics/rate-limits, /events/gateway, /components/reference

export const API = "https://discord.com/api/v10";
export const GATEWAY = "wss://gateway.discord.gg/?v=10&encoding=json";
const USER_AGENT = "DiscordBot (https://github.com/ogrodje/metaos, 1)";

// Message flags
export const EPHEMERAL = 1 << 6;
export const IS_COMPONENTS_V2 = 1 << 15;

/** The Gateway's intents the bridge asks for: guilds, their messages, and what the messages say (privileged) */
export const Intents = {
  GUILDS: 1 << 0,
  GUILD_MESSAGES: 1 << 9,
  MESSAGE_CONTENT: 1 << 15,
} as const;

export const InteractionType = { PING: 1, APPLICATION_COMMAND: 2, MESSAGE_COMPONENT: 3, AUTOCOMPLETE: 4, MODAL_SUBMIT: 5 } as const;

/** How an interaction is answered */
export const Callback = { MESSAGE: 4, DEFERRED_MESSAGE: 5, DEFERRED_UPDATE: 6, UPDATE: 7, MODAL: 9 } as const;

/** A message's text, at most, without Components V2 */
export const CONTENT_LIMIT = 2000;

// --- Messages and their components -----------------------------------------------------------------------------------

export interface MessageBody {
  content?: string;
  components?: Component[];
  flags?: number;
  allowed_mentions?: { parse: string[]; users?: string[] };
}

export type Component = Record<string, unknown> & { type: number };

export const ButtonStyle = { PRIMARY: 1, SECONDARY: 2, SUCCESS: 3, DANGER: 4, LINK: 5 } as const;

/** Components V2: a container of components, with an accent colour on its left edge, as 0xRRGGBB */
export function container(components: Component[], accent?: number): Component {
  return { type: 17, components, ...(accent === undefined ? {} : { accent_color: accent }) };
}

/** Components V2: text, as Markdown */
export function text(content: string): Component {
  return { type: 10, content };
}

/** Components V2: a line between components */
export function separator(): Component {
  return { type: 14, divider: true, spacing: 1 };
}

/** A row of up to five buttons */
export function actionRow(components: Component[]): Component {
  return { type: 1, components };
}

/** A button the bot hears about, by its custom ID */
export function button(label: string, customId: string, style: number = ButtonStyle.SECONDARY): Component {
  return { type: 2, style, label: label.slice(0, 80), custom_id: customId };
}

/** A button that opens an address */
export function linkButton(label: string, url: string): Component {
  return { type: 2, style: ButtonStyle.LINK, label: label.slice(0, 80), url };
}

/**
 * Text in parts Discord takes, `max` characters at most each: at a paragraph's end if there's one in the second half,
 * else a line's, else a word's, else where it must. A code block cut in two is closed at the cut and opened again after
 * it, so the parts render as the whole did.
 */
export function splitText(whole: string, max = CONTENT_LIMIT): string[] {
  const parts: string[] = [];
  let rest = whole.trim();
  let reopen = "";
  while (rest.length > 0) {
    const room = max - reopen.length - 4; // "\n```" to close a block cut in two
    let cut = rest.length;
    if (rest.length > room) {
      const window = rest.slice(0, room);
      const at = [window.lastIndexOf("\n\n"), window.lastIndexOf("\n"), window.lastIndexOf(" ")].find((i) => i > room / 2);
      cut = at ?? room;
    }
    let part = reopen + rest.slice(0, cut).trimEnd();
    rest = rest.slice(cut).trimStart();
    const fences = (part.match(/```/g) ?? []).length;
    if (fences % 2 === 1 && rest.length > 0) {
      part += "\n```";
      reopen = "```\n";
    } else {
      reopen = "";
    }
    parts.push(part);
  }
  return parts;
}

/** Text that shows as it is in a code span: no backticks, one line */
export function codeSpan(value: string, max: number): string {
  const flat = value.replace(/`/g, "'").replace(/\s+/g, " ").trim();
  return `\`${flat.length <= max ? flat : `${flat.slice(0, max - 1)}…`}\``;
}

// --- REST ------------------------------------------------------------------------------------------------------------

export class DiscordError extends Error {
  readonly status: number;
  readonly code: number | undefined;

  constructor(status: number, code: number | undefined, message: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

/**
 * The route a request's limits are counted by: its method and path, with its major parameter (the channel's, guild's,
 * or a webhook's and its token) as it is, and other IDs as `:id`, as Discord counts them.
 */
export function routeOf(method: string, path: string): string {
  const parts = path.split("?")[0].split("/");
  return `${method} ${parts
    .map((part, i) => {
      if (MAJOR.includes(parts[i - 1]) || (i >= 2 && parts[i - 2] === "webhooks")) return part;
      if (i >= 2 && parts[i - 2] === "interactions") return ":token";
      return /^\d{15,}$/.test(part) ? ":id" : part;
    })
    .join("/")}`;
}

const MAJOR = ["channels", "guilds", "webhooks"];

/** The major parameter of a path, which a bucket's limits are counted per */
function majorOf(path: string): string {
  const parts = path.split("?")[0].split("/");
  const at = parts.findIndex((part) => MAJOR.includes(part));
  if (at < 0) return "";
  return parts.slice(at, at + (parts[at] === "webhooks" ? 3 : 2)).join("/");
}

interface Bucket {
  remaining: number;
  resetAt: number;
}

export interface RestOptions {
  fetch?: typeof fetch;
  sleep?: (ms: number) => Promise<void>;
  now?: () => number;
  /** How often a rate-limited request is tried again before it fails */
  retries?: number;
  /** How long a request may take, its answer read too, before it fails: one that hangs would hold its route's queue */
  timeoutMs?: number;
}

/**
 * Discord's REST API, as the bot. Requests on the same route go one after another; one whose bucket Discord said is
 * used up waits for it to reset, and a 429 waits as long as Discord says, its own route's or every route's (global),
 * then goes again. Idempotent requests are tried again after a 5xx; a POST isn't, so nothing is posted twice.
 */
export class DiscordRest {
  #token: string;
  #fetch: typeof fetch;
  #sleep: (ms: number) => Promise<void>;
  #now: () => number;
  #retries: number;
  #timeoutMs: number;
  /** Route → Discord's bucket hash, once a response named it */
  #hashes = new Map<string, string>();
  /** Bucket hash (or route) and major parameter → its limit */
  #buckets = new Map<string, Bucket>();
  #queues = new Map<string, Promise<unknown>>();
  #globalUntil = 0;

  constructor(token: string, options: RestOptions = {}) {
    this.#token = token;
    this.#fetch = options.fetch ?? fetch;
    this.#sleep = options.sleep ?? ((ms) => new Promise((resolve) => setTimeout(resolve, ms)));
    this.#now = options.now ?? Date.now;
    this.#retries = options.retries ?? 3;
    this.#timeoutMs = options.timeoutMs ?? 30_000;
  }

  request<T>(method: string, path: string, body?: unknown): Promise<T> {
    const route = routeOf(method, path);
    const previous = this.#queues.get(route) ?? Promise.resolve();
    const run = previous.then(
      () => this.#send<T>(method, path, route, body),
      () => this.#send<T>(method, path, route, body),
    );
    this.#queues.set(route, run);
    const done = () => {
      if (this.#queues.get(route) === run) this.#queues.delete(route);
    };
    run.then(done, done);
    return run;
  }

  #key(route: string, path: string): string {
    return `${this.#hashes.get(route) ?? route}:${majorOf(path)}`;
  }

  async #send<T>(method: string, path: string, route: string, body: unknown): Promise<T> {
    for (let attempt = 0; ; attempt++) {
      const globalWait = this.#globalUntil - this.#now();
      if (globalWait > 0) await this.#sleep(globalWait);
      const bucket = this.#buckets.get(this.#key(route, path));
      if (bucket && bucket.remaining <= 0) {
        const wait = bucket.resetAt - this.#now();
        if (wait > 0) await this.#sleep(wait);
      }
      const response = await this.#fetch(`${API}${path}`, {
        method,
        headers: {
          Authorization: `Bot ${this.#token}`,
          "User-Agent": USER_AGENT,
          ...(body === undefined ? {} : { "Content-Type": "application/json" }),
        },
        body: body === undefined ? undefined : JSON.stringify(body),
        signal: AbortSignal.timeout(this.#timeoutMs),
      });
      this.#remember(route, path, response.headers);
      if (response.status === 429) {
        const limited = (await response.json().catch(() => ({}))) as { retry_after?: number; global?: boolean };
        const seconds = Number(limited.retry_after ?? response.headers.get("retry-after") ?? 1);
        const wait = Math.max(Number.isFinite(seconds) ? seconds * 1000 : 1000, 50);
        const global = limited.global || response.headers.get("x-ratelimit-global") === "true";
        if (global) this.#globalUntil = this.#now() + wait;
        if (attempt >= this.#retries) throw new DiscordError(429, undefined, `Discord ${route}: rate limited`);
        // Every route's wait, global, is the loop's, at its start
        if (!global) await this.#sleep(wait);
        continue;
      }
      if (response.status >= 500 && method !== "POST" && attempt < this.#retries) {
        await response.body?.cancel();
        await this.#sleep(1000 * (attempt + 1));
        continue;
      }
      const raw = await response.text();
      let parsed: unknown = null;
      try {
        parsed = raw ? JSON.parse(raw) : null;
      } catch {
        parsed = null;
      }
      if (!response.ok) {
        const error = parsed as { code?: number; message?: string } | null;
        throw new DiscordError(response.status, error?.code, `Discord ${route}: ${response.status} ${error?.message ?? raw.slice(0, 200)}`);
      }
      return parsed as T;
    }
  }

  #remember(route: string, path: string, headers: Headers): void {
    const hash = headers.get("x-ratelimit-bucket");
    if (hash) this.#hashes.set(route, hash);
    const remaining = headers.get("x-ratelimit-remaining");
    const resetAfter = headers.get("x-ratelimit-reset-after");
    if (remaining === null || resetAfter === null) return;
    this.#buckets.set(this.#key(route, path), {
      remaining: Number(remaining),
      resetAt: this.#now() + Number(resetAfter) * 1000,
    });
    // An interaction's token is a route of its own: forget the buckets that have reset, now and then
    if (this.#buckets.size > 500) {
      const now = this.#now();
      for (const [key, bucket] of this.#buckets) if (bucket.resetAt < now) this.#buckets.delete(key);
    }
  }
}

// --- What the bridge asks of Discord ---------------------------------------------------------------------------------

export interface DiscordMessage {
  id: string;
  channel_id: string;
}

export interface DiscordChannel {
  id: string;
  type: number;
  name?: string;
  parent_id?: string | null;
  guild_id?: string;
}

/** What bridge.ts does on Discord, which its tests fake */
export interface DiscordApi {
  application(): Promise<{ id: string }>;
  setGuildCommands(application: string, guild: string, commands: unknown[]): Promise<unknown>;
  channel(id: string): Promise<DiscordChannel>;
  createMessage(channel: string, message: MessageBody): Promise<DiscordMessage>;
  editMessage(channel: string, id: string, message: MessageBody): Promise<unknown>;
  /** A post in a forum channel: a thread, with its first message */
  startForumPost(forum: string, name: string, message: MessageBody): Promise<DiscordChannel>;
  respond(interaction: { id: string; token: string }, callback: { type: number; data?: unknown }): Promise<void>;
  editOriginal(application: string, token: string, message: MessageBody): Promise<unknown>;
}

export class Discord implements DiscordApi {
  readonly rest: DiscordRest;

  constructor(token: string, options: RestOptions = {}) {
    this.rest = new DiscordRest(token, options);
  }

  application(): Promise<{ id: string }> {
    return this.rest.request("GET", "/applications/@me");
  }

  /** The guild's commands, all of them, as these: a command not among them is deleted */
  setGuildCommands(application: string, guild: string, commands: unknown[]): Promise<unknown> {
    return this.rest.request("PUT", `/applications/${application}/guilds/${guild}/commands`, commands);
  }

  channel(id: string): Promise<DiscordChannel> {
    return this.rest.request("GET", `/channels/${id}`);
  }

  createMessage(channel: string, message: MessageBody): Promise<DiscordMessage> {
    return this.rest.request("POST", `/channels/${channel}/messages`, message);
  }

  editMessage(channel: string, id: string, message: MessageBody): Promise<unknown> {
    return this.rest.request("PATCH", `/channels/${channel}/messages/${id}`, message);
  }

  startForumPost(forum: string, name: string, message: MessageBody): Promise<DiscordChannel> {
    // A week before it's archived, the longest: a task's thread stays in the forum's list while it's talked about
    return this.rest.request("POST", `/channels/${forum}/threads`, { name: name.slice(0, 100), auto_archive_duration: 10080, message });
  }

  async respond(interaction: { id: string; token: string }, callback: { type: number; data?: unknown }): Promise<void> {
    await this.rest.request("POST", `/interactions/${interaction.id}/${interaction.token}/callback`, callback);
  }

  editOriginal(application: string, token: string, message: MessageBody): Promise<unknown> {
    return this.rest.request("PATCH", `/webhooks/${application}/${token}/messages/@original`, message);
  }
}

// --- The Gateway -----------------------------------------------------------------------------------------------------

/** What the Gateway client needs of a websocket: the global WebSocket's, or a test's fake */
export interface Socket {
  send(data: string): void;
  close(code?: number, reason?: string): void;
  addEventListener(type: "message" | "close" | "error", listener: (event: { data?: unknown; code?: number }) => void): void;
}

export interface GatewayOptions {
  token: string;
  intents: number;
  /** An event: its name (e.g. MESSAGE_CREATE) and data. What it throws is logged, never the connection's end */
  onDispatch: (type: string, data: unknown) => unknown;
  url?: string;
  connect?: (url: string) => Socket;
  log?: (message: string, fields?: Record<string, unknown>) => void;
  random?: () => number;
  /** How long to wait before the `attempt`th reconnect in a row, in ms */
  reconnectDelay?: (attempt: number) => number;
  /** How long to wait after an invalid session, in ms: Discord asks for 1 to 5 seconds */
  invalidSessionDelay?: () => number;
}

/** Close codes after which connecting again won't help: a token or intents Discord won't take, sharding it wants */
const FATAL = new Set([4004, 4010, 4011, 4012, 4013, 4014]);
/** Close codes after which the session can't be resumed */
const NEW_SESSION = new Set([4007, 4009]);
/** What the bridge closes with when it means to resume: not 1000 or 1001, which end the session */
const RESUMING = 4000;

/**
 * A connection to Discord's Gateway, kept up: Hello, then a heartbeat every interval Discord says (the first after a
 * random part of it); Identify, or Resume of the session it had, so no event is missed across a reconnect. A heartbeat
 * not acknowledged by the next is a dead connection, which is dropped and resumed; so is one Discord asks to reconnect
 * (op 7). An invalid session (op 9) is identified anew unless Discord says it may be resumed. A close code that won't
 * get better (a bad token, intents not allowed) stops it, and says so.
 */
export class Gateway {
  #options: GatewayOptions;
  #connect: (url: string) => Socket;
  #log: (message: string, fields?: Record<string, unknown>) => void;
  #random: () => number;
  #reconnectDelay: (attempt: number) => number;
  #socket: Socket | null = null;
  #seq: number | null = null;
  #sessionId: string | null = null;
  #resumeUrl: string | null = null;
  #heartbeat: ReturnType<typeof setTimeout> | null = null;
  #reconnect: ReturnType<typeof setTimeout> | null = null;
  #acked = true;
  #attempt = 0;
  #stopped = false;
  /** Whether it's stopped for good, on a close code that won't get better */
  failed = false;

  constructor(options: GatewayOptions) {
    this.#options = options;
    this.#connect = options.connect ?? ((url) => new WebSocket(url) as unknown as Socket);
    this.#log = options.log ?? (() => {});
    this.#random = options.random ?? Math.random;
    this.#reconnectDelay = options.reconnectDelay ?? ((n) => Math.min(1000 * 2 ** n, 60_000) * (0.5 + this.#random() / 2));
  }

  get sessionId(): string | null {
    return this.#sessionId;
  }

  start(): void {
    this.#stopped = false;
    this.#open(this.#options.url ?? GATEWAY);
  }

  stop(): void {
    this.#stopped = true;
    this.#clearTimers();
    const socket = this.#socket;
    this.#socket = null;
    try {
      socket?.close(1000);
    } catch {
      // closed already
    }
  }

  #open(url: string): void {
    let socket: Socket;
    try {
      socket = this.#connect(url);
    } catch (error) {
      this.#log("discord gateway: can't connect", { error: String(error) });
      this.#scheduleReconnect();
      return;
    }
    this.#socket = socket;
    this.#acked = true;
    socket.addEventListener("message", (event) => this.#message(socket, event.data));
    socket.addEventListener("close", (event) => this.#closed(socket, event.code ?? 1006));
    socket.addEventListener("error", () => {
      // A close follows
    });
  }

  #send(payload: unknown): void {
    try {
      this.#socket?.send(JSON.stringify(payload));
    } catch (error) {
      this.#log("discord gateway: send failed", { error: String(error) });
    }
  }

  #message(socket: Socket, data: unknown): void {
    if (socket !== this.#socket) return;
    let payload: { op: number; d?: any; s?: number | null; t?: string | null };
    try {
      payload = JSON.parse(String(data));
    } catch {
      return;
    }
    if (typeof payload.s === "number") this.#seq = payload.s;
    switch (payload.op) {
      case 10: // Hello
        this.#beat(Number(payload.d?.heartbeat_interval ?? 41_250));
        if (this.#sessionId && this.#seq !== null) {
          this.#send({ op: 6, d: { token: this.#options.token, session_id: this.#sessionId, seq: this.#seq } });
        } else {
          this.#send({
            op: 2,
            d: {
              token: this.#options.token,
              intents: this.#options.intents,
              properties: { os: "linux", browser: "elysium-bridge", device: "elysium-bridge" },
            },
          });
        }
        break;
      case 11: // Heartbeat ACK
        this.#acked = true;
        break;
      case 1: // Discord asks for a heartbeat now
        this.#send({ op: 1, d: this.#seq });
        break;
      case 7: // Reconnect, and resume
        this.#log("discord gateway: asked to reconnect");
        this.#drop();
        break;
      case 9: // Invalid session: resumable or not
        if (!payload.d) this.#forgetSession();
        this.#log("discord gateway: invalid session", { resumable: !!payload.d });
        this.#drop(this.#options.invalidSessionDelay?.() ?? 1000 + Math.floor(this.#random() * 4000));
        break;
      case 0: {
        if (payload.t === "READY") {
          this.#sessionId = payload.d?.session_id ?? null;
          this.#resumeUrl = payload.d?.resume_gateway_url ?? null;
          this.#attempt = 0;
          this.#log("discord gateway: ready", { user: payload.d?.user?.username ?? null });
        } else if (payload.t === "RESUMED") {
          this.#attempt = 0;
          this.#log("discord gateway: resumed");
        }
        try {
          const result = this.#options.onDispatch(payload.t ?? "", payload.d);
          if (result instanceof Promise) result.catch((e) => this.#log("discord: event failed", { type: payload.t, error: String(e) }));
        } catch (error) {
          this.#log("discord: event failed", { type: payload.t, error: String(error) });
        }
        break;
      }
    }
  }

  /** The heartbeat, every `interval` ms, the first after a random part of it */
  #beat(interval: number): void {
    if (this.#heartbeat) clearTimeout(this.#heartbeat);
    const tick = (wait: number) => {
      this.#heartbeat = setTimeout(() => {
        if (!this.#acked) {
          this.#log("discord gateway: no heartbeat acknowledged; reconnecting");
          this.#drop();
          return;
        }
        this.#acked = false;
        this.#send({ op: 1, d: this.#seq });
        tick(interval);
      }, wait);
    };
    tick(Math.floor(interval * this.#random()));
  }

  /** Lets go of this connection, so a resume goes on from it, and connects again after `delay` (else the backoff's) */
  #drop(delay?: number): void {
    const socket = this.#socket;
    this.#socket = null;
    if (this.#heartbeat) clearTimeout(this.#heartbeat);
    this.#heartbeat = null;
    try {
      socket?.close(RESUMING);
    } catch {
      // closed already
    }
    this.#scheduleReconnect(delay);
  }

  #closed(socket: Socket, code: number): void {
    if (socket !== this.#socket) return;
    this.#socket = null;
    if (this.#heartbeat) clearTimeout(this.#heartbeat);
    this.#heartbeat = null;
    if (this.#stopped) return;
    if (FATAL.has(code)) {
      this.#stopped = true;
      this.failed = true;
      this.#log("discord gateway: closed for good", { code });
      return;
    }
    if (NEW_SESSION.has(code)) this.#forgetSession();
    this.#log("discord gateway: closed", { code });
    this.#scheduleReconnect();
  }

  #forgetSession(): void {
    this.#sessionId = null;
    this.#resumeUrl = null;
    this.#seq = null;
  }

  #scheduleReconnect(delay?: number): void {
    if (this.#stopped || this.#reconnect) return;
    const wait = delay ?? this.#reconnectDelay(this.#attempt);
    this.#attempt += 1;
    this.#reconnect = setTimeout(() => {
      this.#reconnect = null;
      if (this.#stopped) return;
      const resume = this.#sessionId && this.#resumeUrl ? `${this.#resumeUrl.replace(/\/$/, "")}/?v=10&encoding=json` : null;
      this.#open(resume ?? this.#options.url ?? GATEWAY);
    }, wait);
  }

  #clearTimers(): void {
    if (this.#heartbeat) clearTimeout(this.#heartbeat);
    if (this.#reconnect) clearTimeout(this.#reconnect);
    this.#heartbeat = null;
    this.#reconnect = null;
  }
}
