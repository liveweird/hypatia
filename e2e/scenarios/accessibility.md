# Accessibility smoke (axe, WCAG A/AA)

- **Spec**: [tests/accessibility.spec.ts](../tests/accessibility.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`) for the authenticated pages; an
  anonymous visitor for the login screen
- **Owns** (exclusive server-side state): one uniquely named `e2e-a11y-*` database for the populated
  journey (created through the API from a source schema of its own and deleted in `finally`); the
  per-page scans are read-only

This is the registered template-title exception (see README.md): one `test()` per page is
generated from a list, so a single scenario section stands in for all of them.

## Scenario: login screen has no WCAG A/AA violations

1. An anonymous visitor opens `/login` and waits for the sign-in form.
   - *Expected*: an axe scan (WCAG 2.0/2.1 A+AA, `color-contrast` waived theme-wide) reports
     zero violations.

## Scenario: `<path>` has no WCAG A/AA violations

1. The admin signs in, opens `<path>` (Overview, Databases, Explorer, Tables, Columns, Graph, Query,
   Duplicates, Suggestions, Classifications, Users, Feature flags, Integration clients, Changelog) and
   waits for its heading.
   - *Expected*: an axe scan (same tags and waiver) reports zero violations.

## Scenario: the pages of a populated catalog have no WCAG A/AA violations

1. A database is seeded and imported. The admin opens its page, the Explorer with the database
   opened, a column's asset page (with its relationships), the filled Tables and Columns lists and
   the Graph focused on that column.
   - *Expected*: every page passes the same axe scan.

## Scenario: the Suggestions page, empty and with suggestions waiting, its dialogs and the card on an asset page have no WCAG A/AA violations

1. A database is seeded and imported; the admin opens Suggestions narrowed to it.
   - *Expected*: "No suggestions match these filters." and an axe scan with zero violations.
2. A write key suggests descriptions, a classification and a link (one of the columns is described by a person afterwards, so that
   one row is not ready); the page is reloaded, then everything is ticked.
   - *Expected*: the group of five rows scans clean, and so does the page with the bar and the note of what a decision would leave out.
3. The admin opens, one after another, the reject dialog, "Approve anyway" for the changed row and the keyboard shortcuts.
   - *Expected*: each dialog passes the scan (scoped to the dialog).
4. The admin opens the column that something waits for.
   - *Expected*: its page, with the "Suggestions" card, passes the scan.

## Scenario: reset confirmation and missing-link states have no WCAG A/AA violations

1. An anonymous visitor opens the confirmation page with a syntactically valid, unissued token.
   - *Expected*: the choose-password form renders and the URL fragment disappears; axe reports
     zero violations (the same theme-wide contrast waiver applies).
2. They reload the stripped URL.
   - *Expected*: the missing-link recovery state offers another reset request and passes axe.
     No token is issued or consumed, and no server records are created.

## Not covered here (and why)

- **A dark colour scheme**: no journey of this file switches it; the contrast rule is waived for every page anyway.
- **Interactive journeys** (modals mid-flight, drag interactions): a deliberate, separate pass.
- **color-contrast** — a conscious theme-wide waiver (dimmed text by design), not a backlog.
