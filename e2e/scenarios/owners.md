# Owners

- **Spec**: [tests/owners.spec.ts](../tests/owners.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the second journey
- **Owns** (exclusive server-side state): throwaway owners (key `e2e-own-…`), the throwaway user, and in the third journey one
  throwaway database (`e2e-owned-…`) with a source schema of its own; removed in `finally`. Owners made by other specs are
  only read.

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

## Not covered here (and why)

- The count of assets and the refusal to delete are also covered in `OwnerCatalogTest` and `AssetOwnerTest`, which can set
  an owner at once and race its deletion; the journey above is the one a person walks.
- An owner on a database, and the page of a column, which has none of its own: the web tests (`AssetPage.test.tsx`).
