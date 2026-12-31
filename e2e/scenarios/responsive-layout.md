# Responsive lists and catalog views

- **Spec**: [tests/responsive-layout.spec.ts](../tests/responsive-layout.spec.ts)
- **Actors**: seeded administrator, with unchanged account preferences
- **Owns** (exclusive server-side state): one throwaway owner (key `e2e-layout-owner-*`, deleted in `finally`), uniquely named
  `e2e-layout-*` and `e2e-layout-suggest-*` databases (each read from a source schema of its own) imported through the API and deleted
  in `finally`, the write key of the suggestions journey (revoked in `finally`), and for each language of the last journey an
  `e2e-phone-*` database and an administrator of its own (both deleted in `finally`). All other screens are read-only;
  filter state belongs only to this browser context.

## Scenario: data lists fill the desktop canvas and contain scrolling on narrow screens

1. A throwaway owner is made over the API (the list has no seeded rows). Sign in and visit Classifications, Owners and Users at 1920px width.
   - Expected: each loaded table fills the content canvas after sidebar and padding.
2. Resize each screen to 390px and scroll its first row action (the Edit button or the Operations menu) into view.
   - Expected: the action remains reachable and the document does not scroll horizontally.
3. Visit Feature flags and Changelog at 390px.
   - Expected: loaded content remains inside the viewport, including the flags table and older changelog text.

## Scenario: populated catalog lists, the explorer tree, the graph and the query editor remain usable on mobile

1. Seed the sample shop as a database and open **Databases** at 390px, filtered to it.
   - Expected: every header and cell fits within its column and the row's Operations menu is
     reachable without making the document overflow.
2. Open **Tables** and **Columns**.
   - Expected: both populated lists stay inside the viewport.
3. Search the **Explorer** for the database name, then open **Graph**.
   - Expected: the match list renders and neither page overflows.
4. Open **Query** and enter a valid draft.
   - Expected: the editor is wider than 240px, **Run** is enabled and in view, and the page stays within the viewport.

## Scenario: the suggestions can be read and decided on a phone without scrolling sideways

1. Seed a database, let a write key suggest a long description, a classification, a second description and a link for the
   `customers` table, and open **Suggestions** at 390px narrowed to the database.
   - *Expected*: the group of four rows is listed and the document does not scroll horizontally.
2. Scroll each of three rows' first-cell buttons ("Approve", "Reject") into view.
   - *Expected*: each is in the viewport, still without sideways scrolling.
3. Tick the table's group and approve it from the bar.
   - *Expected*: the bar is in the viewport; the report ("4 suggestions approved.") is in the viewport and the page stays within it.

## Scenario: every page fits a phone and has no WCAG A/AA violations there, in English

1. Seed a database, put the classification with the longest name on one of its columns, create an administrator with the language, and
   sign in as that person at desktop width.
   - *Expected*: the Overview in the person's language.
2. At 390px open every page of the app: the lists, the graph and the lineage around a table (also coloured by owner), the list of paths from that table, the results to check of the database (one, with that classification), the owners to decide of the database (none), a database, the asset pages of the database, a table and a column, the forms of a user,
   the administration pages (Settings among them), the changelog and an address that does not exist.
   - *Expected*: no page is wider than the screen, no badge in a table is cut, and each passes the axe scan (header and menu included).
3. Open the menu with its button, which has a name and says whether the menu is open, and follow a link.
   - *Expected*: the links of the menu are hidden, from the keyboard too, until it is opened; the page opens and the menu is closed again.

## Scenario: every page fits a phone and has no WCAG A/AA violations there, in Polish

1. The same steps as a person whose language is Polish, whose words are longer.
   - *Expected*: the same, with the Overview named in Polish.

## Not covered here (and why)

Import-result variants and every form/modal are not exhaustively exercised by this journey;
their functional scenarios remain separate. The layout assertions target regressions observed
in real-browser auditing and supplement the existing accessibility journey. The question before agent access is turned off and
the notice that it is off are measured at 390px by `switches.spec.ts`, since a switch is the whole stack's.
