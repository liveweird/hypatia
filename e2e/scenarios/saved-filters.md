# Filters kept under a name

- **Spec**: [tests/saved-filters.spec.ts](../tests/saved-filters.spec.ts)
- **Actors**: throwaway people who are no administrators, one after the other in the same browser
- **Owns** (exclusive server-side state): per test one throwaway database (`e2e-saved-filters-…`) and its people, removed in
  `finally`. What they saved leaves every list with their accounts.

## Scenario: filters saved under a name are opened again, shared read-only, and leave what a person remembers alone

1. Ann narrows Columns to the journey's database and a data type, opens the menu beside "Saved filters" and saves them as new, all
   from the keyboard.
   - *Expected*: `201`; the picker shows the name, nothing is "Modified", and the focus is on the button of the menu.
2. They change the data type.
   - *Expected*: "Modified" shows; "Save changes" is a `204` and takes it away.
3. They clear the filters, load the page anew and pick the saved filters.
   - *Expected*: both filters are back, and the address says nothing of what was picked.
4. They save a second one, which stays private, and share the first ("Rename or share", "Everyone").
5. Bob signs in, in the same browser, and types a data type of their own on Columns.
   - *Expected*: the picker offers Ann's shared one and not the private one. Opening it shows Ann's filters and who saved them, and
     the menu has "Save as new" alone.
   - *Expected*: what Bob remembers is untouched in the storage, and Columns opened from the menu of the app shows it again.
6. Over the API as Bob.
   - *Expected*: changing or deleting the shared one is a `403`; reading, changing or deleting the private one is a `404`.
7. The page is 390 pixels wide.
   - *Expected*: the picker and its menu are on screen, and the document does not scroll sideways.

## Scenario: a saved filter that names a database that is gone opens without it

1. Filters with a database and a data type are saved, and the database is deleted from the catalog.
2. Their maker opens them.
   - *Expected*: one quiet note says that a part was left out; the data type applies, no database is chosen, and "Modified" shows.
3. They delete them.
   - *Expected*: `204`; the picker is empty, and the filters on screen stay.

## Not covered here (and why)

- The limit of 50, equal names, damaged rows and a deleted account: server tests (`SavedFilterTest`, `DamagedRowTest`).
- Parameters that somebody hostile stored (the pins of Suggestions, unknown names), and Graph, Lineage and Suggestions: Vitest
  (`savedFilterParams.test.ts`, `SavedFilters.test.tsx` and the tests of the pages). They need no server.
