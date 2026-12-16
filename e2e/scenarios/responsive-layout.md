# Responsive lists and catalog views

- **Spec**: [tests/responsive-layout.spec.ts](../tests/responsive-layout.spec.ts)
- **Actors**: seeded administrator, with unchanged account preferences
- **Owns** (exclusive server-side state): uniquely named `e2e-layout-*` and `e2e-layout-suggest-*` databases (each read from a source
  schema of its own) imported through the API and deleted in `finally`, and the write key of the last journey (revoked in `finally`). All other screens are read-only;
  filter state belongs only to this browser context.

## Scenario: data lists fill the desktop canvas and contain scrolling on narrow screens

1. Sign in and visit Classifications and Users at 1920px width.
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

## Not covered here (and why)

Import-result variants and every form/modal are not exhaustively exercised by this journey;
their functional scenarios remain separate. The layout assertions target regressions observed
in real-browser auditing and supplement the existing accessibility journey.
