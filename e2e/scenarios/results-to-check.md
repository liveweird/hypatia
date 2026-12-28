# Results to check: what lacks a classification across the whole catalog, marked or decided from one list

- **Spec**: [tests/results-to-check.spec.ts](../tests/results-to-check.spec.ts)
- **Actors**: a throwaway user who is no administrator (the first journey), whom the seed administrator creates and removes; the
  seed administrator (the others)
- **Owns** (exclusive server-side state), for each journey: one throwaway database (`e2e-checks-…`) with a source schema of its
  own and classifications of its own, and for the first a user of its own, all removed in `finally`. The list is narrowed to
  that database (the first journey's to its classification too), so that nothing of another journey is on it.

Classifications of its own are set on `orders.id` and `orders.customer_id` of the sample shop, so that two columns of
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

## Scenario: several results are marked at once from the list

`orders.id` and `orders.customer_id` carry a classification each, two different ones.

1. The administrator opens **Results to check** narrowed to the seeded database and ticks **Select all rows on this page**.
   - *Expected*: two rows; the bar says "2 selected" and each row is ticked.
2. They press **Mark the results too**.
   - *Expected*: a dialog that says it is about two rows.
3. They confirm with **Mark the results too**.
   - *Expected*: one request for each classification, each with its own result only; "Classifications added to results: 2"; the list says "No
     result to check matches these filters." and has the keyboard, and the bar is gone. Each column of `order_totals` carries the
     classification of its source and not the other.

## Scenario: several results are said not to need the classification at once, with one reason

`orders.id` and `orders.customer_id` carry one classification.

1. The administrator opens **Results to check** narrowed to that classification and the seeded database, ticks **Select all
   rows on this page** and presses **They do not need it…**.
   - *Expected*: two rows selected; a dialog that says it is about two rows and asks why.
2. They write why and press **Save**.
   - *Expected*: one request for each row, both with that reason; "Taken off the results to check: 2"; the list says "No
     result to check matches these filters." and has the keyboard, and the bar is gone.
3. They choose **Decided**.
   - *Expected*: the two rows, each with the reason, and nothing to tick.

## Scenario: a decision that no longer applies is listed with why and cleared

`orders.customer_id` carries a classification of the journey's own. Through the API the administrator says, with a reason, that
`order_totals.customer_id` does not need it, and then marks that column with it after all.

1. The administrator opens **Results to check** narrowed to that classification and the seeded database, and chooses
   **Decided**.
   - *Expected*: "No result to check matches these filters." under **To check** and "No decision matches these filters." under
     **Decided**.
2. They choose **No longer applies**.
   - *Expected*: the address holds `state=SILENT`; one row, with the reason and "No longer applies: the result has the
     classification now."
3. They press **Clear the decision**.
   - *Expected*: a dialog "Clear the decision?".
4. They confirm with **Clear the decision**.
   - *Expected*: one request removes the decision; "Decision cleared"; the list says "No decision that no longer applies
     matches these filters." and has the keyboard.
5. They open the page of `order_totals.customer_id`.
   - *Expected*: its history says that the decision was taken back.

## Scenario: a column's page says what it is to check for, and its source's page the results to check made from it

`orders.customer_id` carries a classification of the journey's own.

1. The administrator opens the page of `order_totals.customer_id`.
   - *Expected*: a card "Result to check" with one row under "To check": that classification, made from `orders.customer_id`.
2. They press **Does not need it…**, write why and press **Save**.
   - *Expected*: one request says it for that pair; "Taken off the results to check"; the card is now "Decisions about this
     result", with the row and the reason under "Decided", and has the keyboard.
3. They press **Take it back** and confirm.
   - *Expected*: one request removes the decision; the row is under "To check" again and the card has the keyboard.
4. They press **Mark it too**.
   - *Expected*: "Result marked"; the card is gone and the keyboard is on the page; the column carries the classification, and
     its history names it by its key.
5. The mark is taken off again (through the API), and they open the page of `orders.customer_id`, the source.
   - *Expected*: a card "Results to check made from this column" with one row under "To check": that classification and the
     result `order_totals.customer_id`; no card "Result to check".
6. They press **Mark it too** there.
   - *Expected*: one request adds the classification to `order_totals.customer_id`; the card is gone and the keyboard is on
     the page.

## Scenario: a decision that applies again while its clearing is being confirmed is kept

`orders.customer_id` carries a classification of the journey's own. Through the API the administrator says, with a reason, that
`order_totals.customer_id` does not need it, and then marks that column with it after all.

1. The administrator opens **Results to check** under **No longer applies**, narrowed to that classification and the seeded
   database, and presses **Clear the decision**.
   - *Expected*: a dialog "Clear the decision?".
2. While it is open a colleague (through the API) takes the mark off `order_totals.customer_id`. The administrator confirms.
   - *Expected*: the request says to remove only a decision that still says nothing and answers `409`; the dialog says that the
     decision applies again and was kept, and **Clear the decision** is disabled; the list is read again and has no row, and the
     dialog still says what it was asked about.
3. The administrator presses **Cancel**.
   - *Expected*: the list has the keyboard.
4. They choose **Decided**.
   - *Expected*: the row, with the reason.
