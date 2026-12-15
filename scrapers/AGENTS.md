## Correcting live event listings

1. When asked to fix both live data and importer code, finish and verify the live corrections first. Use the Ogrodje MCP as staff. Check the organizer's announcement, local times, venue and signup link. Match records by ID and leave unrelated events alone.
2. Before hiding a listing, check promotion, Ogrodje Discord and accessible calendars for its public link. Flag promoted or shared links to the user before changing them. Report any gaps in those checks.
3. Keep the existing public URL when possible. For duplicates, keep the correct record. If imported fields cannot be edited, create one manual replacement with the organizer link, a short Slovenian description and any signup link. Read it back and verify visibility and details before hiding the imports.
4. Recheck the public list and hidden records. Report the surviving public links and which IDs were hidden. Track the corrections in Linear without waiting for a reminder.

## Tracking and verifying MetaOS fixes

1. Search the Ogrodje Linear team for an existing issue. Update it or create one for the work. Put `[repo=ogrodje/metaos]` on the first line of the issue description when creating a ticket for an agent, including Elysium or Cyrus.
2. For importer fixes, reproduce the failure, add regression tests and open a regular pull request unless the user requests a draft. Link the pull request in Linear. Distinguish live corrections from code awaiting review or deployment. Record test results and outstanding checks.
3. For independent verification of importer changes, use Elysium in Linear unless the user names another reviewer. Before delegating, compare `git ls-remote fork refs/heads/<branch>` with the pull request's current head commit. If they differ, resolve the mismatch first.
4. Link the exact fork commit in the ticket, specify what to test and ask for findings on that commit. Delegate the issue and verify Linear shows the intended agent. Request review only unless the user also authorized edits, a merge or deployment. Report the issue, pull request and review status to the user.
