# Duplicate candidates

- **Spec**: [tests/duplicates.spec.ts](../tests/duplicates.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database (`e2e-dups-…`) whose source schema holds columns with
  names unique to the run, removed in `finally`.

## Scenario: candidate groups of same-named columns are confirmed as duplicates and leave the list

1. The administrator opens **Duplicates** and filters by the run's unique name.
   - *Expected*: a group of two columns with the same name and type, listing both paths (a same-named column of another
     type is not in it), and a group of three.
2. In the group of three they tick one column, then a second, then try a third.
   - *Expected*: **Mark chosen as duplicates** stays disabled until two are ticked; the text says two are chosen; the
     third checkbox is disabled.
3. They press **Mark as duplicates** on the pair.
   - *Expected*: `201`, "Marked as duplicates", and the pair's group leaves the list.
4. They press **Mark chosen as duplicates** on the group of three.
   - *Expected*: `201`; the group stays because one column is still open. That one is listed first, the other two say
     "Linked".
5. They mark the open column together with one of the others.
   - *Expected*: `201`; the group leaves and the list says "No candidates match these filters." (the name filter is still set)
6. They reload and open both columns of the pair.
   - *Expected*: still no candidates; each page shows a Duplicates link entered by a person.
