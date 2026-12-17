# The asset page: metadata, links, history and edit conflicts

- **Spec**: [tests/asset-page.spec.ts](../tests/asset-page.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the conflict journey
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-asset-…`, `e2e-links-…`,
  `e2e-conflict-…`, `e2e-unsaved-…`) with a source schema of its own, and the throwaway user; all removed in `finally`.

## Scenario: a column's description, origin and classifications are edited on its page and it shows what it inherits

1. A table is classified "Confidential" through the API; the administrator opens one of its columns.
   - *Expected*: the page shows the breadcrumb, the data type, no description yet, the comment held in the database,
     "Not set" for the origin, and "Confidential" as an outlined badge with the tooltip "Inherited from a level above"
     (shown on hover, and the badge's accessible description, so the keyboard and a screen reader reach it too).
2. They press **Edit**, write a description, add "GDPR: personal data", choose the origin Manual input with a note and
   **Save**.
   - *Expected*: `204`, a "Metadata saved" toast; the card shows the description, the origin with its note, the new
     badge filled and the inherited one still outlined, and who edited it last.
3. They read the History card and reload.
   - *Expected*: the history has a "Metadata changed" entry naming the fields, the origin change and the person; the
     page shows the same facts after the reload.

## Scenario: a lineage link and a duplicate link are added to columns and appear on both of them, with who made them

1. The administrator opens a column of a table and presses **Add a link**, picks "Derives from", finds another column,
   chooses "Aggregated" and a note, and saves.
   - *Expected*: `201`, "Link added"; the Relationships card shows the group, the other column, "Entered by a person",
     the transformation and the note.
2. They follow the link to the other column.
   - *Expected*: it lists the first under "Feeds", next to the column of a view that the import found to be computed from
     it, which is marked "From the database".
3. They open a column that has a same-named, same-typed twin in another table and press the "Mark as duplicate"
   button of the candidate in **Possible duplicates**.
   - *Expected*: `201`, "Marked as duplicates"; the hint card disappears; the Relationships card shows the Duplicates
     group; the History says "Link added (duplicates)" with the person, on both columns.
4. They remove the duplicate link from the twin's page, and the journey tries to delete a foreign-key link.
   - *Expected*: "Link removed" and the candidate is offered again; the link read from the database is refused (`409`).

## Scenario: two people editing the same description: the second is told, sees the first one's text and saves on top of it

1. The administrator opens a column, presses **Edit** and types a description. Meanwhile another user saves a
   different description for the same column.
2. The administrator presses **Save**.
   - *Expected*: `409`; "The metadata was not saved" explains that somebody saved first.
3. They press **Load the latest version**.
   - *Expected*: "Latest version loaded" shows "Their description" with the other person's text; the typed text is still
     in the form.
4. They press **Save** again.
   - *Expected*: `204`, the card shows the administrator's text and the History names both people.

## Scenario: a description that was not saved is asked about before a link or a menu entry loses it

1. The administrator opens a column, presses **Edit** and types a description. Then they follow the table in the
   breadcrumb, and after that a menu entry.
   - *Expected*: each time "Discard changes?" opens and the page stays; **Keep editing** leaves the typed text as it was.
2. They follow the menu entry again and press **Discard**.
   - *Expected*: the list opens.
3. They press **Edit** once more, type nothing and follow the menu entry.
   - *Expected*: the list opens without a question.
