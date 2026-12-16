# The graph: levels, focus and following a node

- **Spec**: [tests/graph.spec.ts](../tests/graph.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-graph-…`, `e2e-graphfocus-…`)
  with a source schema of its own, removed in `finally`. Level, depth and filters live in the browser context's
  localStorage; the focus lives in the address.

## Scenario: the graph shows a database as schemas, tables or columns and narrows to what its filters select

1. The administrator opens **Graph**, filters to the seeded database and switches the **Level**.
   - *Expected*: Schemas draws one node (the schema); Tables draws the six tables, the view marked as a view; Columns
     is disabled without a focus.
2. They go back to Tables and filter the table type to **View**.
   - *Expected*: one node, the view.
3. They reload.
   - *Expected*: the level and filter are kept; clearing the filters and choosing the database again draws six tables.

## Scenario: the graph focuses on a table and its neighbourhood, deepens it and follows a node to its page

1. The administrator opens the graph with a table as focus.
   - *Expected*: the chip reads "Focus: orders"; five nodes are drawn (the table, the tables it is linked to and the
     view over it), the focused one marked and a table two steps away absent.
2. They choose **Depth 2**.
   - *Expected*: six nodes; the table two steps away appears.
3. They click a node, then **Focus here**.
   - *Expected*: the details panel names the node; the chip and the address move to it.
4. They click the node again and **Open**; on the page they press **Show in graph** and then clear the focus.
   - *Expected*: the table's page opens; the graph is focused on it again; clearing leaves a plain `/graph`.
5. They focus a database, then a column.
   - *Expected*: for the database the **Columns** level is disabled and Tables draws six tables; for the column all
     three levels are enabled and the focused column is marked at the Columns level.
