import * as Sentry from '@sentry/nuxt'
import { useRuntimeConfig } from '#imports'
import { clientOptions } from './src/sentry'

// Sentry in the browser (src/sentry.ts), when the runtime config has its DSN: the pages' errors, Vue's too, which
// @sentry/nuxt's own plugin hands it, and a share of page loads and navigations traced into MetaOS
const options = clientOptions(useRuntimeConfig().public.sentry)
if (options) Sentry.init(options)
