# Classifications

- **Spec**: [tests/classifications.spec.ts](../tests/classifications.spec.ts)
- **Actors**: the seed administrator; one throwaway regular user in the second journey
- **Owns** (exclusive server-side state): one throwaway classification (key `e2e-cls-…`), one throwaway database per
  journey (`e2e-classes-…`, `e2e-classuser-…`) and the throwaway user; removed in `finally`. The seeded
  classifications are read only.

## Scenario: an administrator creates a classification, applies it, and can delete it only once nothing carries it

1. The administrator opens **Classifications** and **New classification**, types an invalid key.
   - *Expected*: the form says what a key looks like and **Create** is disabled. The seeded classifications are listed
     under their categories.
2. They enter a valid key, a name, the category **Regulation**, a description and a colour and press **Create**.
   - *Expected*: `201`, "Classification added"; the row is under Regulation and says "0 assets".
3. They create another with the same key.
   - *Expected*: "Another classification already uses this key."
4. The classification is applied to a column; the administrator reloads the list.
   - *Expected*: "1 asset". Deleting it shows "Assets still carry this classification, so it cannot be deleted."
5. They rename it.
   - *Expected*: "Classification saved"; the column's page shows the new name.
6. The classification is taken off the column and they delete it again.
   - *Expected*: `204`, "Classification deleted" and the row is gone.

## Scenario: a regular user can apply a classification but neither sees nor changes the list

1. A regular user signs in.
   - *Expected*: there is no **Classifications** navigation item; `/classifications` redirects to the Overview; creating
     a classification over the API is `403`.
2. The user opens a column, presses **Edit**, adds "Internal" and saves.
   - *Expected*: `204`; the card shows the badge.
