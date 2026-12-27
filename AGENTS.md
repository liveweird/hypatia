# Repository guidelines

This file is an entry point for agents that do not read `CLAUDE.md` by themselves. The conventions live in one place so they cannot drift
here: do not copy rules, commands or feature summaries into this file.

## Read first

1. `CLAUDE.md`: the product, commands, architecture, invariants, and a table of which document to read for which task. Read the document
   for the area you touch in full before editing it.
2. `web/CLAUDE.md` for anything under `web/`, then the document its table names for your topic.
3. `api-guidelines/API-GUIDELINES.md` for API work; cite its rule ids.
4. `e2e/README.md` and `e2e/scenarios/README.md` for end-to-end tests.

## Notes

- The playbooks in `.claude/skills/` are plain Markdown and work without Claude.
- Commit subjects are Conventional Commits (`feat:`, `fix:`, `docs:`, `chore:`, `ci:`, with a scope where it helps). A pull request explains
  behaviour and risk, lists the checks that were run, and shows UI changes.
- Kotlin is indented with four spaces, `web/` and `e2e/` with two. Lines end at 140 characters.
- Run `mise install` once for the JDK and Node.
- The committed database and admin passwords are demo values that production mode refuses; no key is committed (development mode generates its own). Never commit a real secret.
