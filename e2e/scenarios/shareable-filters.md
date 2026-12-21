# Sending a filtered view

- **Spec**: [tests/shareable-filters.spec.ts](../tests/shareable-filters.spec.ts)
- **Actors**: the seed administrator, and a throwaway user in a second browser (its own storage)
- **Owns** (exclusive server-side state): one throwaway database (`e2e-shared-filters-…`) and one throwaway user, both
  removed in `finally`.

## Scenario: a filtered Columns view is copied, opened by another person after signing in, and their own filters are still theirs

1. The administrator opens Columns, narrows it to the journey's database and types a data type.
   - *Expected*: the list has the five numeric columns, and the address holds `databaseId` and `dataType`.
2. They press "Copy link".
   - *Expected*: "Link copied" is shown (in a polite live region); the clipboard holds the absolute address of this origin with those two parameters and the sort
     order (`sort=path`, said even though it is the default): no page number, no page size.
3. In a second browser, the throwaway user signs in, opens Columns, types another data type (`text`) so that it is remembered, and
   signs out.
4. They open the copied link while signed out.
   - *Expected*: the sign-in form shows; after signing in the address is the copied one, and the list is the five columns, the
     filter panel showing the link's database and data type.
   - *Expected*: what they remember (`text`) is untouched in their storage: opening a link overwrites nothing.
5. They go to Tables and back to Columns by the menu.
   - *Expected*: the address and the panel are their own filters again (`text`).

## Not covered here (and why)

- The unfiltered link (`filters=none`), a value that no longer applies and its note, back and forward, and the names of the
  suggestions' pins: Vitest (`SharedFilters.test.tsx`, `SuggestionsAddress.test.tsx`, `useViewFilters.test.tsx`). They need no server.
- The copy button when the browser refuses the clipboard: not reproducible in the browser the suite drives (the permission is
  granted); the manual field is a Vitest case.
