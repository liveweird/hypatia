# A Toadie that fails

- **Spec**: [tests/toadie-failing.spec.ts](../tests/toadie-failing.spec.ts)
- **Actors**: the seed administrator, and in the second journey a throwaway user who is no administrator
- **Owns** (exclusive server-side state): **the one reading of Toadie**, which is everybody's, so the file is the Playwright project
  `toadie-failing`: it runs after all other journeys, one test at a time. Also one throwaway database per journey (`e2e-toadie-fail-…`,
  `-held-…`), entities of the stand-in under a prefix of the journey's own and a throwaway user. In `finally` the stand-in answers again,
  a held reading is accepted, and all of it is removed. The stack needs the overlay `e2e/compose.toadie.yaml`, as in
  [toadie-reading.md](toadie-reading.md).

## Scenario: a refused key and then a Toadie that is away are said in words while the last good names stay, and the reading recovers

1. A table is said to be the same as a resource that Hypatia has read. The administrator opens the table.
   - *Expected*: the link under the resource's title.
2. Toadie starts refusing Hypatia's key; after the next reading they reload.
   - *Expected*: "The last attempt to read Toadie failed. Toadie refused Hypatia's key. …", "Hypatia still shows the last good reading.",
     "Toadie as of <time>", and the link as before.
3. Toadie goes away, and the resource gets another title there; after the next reading they reload.
   - *Expected*: "Toadie could not be reached. …", and still the old title.
4. Toadie is back. They press **Read now**.
   - *Expected*: the card on screen shows the new title, and the failure is gone.

## Scenario: an older Toadie is held back until an administrator accepts it, and an ordinary person sees the hold without the button

1. A table is said to be the same as two resources. Toadie then goes back to an older state, as a restore from a backup leaves it: a lower
   revision, one resource with another title, the other not there. A person who is no administrator opens the table.
   - *Expected*: "Hypatia keeps its last copy of Toadie" with why, no button about the reading, and both resources as before.
2. The administrator opens the table.
   - *Expected*: the same, with **Accept Toadie's data** in the place of **Read now**.
3. They press it and **Cancel**.
   - *Expected*: the dialog says what happens to references it cannot find; nothing changes.
4. They press it and **Accept** (again, if Hypatia says it is too soon).
   - *Expected*: the first reference reads by the older title; the second, found by no name, reads "No longer in Toadie" with no link; the
     hold is gone and **Read now** is back.

## Not covered here (and why)

- The other reasons a reading fails, a hold because the address names another Toadie, what a `409` and a `429` say in the dialog:
  `ToadieRefreshTest`, `ToadieRoutesTest` and `ToadieReadingStatus.test.tsx`.
