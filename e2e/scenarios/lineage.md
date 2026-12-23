# Lineage: the flow of data, a table in focus, the path of a column and the list of paths

- **Spec**: [tests/lineage.spec.ts](../tests/lineage.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-lineage-…`, `e2e-lineagepath-…`,
  `e2e-lineagepaths-…`) with a source schema of its own, removed in `finally`. The number of steps lives in the browser context's
  localStorage; everything else lives in the address.

All three journeys read the sample shop with a second view over its view, so that data flows two steps: `orders` and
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

## Scenario: the paths list says where data ends up, for a database and for one column, and shows a path in the picture

1. The administrator opens **Lineage** narrowed to the seeded database and chooses **Paths**.
   - *Expected*: the address holds `view=paths`; two rows, from `order_items` and from `orders`, both to `customer_totals`
     in 2 steps, both staying in the seeded database.
2. They open the row from `orders`.
   - *Expected*: two steps, `orders` to `order_totals` and `order_totals` to `customer_totals`, each saying what happens
     and "From the database".
3. They press **Show in the picture**.
   - *Expected*: the picture with `orders` in focus; `order_totals` and `customer_totals` are drawn.
4. They open the page of `order_items.quantity` and press **Where the data ends up**.
   - *Expected*: Paths of columns with From naming the column; the address holds `view=paths`, `level=COLUMN` and
     `fromId`; one row to `customer_totals.spent`, 2 steps, "Aggregated".
5. They reload.
   - *Expected*: the same row.
6. They choose **Tables**.
   - *Expected*: one row from `order_items` to `customer_totals`; a note says the column stands for its table.
7. They type `customer_totals` into **To** and choose the one of the seeded database.
   - *Expected*: the address holds `toId`; one row; a "Through" column in place of "Ways".
8. They clear **From**.
   - *Expected*: two rows into `customer_totals`, from `orders` and from `order_items`.
