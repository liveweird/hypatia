# Suggested links on the graph

- **Spec**: [tests/suggested-links-graph.spec.ts](../tests/suggested-links-graph.spec.ts)
- **Actors**: the seed administrator and one throwaway integration key with the `write` scope
- **Owns** (exclusive server-side state): one throwaway database (`e2e-suglinks-…`) with a source schema of its own, and the
  key, revoked in `finally`. The switch of the graph lives in the browser context's localStorage and in the address.

## Scenario: links that an agent suggested are drawn on the graph only when asked, lead to exactly their suggestions, and are confirmed there by a person

1. A person links a column of `payments` to one of `products` (the database declares none). An agent with a write key
   suggests two links of kind lineage between columns of `orders` and of `order_items`, and suggests to remove the person's link.
   - *Expected*: they are suggestions only: the graph of the API has no lineage edge and still has the person's link.
2. The administrator opens **Graph**, narrows it to the database and looks at Tables.
   - *Expected*: six nodes; the switch **Show suggested links** is off, and there is no list of suggested links and no legend entry for them.
3. They switch it on.
   - *Expected*: the list **Suggested links** has the lines, among them "orders to order_items: Lineage, suggested to add, 2
     suggestions", with no button that decides anything; the legend of the suggested lines is laid over the canvas; still six
     nodes, and the canvas and the boxes of four tables have not moved by a pixel on the page (1280 x 720).
4. They reload.
   - *Expected*: the switch is still on (remembered, and in the address as `suggestedLinks=true`) and the line is there again.
5. They put the pointer on the removal line, which lies on the person's confirmed line, and click.
   - *Expected*: what the pointer meets there is the suggested line; the Suggestions page opens narrowed to it, with chips for
     the two tables and one suggestion of that key. Going back returns to the graph with the switch still on.
6. They follow the line of the two suggested additions.
   - *Expected*: the Suggestions page opens narrowed to that line: chips name the two tables (names from the API, not from the
     address), and the list holds exactly the two suggestions of that key.
7. They select both and approve them.
   - *Expected*: "2 suggestions approved."; the graph of the API now has one confirmed lineage edge from `orders` to `order_items`
     that stands for two links; back on the graph the switch is still on, the line from `orders` to `order_items` is no longer
     among the suggested links, and the removal, which still waits, is.

## Not covered here (and why)

- A suggested addition and a suggested removal on the very same path (the same two tables): one of them is on top for the
  pointer. The list of links beside the canvas reaches both, and is the keyboard and screen-reader way to every line.
- Suggested removals and the levels of schemas and columns: the server tests pin that the line's count equals the list's total on
  every level, and the page tests draw both actions.
