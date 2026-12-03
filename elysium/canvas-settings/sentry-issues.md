# Issues from Sentry

Sentry (organization `ogrodje`, project `metaos`) reports MetaOS' errors and slow spots. Each Sentry issue becomes a
Linear issue of team OG, labelled Sentry, in triage, with the Sentry issue attached (its short ID, e.g. `METAOS-4`,
starts the title). The bridge keeps the two in step: once the fix is deployed it moves the Linear issue to Done and
resolves the Sentry issue, and if Sentry sees it again it brings the Linear issue back (metaos:
`infra/elysium/README.md`, "Sentry's issues in Linear").

`just canvas-settings` writes this file again on each run (metaos: `elysium/canvas-settings/sentry-issues.md`), so
change it there, not here.

When a task is about one of them:

- Read the Sentry issue with the `sentry` tools: its latest events and more than one of them, the stack trace,
  breadcrumbs, tags and trace, how often it happens and since when.
- Find the cause in the code before changing anything, and say which kind it is: our bug; a caller's mistake, which
  MetaOS shouldn't report rather than fix (`callersMistake`, `Sentry.kt`); a dependency's; the infrastructure's, which a
  person sees to; or noise (a bot, a one-off).
- A fix starts with a test that fails as Sentry saw it, where one can.
- The pull request's title starts with the Linear issue's identifier (`OG-…`), and its description says `Fixes OG-…`
  and names the Sentry issue (`METAOS-…`), so Linear and Sentry both link it.
- Never resolve, archive or comment on the issue in Sentry, nor change the Linear issue's state: the bridge does, once
  the fix is live. A person reviews and merges the pull request.
- When it shouldn't be fixed, say why: a person cancels the Linear issue, which archives the Sentry issue until it
  gets worse.
