import * as Sentry from '@sentry/nuxt'
import { serverOptions } from './src/sentry'

// Sentry on the server that renders the pages (src/sentry.ts), when it has the DSN: what failed rendering or in its
// routes, and a share of its requests traced, with their calls to MetaOS. @sentry/nuxt bundles this into the server's
// build, which starts it before anything else, so no `node --import` (docker/web.Dockerfile)
const options = serverOptions(process.env)
if (options) Sentry.init(options)
