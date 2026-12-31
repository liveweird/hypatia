# Accessibility smoke (axe, WCAG A/AA)

- **Spec**: [tests/accessibility.spec.ts](../tests/accessibility.spec.ts)
- **Actors**: the seed administrator (`admin@hypatia.local`) for the authenticated pages; an
  anonymous visitor for the login screen
- **Owns** (exclusive server-side state): one uniquely named `e2e-a11y-*` database for the populated
  journey (created through the API from a source schema of its own and deleted in `finally`); an
  `e2e-colours-*` database with 14 classifications `e2e-<colour>-*`, deleted in `finally`; the
  per-page scans are read-only

This is the registered template-title exception (see README.md): one `test()` per page is
generated from a list, so a single scenario section stands in for all of them.

## Scenario: login screen has no WCAG A/AA violations

1. An anonymous visitor opens `/login` and waits for the sign-in form.
   - *Expected*: an axe scan (WCAG 2.0/2.1 A+AA, `color-contrast` waived theme-wide) reports
     zero violations. Here and in every scan below, the badges and the titles of alerts on the
     page are judged by `color-contrast` too.

## Scenario: `<path>` has no WCAG A/AA violations

1. The admin signs in, opens `<path>` (Overview, Databases, Explorer, Tables, Columns, Graph, Lineage, Results to check,
   Owners to decide, Query, Duplicates, Suggestions, Classifications, Owners, Users, Feature flags, Integration clients, Settings, Changelog) and
   waits for its heading.
   - *Expected*: an axe scan (same tags and waiver) reports zero violations.

## Scenario: the pages of a populated catalog have no WCAG A/AA violations

1. A database is seeded and imported. The admin opens its page, the Explorer with the database
   opened, a column's asset page (with its relationships), the filled Tables and Columns lists,
   the Graph focused on that column, Lineage around its table with the column's path lit, the
   same picture coloured by what happens to the data, by owner and by the classification "GDPR: personal data" put on that column
   (with the list of results to check open), that table in focus alone with its results opened one by one (the marks at the
   edges of the boxes as buttons), the paths from that column as a list with its row opened, and the results to check of the database with the filters open.
   - *Expected*: every page passes the same axe scan.

## Scenario: a classification of any colour reads well, as a badge and as an outline, in the light and the dark scheme

1. A database is seeded and imported, and one classification is made in each of the 14 colours of the palette; all are put on one column.
   The admin opens the column's page in the light scheme, then its table's page, which shows them as outlines.
   - *Expected*: all 14 badges are there and each reads at 4.5:1 or better (axe's `color-contrast`).
2. The browser asks for the dark scheme; the same two pages.
   - *Expected*: the same.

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

- **A dark colour scheme**, except for the badges: no other journey of this file switches it.
- **Interactive journeys** (modals mid-flight, drag interactions): a deliberate, separate pass.
- **What a switch turned off shows** (the questions before agent access is turned off and on, its notice on Integration clients, the
  telemetry panel with telemetry off): `switches.spec.ts` scans them, since a switch is the whole stack's.
- **color-contrast** — a conscious theme-wide waiver (dimmed text by design), not a backlog. Badges and alert titles are outside it.
