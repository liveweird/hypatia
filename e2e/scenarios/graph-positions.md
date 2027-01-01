# Positions on the graph

- **Spec**: [tests/graph-positions.spec.ts](../tests/graph-positions.spec.ts)
- **Actors**: two throwaway people who are no administrators
- **Owns** (exclusive server-side state): one throwaway database (`e2e-positions-…`) and both people, removed in `finally`. What they
  arranged goes with them.

## Scenario: tables a person arranged on the graph stay after a reload and in another browser, a new table is put beside them, and one button puts the database back to automatic

1. Ann opens the graph of the database at the level of tables and clicks `orders`.
   - *Expected*: "Back to automatic layout" cannot be used and says why; the panel of `orders` opens, no box moves and nothing is kept.
2. They drag `orders` to the right and down.
   - *Expected*: it alone moves, and no panel opens. A message says that the tables now stay, and the API keeps a position for every
     table of the database.
3. They reload, and sign in in another browser.
   - *Expected*: both show the same picture. Bob sees the automatic one, and a button that cannot be used.
4. They press Enter on the box, Arrow Right three times, and "Move down" in the panel once; then Escape on the box.
   - *Expected*: the box is 15 pixels further right and 40 further down, and the API has that place. Escape closes the panel.
5. An import adds a table.
   - *Expected*: it stands to the right of every box that is kept, and none of those moved.
6. They open the graph around `orders` and drag it.
   - *Expected*: a line says that the layout is automatic there; no box moves, and what is kept stays as it was.
7. Back on the whole graph they press "Back to automatic layout" and confirm.
   - *Expected*: the question names six boxes. Nothing is kept any more, and the picture is the one that Bob sees.

## Not covered here (and why)

- A save or a read that fails, a full level, touch, and a refetch during a drag: `web/src/pages/GraphArrange.test.tsx` and
  `web/src/hooks/useGraphPositions.test.tsx`.
- Several databases on one canvas: `web/src/utils/graphArrangement.test.ts`.
- Two saves at once, and what goes with a database and an account: `GraphPositionTest`.
