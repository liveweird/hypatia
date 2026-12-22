# Lineage: the flow of data, a table in focus and the path of a column

- **Spec**: [tests/lineage.spec.ts](../tests/lineage.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-lineage-…`, `e2e-lineagepath-…`)
  with a source schema of its own, removed in `finally`. The number of steps lives in the browser context's
  localStorage; everything else lives in the address.

Both journeys read the sample shop with a second view over its view, so that data flows two steps: `orders` and
`order_items` into `order_totals`, and on into `customer_totals`.

## Scenario: lineage draws the flows of a database from source to result and puts a table in focus with a depth for each side

1. The administrator opens **Lineage** narrowed to the seeded database.
   - *Expected*: the four tables that take part in a flow are drawn and the other three are not; sources stand left of
     their results; "Starting points" lists `orders` and `order_items`, "End points" lists `customer_totals`.
2. They search the side list for `customer_totals` and choose it.
   - *Expected*: the chip reads "Focus: customer_totals", the address holds the focus and all four tables are drawn.
3. They press **One step fewer towards the sources** twice.
   - *Expected*: only `order_totals` and `customer_totals` are drawn; `order_totals` says that two sources are not shown.
4. They press **One more step towards the sources**.
   - *Expected*: `orders` and `order_items` are back.
5. They press **Copy link**, take one step away again, and open the copied address.
   - *Expected*: the address holds the focus and both numbers of steps; it shows the same focus with all four tables.

## Scenario: a column's whole path lights up from the asset page, and a line says what happens to the data

1. The administrator opens the page of `order_totals.items_total` and presses **Show lineage**.
   - *Expected*: the table is in focus and the column picked; its sources `order_items.quantity` and
     `order_items.unit_price` and its result `customer_totals.spent` are on the path, `orders.id` is not; a line of text
     names the path and counts its columns.
2. They reload.
   - *Expected*: the same.
3. On the canvas they press the line from `order_totals.items_total` to `customer_totals.spent`, then close the panel.
   - *Expected*: the panel is about that line and the line is marked.
4. They press the row of `orders.id`, then press it again.
   - *Expected*: first the path of `orders.id` is lit (to `order_totals.order_id`, not through `items_total`) and the
     address holds the column; then no path is lit.
5. They open **Flows shown**, choose the flow from `orders` to `order_totals`, then the pair "id to order_id".
   - *Expected*: the panel says the data is copied as is and that the link comes from the database.
6. They choose the header of `order_totals` and **Open**; they go back, choose it again and **Show in graph**.
   - *Expected*: the table's page opens; the graph opens focused on the table.
7. They open the lineage with the column picked again and choose `orders` among the starting points.
   - *Expected*: `orders` is in focus and no column is picked any more.
