# Owners

- **Spec**: [tests/owners.spec.ts](../tests/owners.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the second journey
- **Owns** (exclusive server-side state): throwaway owners (key `e2e-own-…`) and the throwaway user; removed in `finally`.
  Owners made by other specs are only read.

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

## Not covered here (and why)

- Deleting an owner that assets have, and the count of those assets: nothing sets an owner on an asset through the API yet, so
  `OwnerCatalogTest` covers it by setting the owner in the database.
