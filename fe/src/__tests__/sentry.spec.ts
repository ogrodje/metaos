import { describe, expect, it } from 'vitest'
import { clientOptions, serverEvent, serverOptions, serverSpan, serverTracesSampler, TRACES_SAMPLE_RATE, UNTRACED_PATHS } from '@/sentry'

const DSN = 'https://0123456789abcdef@o1.ingest.us.sentry.io/2'

describe('clientOptions', () => {
  it('is off without a DSN', () => {
    expect(clientOptions({ dsn: '', environment: 'production', tracesSampleRate: 0.1 })).toBeNull()
  })

  it('reports as metaos-web, in its environment, with a tenth traced by default', () => {
    expect(clientOptions({ dsn: DSN, environment: 'production', tracesSampleRate: '' })).toEqual({
      dsn: DSN,
      environment: 'production',
      tracesSampleRate: TRACES_SAMPLE_RATE,
      sendDefaultPii: false,
      initialScope: { tags: { service: 'metaos-web' } },
    })
    expect(clientOptions({ dsn: DSN, environment: '', tracesSampleRate: 0.5 })).not.toHaveProperty('environment')
  })

  it('takes a sample rate between 0 and 1, from a number or the environment\'s string', () => {
    expect(clientOptions({ dsn: DSN, environment: '', tracesSampleRate: 0 })!.tracesSampleRate).toBe(0)
    expect(clientOptions({ dsn: DSN, environment: '', tracesSampleRate: '0.25' })!.tracesSampleRate).toBe(0.25)
    expect(clientOptions({ dsn: DSN, environment: '', tracesSampleRate: '2' })!.tracesSampleRate).toBe(TRACES_SAMPLE_RATE)
    expect(clientOptions({ dsn: DSN, environment: '', tracesSampleRate: 'all' })!.tracesSampleRate).toBe(TRACES_SAMPLE_RATE)
  })

  it('sends nothing about who\'s visiting, and traces only into the page\'s own origin (the SDK\'s default)', () => {
    const options = clientOptions({ dsn: DSN, environment: '', tracesSampleRate: 0.1 })!
    expect(options.sendDefaultPii).toBe(false)
    expect(options).not.toHaveProperty('tracePropagationTargets')
    expect(options).not.toHaveProperty('integrations')
  })
})

describe('serverOptions', () => {
  it('is off without a DSN', () => {
    expect(serverOptions({})).toBeNull()
    expect(serverOptions({ NUXT_PUBLIC_SENTRY_DSN: '' })).toBeNull()
  })

  it('reads the runtime config\'s variables', () => {
    const options = serverOptions({
      NUXT_PUBLIC_SENTRY_DSN: DSN,
      NUXT_PUBLIC_SENTRY_ENVIRONMENT: 'production',
      NUXT_PUBLIC_SENTRY_TRACES_SAMPLE_RATE: '0.05',
    })!
    expect(options).toMatchObject({ dsn: DSN, environment: 'production', sendDefaultPii: false, beforeSend: serverEvent, beforeSendSpan: serverSpan })
    expect(options.initialScope.tags.service).toBe('metaos-web')
    expect(options.tracesSampler({ attributes: { 'url.path': '/episodes' }, inheritOrSampleWith: (rate) => rate })).toBe(0.05)
    expect(serverOptions({ NUXT_PUBLIC_SENTRY_DSN: DSN })!.tracesSampler({ inheritOrSampleWith: (rate) => rate }))
      .toBe(TRACES_SAMPLE_RATE)
  })

  it('traces neither the probes nor the pages\' feature flags, nor anything they do', () => {
    const sample = serverTracesSampler(0.1)
    const inherit = (rate: number) => rate
    expect(sample({ attributes: { 'url.path': '/healthz' }, inheritOrSampleWith: inherit })).toBe(0)
    expect(sample({ normalizedRequest: { url: 'http://metaos-web/flags?appName=metaos-web' }, inheritOrSampleWith: inherit })).toBe(0)
    expect(sample({ attributes: { 'url.path': '/flags/client/metrics' }, inheritOrSampleWith: inherit })).toBe(0)
    expect(sample({ attributes: { 'url.path': '/dogodki' }, inheritOrSampleWith: inherit })).toBe(0.1)
    // A trace the browser started goes on as it was sampled there
    expect(sample({ attributes: { 'url.path': '/dogodki' }, inheritOrSampleWith: () => 1 })).toBe(1)
    expect(['/healthz', '/flags', '/flags/client/metrics'].every((path) => UNTRACED_PATHS.test(path))).toBe(true)
    expect(['/', '/episodes', '/flagship', '/en/dogodki', '/healthzz'].some((path) => UNTRACED_PATHS.test(path))).toBe(false)
  })

  it('sends neither the visitor\'s address nor headers but the plain ones, with its errors', () => {
    const event = serverEvent({
      user: { ip_address: '203.0.113.7' },
      request: {
        headers: {
          'host': 'ogrodje.si',
          'user-agent': 'Firefox',
          'x-forwarded-for': '203.0.113.7',
          'cf-connecting-ip': '203.0.113.7',
          'cf-ipcountry': 'SI',
          'cookie': '[Filtered]',
        },
      },
    })
    expect(event).toEqual({ request: { headers: { 'host': 'ogrodje.si', 'user-agent': 'Firefox' } } })
    expect(serverEvent({ user: { ip_address: null, id: 'x' } })).toEqual({ user: { id: 'x' } })
  })

  it('nor with its spans', () => {
    const span = serverSpan({
      name: 'GET /episodes',
      is_segment: true,
      attributes: {
        'client.address': '203.0.113.7',
        'client.port': 51234,
        'user.ip_address': '203.0.113.7',
        'http.request.header.x-forwarded-for': ['203.0.113.7'],
        'http.request.header.authorization': ['[Filtered]'],
        'http.request.header.user-agent': ['Firefox'],
        'url.path': '/episodes',
      },
    })
    expect(span.attributes).toEqual({ 'http.request.header.user-agent': ['Firefox'], 'url.path': '/episodes' })
  })

  it('names a page\'s request after the page, not the /flags it asked while rendering', () => {
    const page = serverSpan({
      name: 'GET /flags',
      is_segment: true,
      attributes: { 'sentry.op': 'http.server', 'http.request.method': 'GET', 'http.route': '/flags', 'url.path': '/zasebnost' },
    })
    expect(page.name).toBe('GET /zasebnost')
    expect(page.attributes).toMatchObject({ 'http.route': '/zasebnost', 'sentry.segment.name': 'GET /zasebnost' })

    const flags = { name: 'GET /flags', is_segment: true, attributes: { 'sentry.op': 'http.server', 'http.route': '/flags', 'url.path': '/flags' } }
    expect(serverSpan(flags).name).toBe('GET /flags')
    const child = { name: 'GET /flags', is_segment: false, attributes: { 'sentry.op': 'http.server', 'http.route': '/flags', 'url.path': '/zasebnost' } }
    expect(serverSpan(child).name).toBe('GET /flags')
  })
})
