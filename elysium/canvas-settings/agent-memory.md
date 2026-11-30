# Memory

This workspace has a memory, shared by every conversation in it and kept on its volume: what earlier conversations
learned, and what the people working here want remembered. Its index is the skill `agent-memory-index`, in your
context beside this one; each memory is a file of its own in `~/.openhands/memory/`.

This file stands in for OpenHands' own agent-memory skill. `just canvas-settings` writes it again on each run (metaos:
`elysium/canvas-settings/agent-memory.md`), so change it there, not here.

## Reading

Before you start on a task, go through the index and read the memories that bear on it. A memory says what was true
when it was written: if it names a file, a command, a flag or an address, check that it's still there before you rely
on it. When one turns out to be wrong, correct it or delete it.

## Saving

Save what a later conversation would need and couldn't find in the code, the git history or the repository's docs:

- a person's correction or preference about how to work here, and their confirmation of an approach that wasn't obvious
- a decision and why it was made, a constraint, or work in progress outside the code
- a pitfall that cost time and isn't written down anywhere
- where something lives outside the repositories: a dashboard, a document, an account

Not what the code or its docs say already: what belongs to a repository goes into its docs (its CLAUDE.md, AGENTS.md
or a README), in a pull request, as its rules say. Not the state of the task at hand. And nothing secret: no tokens,
passwords or keys, and no one's private details. When someone asks you to remember or to forget something, do it then.

First look for a memory that covers it, and update that one rather than add another. A memory is
`~/.openhands/memory/<name>.md`:

```markdown
---
name: <its name, in kebab case, as the file's>
description: <one line: what it's about, by which the index says whether to read it>
type: person | feedback | project | reference
---

<The fact. For feedback and project, then a **Why:** line and a **How to apply:** line. Dates as dates (2026-11-30),
not "last week"; and who said so, where that matters.>
```

- `person`: who someone is, their role, what they know and how they like to work
- `feedback`: how to work here, corrections and confirmed approaches alike
- `project`: work going on, decisions, deadlines and constraints the code doesn't show
- `reference`: where to find something outside the repositories

Then its line in the index, `~/.openhands/skills/agent-memory-index.md`, under its type's heading:
`- [<name>](~/.openhands/memory/<name>.md) — <description>`. Change only that line, adding, replacing or removing it,
and never write the whole index again, as other conversations change it too. Keep it short, a line a memory: merge
memories that overlap, and delete what's no longer true, its file and its line.

Say in your reply what you saved, changed or deleted.
