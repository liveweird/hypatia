# Owners

- **Spec**: [tests/owners.spec.ts](../tests/owners.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the second journey
- **Needs**: the fifth, sixth and seventh journeys need the stand-in Toadie (`compose.toadie.yaml`); without it, they are skipped locally
  and fail under `CI`.
- **Owns** (exclusive server-side state): throwaway owners (key `e2e-own-…`), the throwaway user, in the third, fourth, sixth and
  seventh journeys one throwaway database each (`e2e-owned-…`, `e2e-ownerfind-…`, `e2e-ownerteam-…`, `e2e-ownerask-…`) with a
  source schema of its own, and in the fifth, sixth and seventh a team of the stand-in Toadie (identifier `e2e-tie-…`), in the
  sixth and seventh with an entity of that team; removed in `finally`. Owners made by other specs are only read.

## Scenario: an administrator adds an owner, edits it and deletes it

1. The administrator opens **Owners** and **New owner**, types an invalid key.
   - *Expected*: the form says what a key looks like and **Create** is disabled.
2. They enter a valid key, a name, a contact and a description and press **Create**.
   - *Expected*: `201`, "Owner added"; the row shows the name, key, contact and description and says "0 assets".
3. They create another with the same key.
   - *Expected*: "Another owner already has this key or name, or the list is full."
4. They rename the owner and clear its contact.
   - *Expected*: "Owner saved"; the row shows the new name and no longer the contact.
5. They delete it.
   - *Expected*: `204`, "Owner deleted" and the row is gone.

## Scenario: a regular user reads the owners over the API but neither sees nor changes the list

1. A regular user signs in.
   - *Expected*: there is no **Owners** navigation item; `/owners` redirects to the Overview.
2. The user reads an owner over the API and tries to add one and to delete one.
   - *Expected*: reading is `200`; adding and deleting are `403`.

## Scenario: an owner set on a schema shows on its table as inherited, the table gets its own, clearing goes back, and an owner in use is not deleted

1. Two owners exist and a database is catalogued. The administrator opens its schema, which says "No owner", presses
   **Edit**, picks the first owner and presses **Save**.
   - *Expected*: `204`; the Metadata card shows the owner.
2. They open a table of that schema.
   - *Expected*: the card shows the same owner and "Inherited from schema" with a link to the schema's page.
3. They press **Edit**: the owner list says what it falls back to. They pick the second owner and **Save**.
   - *Expected*: `204`; the card shows only the second owner, no "Inherited from"; the History says "Owner: <key>".
4. They open **Owners** and try to delete the second owner.
   - *Expected*: its row says "1 asset"; the answer is `409` and the dialog says that assets still have this owner.
5. They open the table again, press **Edit**, clear the owner and **Save**.
   - *Expected*: `204`; the card shows the first owner as inherited from the schema again, and not the second.

## Scenario: tables are found by the owner they inherit or by having none, owners are set on several at once, and a query finds tables nobody answers for

1. Two owners exist and a database is catalogued; nobody is the owner of anything yet. The administrator opens **Tables**,
   narrows them to the database and picks **Without an owner** in the **Owner** filter.
   - *Expected*: all 6 tables are listed.
2. They open **Query**, open the **Language reference** and use the example "Tables nobody answers for", then run it narrowed
   to the database.
   - *Expected*: the example loads into the editor (`t.owner IS NULL`); the answer is the same 6 tables.
3. The first owner is set on the schema (through the API), and the administrator opens **Tables** again.
   - *Expected*: the filters are as they were, the **Owner** field still says "Without an owner" and the list says that no
     table matches. Picking the schema's owner lists all 6, each showing it outlined as "Inherited from schema".
4. They select two tables, press **Set the owner**, pick the second owner and **Apply**.
   - *Expected*: `200`, "Assets updated", the selection is gone; the schema's owner now finds 4 tables, the second owner the
     2, and those show it as plain text, not as inherited.
5. They select one of the two, press **Set the owner** and pick **No owner of its own**.
   - *Expected*: the second owner finds 1 table, and the schema's owner 5 again.
6. They open **Columns**, narrow to the database and select a column.
   - *Expected*: **Set origin** is offered and **Set the owner** is not: a column has no owner of its own.
7. They run the query of step 2 again.
   - *Expected*: "No asset matches this query."

## Scenario: an administrator ties an owner to a team of Toadie, the owner's name follows the team, and it is deleted only once untied

1. The stand-in Toadie has a new team that Hypatia has read, and an owner exists. The administrator opens **Owners**, edits
   the owner, types the team's identifier in **Team in Toadie**, picks it and presses **Save**.
   - *Expected*: `204` for the tie, "Owner saved"; the row shows the team's identifier and the owner is now named by the
     team's title.
2. The team is renamed in Toadie.
   - *Expected*: after Hypatia's next reading the owner has the new name.
3. They try to delete the owner.
   - *Expected*: `409`; the dialog says "Tied to a team in Toadie; untie it first".
4. They edit the owner again.
   - *Expected*: the name cannot be typed in, and the field says that it cannot be changed while the owner is tied to a team.
5. They clear the team and press **Save**, then delete the owner.
   - *Expected*: `204` for the untie; the row keeps the name and no longer shows the team. The delete is `204` and the row
     is gone.

## Scenario: an entity of Toadie whose team is tied to an owner gives that owner to the schema linked to it and to its table, and the list finds the table by it

1. The stand-in Toadie has a new team and an entity of that team, both read by Hypatia; an owner is tied to the team through the
   API and takes its title as its name; a database is catalogued. The administrator opens its schema.
   - *Expected*: the Metadata card says "No owner".
2. On the Toadie card they press **Add a reference**, find the entity and press **Save**.
   - *Expected*: `201`; without a reload the Metadata card shows the owner and "From Toadie: team <title>".
3. They open a table of that schema.
   - *Expected*: the same owner, "From Toadie, inherited from schema" and a link to the schema's page.
4. They open **Tables**, narrow to the database and pick the owner in the **Owner** filter.
   - *Expected*: all 6 tables are listed, `customers` showing the owner outlined.

## Scenario: where the owner set by hand differs from Toadie's, a person keeps it, later follows Toadie, and the history says both

1. The stand-in Toadie has a new team and an entity of that team, both read by Hypatia; one owner is tied to the team, a
   database is catalogued, its schema is linked to the entity and has another owner set by hand (all through the API). The
   administrator opens the schema.
   - *Expected*: the Metadata card shows the hand-set owner, "Toadie says <team>.", **Keep <owner>** and **Follow Toadie**.
2. They press **Keep <owner>**.
   - *Expected*: `204`, "Owner kept"; the card says "Kept by <name>. Asked again when either owner changes.", **Follow Toadie**
     is the only button, and the keyboard is on the owner.
3. They press **Follow Toadie**.
   - *Expected*: `204`; the card shows the team's owner and "From Toadie: team <title>", with nothing left to answer.
4. They read the History.
   - *Expected*: "Owner kept: <key>, although Toadie says <key>" and "Owner <key> removed: Toadie decides (<key>)".

## Not covered here (and why)

- A question whose owners are others by the time it is answered, and any other failure of an answer: the web tests
  (`AssetPage.test.tsx`). Which pairs are a question and what becomes of a Keep: the server tests (`OwnerQuestionTest`).

- An owner that Toadie gives beside one set by hand, the form's words once the hand-set one is cleared, a reference removed and a
  later reading: the web tests (`AssetPage.test.tsx`). Which entities and teams give an owner at all: the server tests
  (`ToadieOwnerTest`, `AssetOwnerTest`, `OwnerFindingTest`).

- A name that cannot be taken, a team that is gone, a server that does not read Toadie, the refusals of a tie and a save of
  which only one of the two requests succeeds: the web tests (`Owners.test.tsx`), and on the server `OwnerTeamTieTest`.

- The count of assets and the refusal to delete are also covered in `OwnerCatalogTest` and `AssetOwnerTest`, which can set
  an owner at once and race its deletion; the journey above is the one a person walks.
- An owner on a database, and the page of a column, which has none of its own: the web tests (`AssetPage.test.tsx`).
- That the nearest owner replaces the ones above (a schema's owner does not match a table that has another one), at every level,
  and that the list, the graph and the query language agree: `OwnerFindingTest`. The graph's filter and node panel: `Graph.test.tsx`.
