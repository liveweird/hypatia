# The query page: questions, mistakes and saved queries

- **Spec**: [tests/query.spec.ts](../tests/query.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-query-…`, `e2e-saved-…`) with a
  source schema of its own, and the saved query of the second journey; every query is scoped to the journey's own
  database by name.

## Scenario: the catalog answers the questions of the product brief and marks a mistake in the editor

1. The administrator opens **Query** and runs "tables that contain a column named email".
   - *Expected*: `200`; one row, the customers table, with its place.
2. They run "tables that reference the customers table".
   - *Expected*: the orders table.
3. They run "columns whose name matches `.*_id` and whose byte length is under 16".
   - *Expected*: six identifier columns; the 256-byte `external_id` is not among them.
4. They run a query that matches nothing.
   - *Expected*: "No asset matches this query."
5. They type a query with a mistyped label.
   - *Expected*: before anything is run, the editor underlines the mistake and the Diagnostics list gives its line and
     column and the word it expected; running it is refused (`400`) with the same diagnostics; correcting it clears
     both.
6. They open **Language reference** and use an example; then they write a query and press **Show as graph**.
   - *Expected*: the example loads into the editor; the graph opens with the query in its address and draws the one
     matching table.

## Scenario: a query is saved, found again after a reload, changed, shared with everyone and deleted

1. The administrator writes a query and presses **Save as new**, names it and keeps the default visibility.
   - *Expected*: `201`, "Query saved"; the dialog said it is private; the picker shows the new query selected.
2. They reload, pick it from **Saved queries** and run it.
   - *Expected*: the editor holds its text and the results show the view.
3. They edit the text.
   - *Expected*: a **Modified** badge appears; **Save changes** answers `204` and clears it.
4. They open **Rename or share** and choose **Everyone**.
   - *Expected*: the dialog explains that everyone can use it and only the author can change it.
5. They press **Delete** and confirm.
   - *Expected*: the dialog names the query; `204`, "Query deleted", and it is gone from the picker.
