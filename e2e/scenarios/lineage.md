# Lineage: the flow of data, a table in focus, the path of a column, the list of paths, the colouring, a result marked from the picture or said not to need a classification, and one table opened on its own

- **Spec**: [tests/lineage.spec.ts](../tests/lineage.spec.ts)
- **Actors**: the seed administrator, and for the mark from the picture and for the decision that a result does not need a
  classification a throwaway user each who is no administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-lineage-…`, `e2e-lineagepath-…`,
  `e2e-lineagepaths-…`, `e2e-lineagecolour-…`, `e2e-lineagemore-…`, `e2e-lineagemark-…`, `e2e-lineageexempt-…`) with a source
  schema of its own, for the colouring an owner and a classification of its own, and for the mark from the picture and for the
  decision a classification and a user of their own, all removed in `finally`. The number of steps lives in the browser context's localStorage; everything else lives in the
  address.

The first five journeys read the sample shop with a second view over its view, so that data flows two steps: `orders` and
`order_items` into `order_totals`, and on into `customer_totals`. The mark from the picture and the decision read the sample
shop as it is, one step, so that a result has no next one. The last adds a second branch of two more views, `order_items` into
`product_sales` and on into `top_products`.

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

A person has linked `orders.status` to `order_totals.items_total` with a note, beside the links that the database declares.

1. The administrator opens **Lineage** narrowed to the seeded database and chooses **Paths**.
   - *Expected*: the address holds `view=paths`; two rows, from `order_items` and from `orders`, both to `customer_totals`
     in 2 steps, both staying in the seeded database.
2. They open the row from `orders`.
   - *Expected*: two steps, `orders` to `order_totals` and `order_totals` to `customer_totals`, each saying what happens
     and "From the database". The first also says "Entered by a person" and shows the note under "Note (status to
     items_total)", as text with its asterisks and tags; the second says nothing about notes.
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
9. They type `quantity` into **From** and choose `order_items.quantity` of the seeded database.
   - *Expected*: the address holds its `fromId` and `level=COLUMN`; **Columns** is chosen; From names the column; one row.

## Scenario: the paths say which of them lead to a result to check

A classification of the journey's own is on `orders.customer_id`, which `order_totals.customer_id` is made from, which
`customer_totals.customer_id` is made from in turn.

1. The administrator opens **Lineage** as **Paths**, narrowed to the seeded database.
   - *Expected*: a column "To check"; the path from `orders` names the classification, the one from `order_items` says nothing.
2. They switch **Only with something to check** on, and off again.
   - *Expected*: with it on, the address holds `toCheckOnly=true`, only the path from `orders` is listed, and a line says how many
     of the listed paths have something to check; off, both paths are listed again.
3. They open the path from `orders`.
   - *Expected*: the step `orders` to `order_totals` says "To check" with the classification; the other step does not.
4. They press **All results to check for … in the catalog**.
   - *Expected*: the list of results to check narrowed to the classification, one row, `order_totals.customer_id`.
5. They press **Mark it too** on the row and go back in the browser, without reloading.
   - *Expected*: both paths name the classification: the column passes it on, and both go through the next step.
6. They open the path from `orders` again.
   - *Expected*: the second step is now the one to check, the first is not.

## Scenario: the picture is coloured by what happens to the data, by owner and by one classification, and names the results that lack it

An owner of its own is set on `orders`, and a classification of its own on `orders.customer_id` and `order_items.quantity`.

1. The administrator opens **Lineage** narrowed to the seeded database and chooses **What happens to the data** in **Colouring**.
   - *Expected*: the address holds `colorBy=transformation`; the legend names "Copied as is" and "Aggregated"; the line from
     `orders.id` to `order_totals.order_id` is drawn as copied, the one from `order_items.quantity` to `order_totals.items_total`
     as aggregated.
2. They choose **Owner**.
   - *Expected*: the box of `orders` names the owner, the other three say "No owner"; the legend lists the owner with one table
     and "No owner" with three.
3. They choose the classification, which the select offers under "Classification" by its name with "to check: 1".
   - *Expected*: the address holds `colorBy=classification` and `colorClassification` with its key; `orders.customer_id` and
     `order_items.quantity` are marked; `order_totals.customer_id` is a result to check and `order_totals.items_total`, an
     aggregation, is not; `customer_totals.customer_id` is not flagged; the list reads "Results to check (1)"; in the light and
     in the dark scheme the line to check and its arrow have a stroke the browser resolved.
4. They open the list and choose its entry.
   - *Expected*: the panel is about the flow from `orders.customer_id` to `order_totals.customer_id`, says that the result is not
     marked, and has a link to open it.
5. They follow the link, add the classification on the column's page and save, go back, and reload.
   - *Expected*: both times `order_totals.customer_id` is marked, and `customer_totals.customer_id` is now the one result to
     check.
6. They open **Lineage** narrowed to the seeded database, with no colouring in the address.
   - *Expected*: the picture is coloured by the classification chosen last, and the address now says so.
7. They open a link that says `colorBy=owner`.
   - *Expected*: the picture is coloured by owner, and the address holds no `colorClassification`.
8. They open the screen again with no colouring in the address.
   - *Expected*: it is coloured by their own classification again; the link changed nothing.

## Scenario: a person who is no administrator marks a result from the picture with one press and the picture stays where it was

A classification of its own is set on `orders.id` and `orders.customer_id`, and the administrator creates a user.

1. The new user signs in and opens **Lineage** narrowed to the seeded database, coloured by that classification.
   - *Expected*: no "Classifications" in the menu; three boxes; `order_totals.customer_id` is a result to check, and the list
     reads "Results to check (2)".
2. They press **Zoom In**, open the list and choose `orders.customer_id to order_totals.customer_id`.
   - *Expected*: the view is closer than the one that fits the whole picture; the panel is about that pair.
3. They press **Mark order_totals.customer_id as … too**.
   - *Expected*: one request that adds the classification to that column, and "Result marked"; the row is marked and its line is
     no longer one to check; the list reads "Results to check (1)"; the button is gone and the panel has the keyboard; the view
     is at the same zoom and place, and the box of `order_totals` has not moved.

## Scenario: a result that does not need the classification is said so with a reason, leaves the results to check, and comes back when that is taken back

A classification of its own is set on `orders.customer_id`, and the administrator creates a user.

1. The new user signs in and opens **Lineage** narrowed to the seeded database, coloured by that classification.
   - *Expected*: `order_totals.customer_id` is a result to check.
2. They press **Zoom In**, open "Results to check (1)", choose `orders.customer_id to order_totals.customer_id` and press
   **It does not need …**.
   - *Expected*: a dialog says when to use this, that it covers this source only and that it can be taken back.
3. They write why and press **Save**.
   - *Expected*: one request with the two columns, the classification and the reason; "Taken off the results to check"; the row
     is no longer marked to check; the list reads "Results to check (0)" and names the pair under "Checked, … not needed (1)";
     the panel has the keyboard and says the reason and who said it; the view is at the same zoom and place.
4. They reload, open the list, choose the pair, press **Take it back** and then Escape.
   - *Expected*: the reason was kept; the dialog closes, the panel stays open and **Take it back** has the keyboard.
5. They press **Take it back** again and confirm with **Take it back**.
   - *Expected*: one request removes the decision; "Back among the results to check"; the row is to check
     again, the list reads "Results to check (1)", the panel has the keyboard and offers the decision again.

## Scenario: one table of the lineage goes a step further on its own, and back

1. The administrator opens **Lineage** with `order_items` in focus, 0 steps towards the sources and 1 towards the results.
   - *Expected*: three boxes; `order_totals` says that one result and one source are not shown, `product_sales` one result.
2. They press the number at the right edge of `order_totals`.
   - *Expected*: `customer_totals` is drawn and `top_products` is not; `order_totals` and `customer_totals` are both inside the
     canvas; the numbers of steps are still 0 and 1; the address has `downstreamOfId` once and no `upstreamOfId`.
3. They press the number at its left edge.
   - *Expected*: `orders` is drawn, a source that is not on the way from the focus; the address has both; the chip reads
     "Tables opened one by one: 1", one table on both sides.
4. They reload.
   - *Expected*: the same five boxes.
5. By keyboard: **Enter** on the header of `product_sales`, then **Enter** on "Show the other results: 1" in its panel.
   - *Expected*: `top_products` is drawn; the button now says "Hide the results shown from here" and still has the keyboard; the
     chip reads "Tables opened one by one: 2".
6. They press **Enter** again.
   - *Expected*: `top_products` is gone, the chip reads 1, and the button offers it again and still has the keyboard.
7. They press **Enter** once more, then **Copy link**.
   - *Expected*: the copied address says the focus, both numbers of steps and both lists, each id in the order of opening.
8. They press the chip's **Hide everything opened one by one**.
   - *Expected*: three boxes, neither list in the address, and the keyboard on the controls above the picture.

## Not covered here (and why)

- **A server too busy to draw** (`429`): a journey cannot fill the slots without flooding the shared stack. The bound and the wait are
  in `LineageSlotsTest` and `LineageTest` (server), the alert and "Try again" in `Lineage.test.tsx`.
