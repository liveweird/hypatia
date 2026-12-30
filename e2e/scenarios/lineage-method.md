# Lineage read from code, checked by a person

- **Spec**: [tests/lineage-method.spec.ts](../tests/lineage-method.spec.ts)
- **Actors**: the seed administrator and one write-scope integration key, standing for an agent that reads an application's code
- **Owns** (exclusive server-side state): one throwaway database (`e2e-lineage-method-…`, from a source schema of its own) and the
  key (revoked in `finally`). The Suggestions page is workspace-wide, so the journey narrows it to its own database.

## Scenario: lineage an agent read from code is approved, corrected under the same link and kept when its removal is rejected

1. The key adds through `add_links` a derived-from link from `orders.total` to `order_items.unit_price`, "copied as is", with a note
   of two parts: what the result means, and after an empty line where in the application's code it was found.
   - *Expected*: `mode: "suggested"`, one pending.
2. The administrator opens Suggestions narrowed to the database and approves the row with its button.
   - *Expected*: the row is "Ready" and shows the note; the report says "1 suggestion approved.".
3. The key reads `list_links` for the database, narrowed by the application's line of the note, and sends `update_links` with another
   note and "aggregated" for the link it found.
   - *Expected*: one link with the old note; `mode: "suggested"`, one pending.
4. The administrator opens Suggestions again.
   - *Expected*: the row says "Correct a link", leads to the other end, says "What happens to the data: from Copied as is to
     Aggregated", shows the new note and, beneath "Now:", the old one.
5. The administrator opens the column before deciding.
   - *Expected*: the catalog (API and the Relationships card) still has the old transformation and note.
6. The administrator goes back to Suggestions and approves the correction.
   - *Expected*: the report says "1 suggestion approved."; the link has the same id, on the column's page with "Aggregated" and the
     new note, not the old one; the History says "Link changed", "What happens to the data: Copied as is → Aggregated", and the
     old note under "Before:" and the new one under "After:"; `list_links` gives the same `linkId`.
7. The key suggests the link's removal with `remove_link`; the administrator rejects it with a reason.
   - *Expected*: `mode: "suggested"`; the row shows the note that would go with the link, under "Note on the link:"; the report says
     "1 suggestion rejected." and the row is gone.
8. The administrator opens the column and the key reads its rejected suggestions.
   - *Expected*: the link is still there under the same id with the new note; `list_suggestions` gives the removal as REJECTED with
     the reason.
9. The administrator removes the link after all (over the API) and reloads the column's page.
   - *Expected*: the History says "Link removed" and, under "Its note:", the note the link had.

## Not covered here (and why)

- The method itself (what counts as lineage, what a later run compares): it is the server's to test, over MCP; this journey keeps to
  the person's side.
- A correction that is forced, edited before approval or whose link is gone: pinned by the server and page tests.
