// Sentry, project metaos (as MetaOS's and its services'): the pages' errors and traces from the browser
// (sentry.client.config.ts), and the server's, which renders them (sentry.server.config.ts). Its settings come at
// runtime, so one build works in every environment; without a DSN, as in development, previews and tests, it's off.
// Nothing about who's visiting: no IP address (the server takes it out of what it sends, and the project doesn't store
// one either), no user, no Session Replay, and nothing kept in the visitor's browser (the SDK keeps the previous trace
// in memory, not in sessionStorage).

/** NUXT_PUBLIC_SENTRY_DSN, NUXT_PUBLIC_SENTRY_ENVIRONMENT, NUXT_PUBLIC_SENTRY_TRACES_SAMPLE_RATE (nuxt.config.ts) */
export interface SentrySettings {
  dsn: string
  environment: string
  tracesSampleRate: number | string
}

/** What both sides give Sentry.init */
export interface SentryOptions {
  dsn: string
  environment?: string
  tracesSampleRate: number
  sendDefaultPii: false
  initialScope: { tags: { service: string } }
}

/** What the server's SDK passes its callbacks, as far as they read it */
export interface SamplingContext {
  attributes?: Record<string, unknown>
  normalizedRequest?: { url?: string }
  inheritOrSampleWith: (fallbackSampleRate: number) => number
}

export interface SpanJSON {
  name: string
  is_segment: boolean
  attributes?: Record<string, unknown>
}

export interface ErrorEvent {
  user?: { ip_address?: string | null, [key: string]: unknown }
  request?: { headers?: Record<string, string> }
}

export interface SentryServerOptions extends Omit<SentryOptions, 'tracesSampleRate'> {
  tracesSampler: (context: SamplingContext) => number
  beforeSend: <T extends ErrorEvent>(event: T) => T
  beforeSendSpan: <T extends SpanJSON>(span: T) => T
}

/** The service its events are tagged with, as MetaOS's are metaos, patreon-gateway's patreon-gateway, ... */
export const SERVICE = 'metaos-web'

/** The share of page loads and requests traced, unless told another: Sentry's free plan counts the spans */
export const TRACES_SAMPLE_RATE = 0.1

/**
 * Requests not worth a trace: Kubernetes' probes ask /healthz every 10 s, and every open page asks /flags every 30 s
 * (plugins/flags.ts)
 */
export const UNTRACED_PATHS = /^\/(?:healthz|flags)(?:\/|$)/

function sampleRate(value: number | string | undefined): number {
  if (value === undefined || value === '') return TRACES_SAMPLE_RATE
  const rate = Number(value)
  return Number.isFinite(rate) && rate >= 0 && rate <= 1 ? rate : TRACES_SAMPLE_RATE
}

/**
 * The browser's options, or none without a DSN. Traces go on into the page's own origin only, the SDK's default, so
 * MetaOS's /graphql continues them, and Keycloak and other sites get no trace headers.
 */
export function clientOptions(settings: SentrySettings): SentryOptions | null {
  if (!settings.dsn) return null
  return {
    dsn: settings.dsn,
    ...(settings.environment ? { environment: settings.environment } : {}),
    tracesSampleRate: sampleRate(settings.tracesSampleRate),
    sendDefaultPii: false,
    initialScope: { tags: { service: SERVICE } },
  }
}

function requestPath(context: SamplingContext): string {
  const path = context.attributes?.['url.path']
  if (typeof path === 'string') return path
  try {
    return new URL(context.normalizedRequest?.url ?? '', 'http://localhost').pathname
  } catch {
    return ''
  }
}

/** The server's sampler: a request to UNTRACED_PATHS isn't traced at all, nor anything it does; the rest at the rate */
export function serverTracesSampler(rate: number): (context: SamplingContext) => number {
  return (context) => (UNTRACED_PATHS.test(requestPath(context)) ? 0 : context.inheritOrSampleWith(rate))
}

/**
 * The request headers the server's errors and spans keep. The SDK keeps any but cookies and tokens, so also Cloudflare's
 * and the tunnel's, which say the visitor's address (X-Forwarded-For, CF-Connecting-IP) and more about them, and from
 * which it takes the address as the user's too, even without sendDefaultPii
 */
export const KEPT_HEADERS = ['accept', 'accept-language', 'content-length', 'content-type', 'host', 'referer', 'user-agent']

const HEADER_ATTRIBUTE = 'http.request.header.'

/** An error as the server sends it: without the visitor's address, and with only KEPT_HEADERS */
export function serverEvent<T extends ErrorEvent>(event: T): T {
  if (event.user) {
    delete event.user.ip_address
    if (Object.keys(event.user).length === 0) delete event.user
  }
  const headers = event.request?.headers
  if (headers) {
    for (const name of Object.keys(headers)) {
      if (!KEPT_HEADERS.includes(name.toLowerCase())) delete headers[name]
    }
  }
  return event
}

/**
 * A span as the server sends it: without the visitor's address (client.address, user.ip_address) and with only
 * KEPT_HEADERS. And a page's request keeps its own name: @sentry/nuxt names the request after the route of the
 * server's own /flags, which rendering asks (plugins/flags.ts), as that answers within it.
 */
export function serverSpan<T extends SpanJSON>(span: T): T {
  const attributes = span.attributes
  if (!attributes) return span
  for (const name of Object.keys(attributes)) {
    const header = name.startsWith(HEADER_ATTRIBUTE) && name.slice(HEADER_ATTRIBUTE.length).toLowerCase()
    if (header && !KEPT_HEADERS.includes(header)) delete attributes[name]
  }
  delete attributes['client.address']
  delete attributes['client.port']
  delete attributes['user.ip_address']
  const route = attributes['http.route']
  const path = attributes['url.path']
  if (span.is_segment && attributes['sentry.op'] === 'http.server' && typeof route === 'string'
    && typeof path === 'string' && UNTRACED_PATHS.test(route) && !UNTRACED_PATHS.test(path)) {
    span.name = `${attributes['http.request.method'] ?? 'GET'} ${path}`
    attributes['http.route'] = path
    attributes['sentry.segment.name'] = span.name
    attributes['sentry.segment.name.source'] = 'url'
  }
  return span
}

/**
 * The server's options, from the same variables as the runtime config's, as the server's SDK starts before Nuxt does;
 * or none without a DSN. Its requests to MetaOS carry the trace on.
 */
export function serverOptions(env: Record<string, string | undefined>): SentryServerOptions | null {
  const options = clientOptions({
    dsn: env.NUXT_PUBLIC_SENTRY_DSN ?? '',
    environment: env.NUXT_PUBLIC_SENTRY_ENVIRONMENT ?? '',
    tracesSampleRate: env.NUXT_PUBLIC_SENTRY_TRACES_SAMPLE_RATE ?? TRACES_SAMPLE_RATE,
  })
  if (!options) return null
  const { tracesSampleRate, ...rest } = options
  return {
    ...rest,
    tracesSampler: serverTracesSampler(tracesSampleRate),
    beforeSend: serverEvent,
    beforeSendSpan: serverSpan,
  }
}
