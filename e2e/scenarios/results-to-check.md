# Results to check: what lacks a classification across the whole catalog, marked or decided from one list

- **Spec**: [tests/results-to-check.spec.ts](../tests/results-to-check.spec.ts)
- **Actors**: a throwaway user who is no administrator; the seed administrator creates and removes them
- **Owns** (exclusive server-side state): one throwaway database (`e2e-checks-…`) with a source schema of its own, a
  classification of its own and a user of its own, all removed in `finally`. The list is narrowed to that classification and
  that database, so that nothing of another journey is on it.

A classification of its own is set on `orders.id` and `orders.customer_id` of the sample shop, so that two columns of
`order_totals` are to check.

## Scenario: the results to check of the whole catalog are marked or decided from their list by a person who is no administrator

1. The new user signs in, opens **Lineage** narrowed to the seeded database, coloured by that classification, opens "Results to
   check (2)" and follows **All results to check for … in the catalog**.
   - *Expected*: the page **Results to check**; the address holds `classification`.
2. They choose the seeded database in the filters.
   - *Expected*: the address holds `databaseId`; two rows, `order_totals.order_id` made from `orders.id` and
     `order_totals.customer_id` made from `orders.customer_id`.
3. They press **Mark it too** of `order_totals.order_id`.
   - *Expected*: one request that adds the classification to that column, and "Result marked"; one row is left and the
     keyboard is on the way to its result.
4. They press **Does not need it…** of the row that is left, write why and press **Save**.
   - *Expected*: a dialog named after the result says that it covers this source only; one request with the two columns, the
     classification and the reason; the list says "No result to check matches these filters." and has the keyboard.
5. They choose **Decided**.
   - *Expected*: the row, with the reason and who decided it.
6. They press **Take it back** and then Escape.
   - *Expected*: the dialog closes and **Take it back** has the keyboard.
7. They press **Take it back** again and confirm.
   - *Expected*: one request removes the decision; "No decision matches these filters.", and the list has the keyboard.
8. They choose **To check** and follow **Show in the picture**.
   - *Expected*: the row is back; the picture is around `order_totals`, coloured by the classification, and reads "Results to
     check (1)".
