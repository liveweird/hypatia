# Agents suggest, people approve

- **Spec**: [tests/suggestions.spec.ts](../tests/suggestions.spec.ts)
- **Actors**: the seed administrator, write-scope and trusted-scope integration keys (always more than one in the second journey),
  and in the fourth journey a throwaway regular user; the owner journey has three owners of its own (`e2e-sug-own-…`, deleted in `finally`)
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-suggest-…`, `e2e-suggest-no-…`,
  `e2e-suggest-edit-…`, `e2e-suggest-seen-…`, `e2e-suggest-user-…`, `e2e-suggest-all-…`, `e2e-suggest-trusted-…`, `e2e-suggest-badge-…`, `e2e-suggest-owner-…`, `e2e-suggest-back-…`, `e2e-suggest-again-…`, each from a source schema of its own; `e2e-suggest-doc-…`
  for the import, which has no source), the keys (revoked in `finally`), in the first journey one classification of its own
  (`e2e-sug-…`, deleted after its database) and in the fifth the regular user (deleted in `finally`). The Suggestions page and the
  badge of the navigation are workspace-wide and other files keep suggestions of their own, so every journey narrows the page to
  its own database and none asserts the number on the badge.

## Scenario: an agent with a write key proposes, nothing looks confirmed, and a person approves a whole table at once

1. An agent with a write key proposes through `annotate_assets` the descriptions of the table `orders` and of its columns `total`
   and `status`, a classification of `total` (one that the journey created) and the description of a column of another table
   (`products.name`), and through `add_links` a derived-from link from `total`.
   - *Expected*: both answers have `mode: "suggested"`; five and then six are pending.
2. Nothing looks confirmed: the agent reads the column back with `get_asset`, the administrator reads it through the API, opens its
   page and the Columns list filtered by the classification.
   - *Expected*: no description and no classification in the agent's answer (only its own three waiting suggestions) or in the API; on the
     page the Suggestions card says "3 waiting for a decision" and shows the text and the classification, while the Metadata card says
     "No description yet." and shows neither, and the History says "Nothing recorded yet."; the Columns list says "No columns match these filters.".
3. The administrator opens Suggestions narrowed to the database, ticks the group of the table `orders` and approves it.
   - *Expected*: the group has five rows and the other table's one; the bar says "5 suggestions selected"; the report says "5 suggestions
     approved." and "The catalog changed on 4 assets." (the table, its two columns and the column the link leads to); the other
     table's suggestion still waits.
4. The administrator opens the column again and the Columns list.
   - *Expected*: the Metadata card shows the description and the badge, the Suggestions card is gone, the History says "From a
     suggestion by <key>" and "Admin" and not "via an agent", the link is "Entered by a person", the list finds the column and the
     agent now reads the description and the classification as the catalog's.

## Scenario: a rejection with a reason from the keyboard is read by the agent, refused when it asks again and shown on another key's row

1. Two write keys propose the same description of a column.
   - *Expected*: both rows wait, the second one "Ready".
2. The administrator opens Suggestions narrowed to the database, gives the first key's row the focus, presses `r`, types a reason
   and presses Enter.
   - *Expected*: the dialog names the first key only; the report says "1 suggestion rejected." and the row is gone.
3. The first key reads its rejected suggestions and proposes the same again.
   - *Expected*: `list_suggestions` gives the row as REJECTED with the reason; the second `annotate_assets` stores nothing and
     answers `refused` with the path, the fact, the action and the reason.
4. The second key's row, which was waiting when the other was rejected, is looked at.
   - *Expected*: it says "Rejected before", "Rejected before: Admin," and the reason; selecting it says that one of them needs a
     closer look and will be skipped and that nothing selected is ready, and "Approve 0" is disabled.
5. "Approve anyway…" on that row, then Cancel.
   - *Expected*: the dialog tells who rejected it and why, and that nothing is entered; the column still has no description.
6. The list is switched to Rejected.
   - *Expected*: the first key's row says "Rejected", who decided and the reason.

## Scenario: a description somebody changed meanwhile is left out of bulk approval, approved over by hand, and an edit is told in the history

1. A write key proposes the descriptions of two columns of one table and of a column of another; a person describes the first
   column of the first table by hand afterwards.
   - *Expected*: that row says "Changed since" and "Now:" with the person's text; the other says "Ready".
2. The administrator ticks the first table's group and approves.
   - *Expected*: the bar says "2 suggestions selected" and that one needs a closer look and will be skipped; the report says "1
     suggestion approved." and "1 suggestion was left as it was:" with a link to the column and "It needs a closer look, so it was
     not sent."; the person's text is still the column's description.
3. "Approve anyway…" on the left-out row.
   - *Expected*: the dialog shows "What is there now (read just now)" with the person's text and "What would replace it" with the
     agent's; approving answers `204` and the column has the agent's text.
4. "Edit and approve…" (from the row's menu) on the third suggestion, with other words in the field.
   - *Expected*: the field starts with the agent's text; approving answers `204`.
5. The administrator opens both columns.
   - *Expected*: both histories say "From a suggestion by <key>" and "Admin", neither "via an agent"; only the edited one says "The
     approver changed the suggestion before approving it." and its description is the changed words.

## Scenario: a person who approves over a change is stopped when another reason came up while the dialog was open, and approves after looking again

1. A write key proposes the description of a column; a person describes it by hand afterwards. The administrator presses "Approve
   anyway…" on the row.
   - *Expected*: the dialog says "Changed since" and shows the person's text.
2. While it is open a second write key proposes another description of the same column (through MCP). The administrator approves.
   - *Expected*: `409` of type `suggestion-condition-changed`; the dialog says that what stands in the way changed after it was
     opened, the button is disabled, and the column still has the person's text.
3. They press "Look again" and approve.
   - *Expected*: `204`; the dialog closes and the column has the first agent's text.

## Scenario: a person who is not an administrator approves and rejects suggestions too

1. A write key proposes the descriptions of two columns; a regular user (no administration) signs in.
   - *Expected*: there is no Users link and there is a Suggestions link.
2. The user opens Suggestions narrowed to the database, approves one row with its button and rejects the other with a reason.
   - *Expected*: the reports say "1 suggestion approved." and "1 suggestion rejected.".
3. The user opens the approved column; the key lists what it suggested.
   - *Expected*: the description is shown and the History says "From a suggestion by <key>" and names the user, not "via an agent";
     `list_suggestions` gives one APPROVED and one REJECTED row with the reason.

## Scenario: everything the filters find is decided in one go, after it is counted: what would be left out and what nobody read are told first

1. A write key proposes descriptions of the 30 columns of one table (one of them a long text), and a second write key a different
   description of the first column.
   - *Expected*: 31 wait; the API says how many of them are "Disputed" (the first column's two), which is what an approval cannot take.
2. The administrator opens Suggestions narrowed to the database.
   - *Expected*: twenty rows are on the page, and the button says "Decide all 31 found…".
3. The button is pressed.
   - *Expected*: the dialog "Decide all 31 found" says that 31 waiting suggestions were found by the filters on screen, how many of
     each kind (all descriptions), how many need a closer look and are left out of an approval, that one of the suggestions to be
     approved has a long text that was shown cut off and that nobody opened in full (it is approved as it is), and the database
     as the filter in force; "Approve" counts only the ready ones. Cancel closes it and nothing was decided (31 still wait).
4. The long text is opened in the list ("Show all") and the button is pressed again.
   - *Expected*: the warning about a text nobody opened is gone.
5. The administrator approves.
   - *Expected*: the request is answered with `200`; the dialog closes and one report says how many were approved and that the
     disputed rows were left as they were because they needed a closer look and were not sent; the report has the focus.
6. The column with the long text and the disputed column are read through the API.
   - *Expected*: the first has the description (the whole long text); the second has none; the API counts only the disputed rows
     as waiting, and the page no longer offers "Decide all".

## Scenario: a trusted key applies at once and nothing of it waits for a person

1. A trusted key annotates a column with a description and a classification.
   - *Expected*: the answer has `mode: "applied"` and `changed: 1`.
2. The administrator opens the column and Suggestions narrowed to the database.
   - *Expected*: the page shows the description and the badge and the History says "<key> via an agent"; the list says "No
     suggestions match these filters."; the API counts none waiting; the key's own `list_suggestions` is empty for every status.

## Scenario: an import with a write key brings the structure and leaves the comments for a person to approve

1. A write key imports a schema document for a new database with a comment on the schema, the table and the column.
   - *Expected*: the import succeeds, `leftOut.comments` is 3 and the message says that what a write key enters needs a person's
     approval.
2. The API is asked for the schema, the table and the column; the administrator opens the column.
   - *Expected*: each has no description and no comment; the page shows the structure and "No description yet." and none of the
     three texts anywhere.
3. The administrator opens Suggestions narrowed to the new database.
   - *Expected*: "No suggestions match these filters.": the comments were left out and not queued, and the key has none waiting.

## Scenario: the lists of tables and columns say how many suggestions wait, can be narrowed to them, and lead to exactly those

1. A write key proposes the descriptions of the table `orders` and of its columns `total` and `status`, and a derived-from link from
   `total` to `order_items.unit_price`.
   - *Expected*: four suggestions are stored.
2. The administrator opens Tables, narrows it to the database and to "Waiting suggestions: Has some".
   - *Expected*: only `orders` is listed, with the badge "4 suggested" (the table's own and its columns', the link counted at the
     column it starts at); none of the suggested texts is anywhere on the page.
3. The administrator clicks the badge.
   - *Expected*: Suggestions opens narrowed to that table alone, with one group of four rows ("Select all 4 for orders").
4. The administrator opens Columns, narrowed the same way.
   - *Expected*: `total` says "2 suggested" (its description and the link that starts there), `status` "1 suggested" and `unit_price`
     "1 suggested" (the link ends there); a column nobody suggested anything about is not listed.
5. The badge of `unit_price` is clicked.
   - *Expected*: Suggestions shows the link, which is about `total` (one row in the group of `orders`).
6. A person approves the description of `status` through the API and the administrator opens Columns again.
   - *Expected*: `status` is no longer listed and `total` still says "2 suggested".

## Scenario: an agent suggests another owner for a table that has one, a person approves it, and another suggestion is approved with a different owner picked

1. The administrator gives the table `orders` an owner; a write key proposes through `annotate_assets` another owner for `orders`
   and an owner for `products`, which has none, and proposes one for a column.
   - *Expected*: two suggestions are stored (`mode: "suggested"`, `pending: 2`); the column is refused as an error (a column has no
     owner of its own) and nothing is stored for it.
2. Nothing looks confirmed: the administrator reads the table through the API and opens its page.
   - *Expected*: the table's owner is still the first one; the Suggestions card says "1 waiting for a decision" and "From <first> to
     <second>"; the Metadata card shows the first owner and not the second.
3. The administrator opens Suggestions narrowed to the database.
   - *Expected*: the row of `orders` says "From <first> to <second>", the row of `products` says "From none of its own to <second>".
4. The administrator approves the row of `orders` with its button.
   - *Expected*: the report says "1 suggestion approved."
5. On the row of `products` the administrator chooses "Edit and approve…" from the menu, picks a third owner in the "Owner" field and
   approves.
   - *Expected*: the approval answers `204` and the dialog closes.
6. The administrator opens both tables.
   - *Expected*: `orders` shows the second owner, has no Suggestions card and its history says "From a suggestion by <key>";
     `products` shows the third owner (API too) and its history says "The approver changed the suggestion before approving it.".

## Scenario: a rejected suggestion is reopened by a person and waits again, and an agent takes back one of its own

1. A write key proposes through `annotate_assets` a description for `products.name` and one for `products.price`.
   - *Expected*: two suggestions are stored (`mode: "suggested"`, `pending: 2`).
2. The administrator rejects the first through the API, with a reason, and the key sends the same words again.
   - *Expected*: the second send stores nothing and names `products.name` as refused.
3. The administrator opens Suggestions narrowed to the database, shows "Rejected", presses "Reopen" on the row and confirms
   "Reopen this suggestion?".
   - *Expected*: the dialog says that the rejection and its reason are not kept; the request answers `204`; "Suggestion reopened"
     is shown and the row leaves the list.
4. The administrator shows "Waiting for a decision".
   - *Expected*: both rows are there and the row of `products.name` says "Ready".
5. The key reads `list_suggestions` and sends the same words for `products.name` again.
   - *Expected*: the suggestion is `PENDING` under its old id; the send answers `alreadyWaiting: 1`.
6. The key calls `withdraw_suggestions` with the id of the suggestion for `products.price`, then again, and the administrator
   reloads the page.
   - *Expected*: `withdrawn: 1` and `pending: 1`; then `withdrawn: 0` with the id in `notWaiting`; the list has the row of
     `products.name` only.

## Scenario: a suggestion rejected again while its reopening is being confirmed stays rejected, with the newer reason

1. A write key proposes a description for `products.name` and the administrator rejects it through the API, with a reason.
   - *Expected*: one suggestion, rejected.
2. The administrator opens Suggestions narrowed to the database, shows "Rejected" and presses "Reopen" on the row.
   - *Expected*: the dialog "Reopen this suggestion?".
3. While it is open a colleague (through the API) reopens the suggestion and rejects it again, with another reason. The
   administrator confirms.
   - *Expected*: the request names the time of the rejection that was on the screen and answers `409`; the dialog says that
     somebody reopened it and rejected it again meanwhile, and "Reopen" is disabled.
4. The administrator presses "Cancel".
   - *Expected*: the row is still on the rejected list and shows the newer reason; the API says the same.

## Not covered here (and why)

- The progress of a run in batches, Stop, a failed batch, more than 2,000 found, a reason the server refuses and leaving the page
  during a run: they depend on timing and on thousands of rows, so the page tests (`SuggestionsDecideAll.test.tsx`) and the hook
  tests pin them against a scripted server; the journey keeps to what one person sees on the way from a count to a report.
- Link suggestions of a removal (`remove_link`), origin and origin-note suggestions and the rival of two keys with different texts:
  their rules are pinned by the server tests (`SuggestionApprovalTest`, `SuggestionLinkTest`); the browser journeys keep to what a
  reviewer does about descriptions, a classification and a link.
- An owner that is deleted while its suggestion waits, a trusted key that sets an owner at once, an owner suggestion to take the owner
  away, and one that conflicts with another key's: their rules are pinned by the server tests (`SuggestionOwnerTest`,
  `McpOwnerSuggestionTest`) and the dialog's refusal by `SuggestionApproveModal.test.tsx`.
- The page of the same suggestions in Polish: `i18n.spec.ts` owns the language switch and the unit tests pin key parity.
