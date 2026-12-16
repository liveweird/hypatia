# Explorer, Tables and Columns lists, bulk classification

- **Spec**: [tests/explorer-and-lists.spec.ts](../tests/explorer-and-lists.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-explorer-…`, `e2e-lists-…`,
  `e2e-bulk-…`) with a source schema of its own, removed in `finally`. The explorer's open nodes and the
  lists' filters, page size and selections live in the browser context's localStorage only.

## Scenario: the explorer opens a database level by level, finds assets by name and opens one from the results

1. The administrator opens **Explorer** and opens the seeded database from its row.
   - *Expected*: the database row says it has one schema; opening shows the schema with its six tables.
2. They focus the schema and press Right, Down and Right.
   - *Expected*: the tables appear (`customers` with six columns, the view among them), focus moves to
     `customers`, and its columns appear with their data types.
3. They reload the page.
   - *Expected*: what was open is still open.
4. They press Enter on a column.
   - *Expected*: its asset page opens, with the breadcrumb naming the database.
5. They search the catalog for a column name.
   - *Expected*: a flat list of matches with each place (`database / schema / table`); the result opens the column's
     page. A name nothing has gives "Nothing has that name."; clearing the search brings the tree back.

## Scenario: the Tables and Columns lists narrow by their filters and keep them across a reload

1. A column is classified and described. The administrator opens **Tables**, filters to the database, then to table
   type **View**, then back to **Table** with a classification.
   - *Expected*: the view alone is listed; then only the table whose column carries the classification, with that
     classification shown as an inherited (outlined) badge.
2. They reload.
   - *Expected*: the filter panel is open, the filters are as they were and the list is the same (filters are kept
     per page in the browser, not in the address).
3. They clear the filters.
   - *Expected*: every table is listed again.
4. They open **Columns**, filter to the database, set the page size to 60 and narrow by data type, then by "Has a link
   of kind: Reference", then by "Not classified".
   - *Expected*: 26 columns, then the numeric ones, then the columns at either end of a foreign key, then every
     column but the classified one; the link filter survives a reload.

## Scenario: selected columns are classified and given an origin in one step

1. The administrator opens **Columns** filtered to the database and ticks two columns.
   - *Expected*: the Bulk actions bar says "2 selected".
2. They **Add classifications** "GDPR: personal data".
   - *Expected*: the dialog says it changes two assets; after **Apply** the toast says the assets were updated, the
     bar disappears and both rows carry the badge, others do not.
3. They select one column and **Set origin** to Manual input; they select the other and **Remove classifications**.
   - *Expected*: the first row shows the origin; the second loses the badge and the first keeps it.
4. They tick **Select all rows on this page**, then **Clear selection**.
   - *Expected*: the bar counts all 26 rows, then disappears.
