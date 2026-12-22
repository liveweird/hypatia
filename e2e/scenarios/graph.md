# The graph: levels, focus and following a node

- **Spec**: [tests/graph.spec.ts](../tests/graph.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-graph-…`, `e2e-graphfocus-…`,
  `e2e-graphkinds-…`)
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

## Scenario: the graph hides and shows each kind of link from above the canvas, and keeps only what is linked

1. The administrator opens the graph of the seeded database through a link, with the filters closed.
   - *Expected*: the toggles **Reference**, **Lineage** and **Duplicate** are all on beside the level control; four
     reference lines and two lineage lines are drawn.
2. They click **Lineage** and click it again.
   - *Expected*: the lineage lines go and come back, the references stay; the address names the two kinds shown, and
     none once all three are on.
3. They turn **Reference** off with the keyboard and switch on **Only linked**.
   - *Expected*: only the lineage lines; three nodes (the view and the two tables it is made from).
4. They turn **Duplicate** off and try to turn **Lineage** off too.
   - *Expected*: Lineage stays on, its description says that at least one kind stays on, and the lines are unchanged.
5. They reload.
   - *Expected*: the kinds and **Only linked** are as they were left.
