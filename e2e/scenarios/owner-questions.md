# Owners to decide

- **Spec**: [tests/owner-questions.spec.ts](../tests/owner-questions.spec.ts)
- **Actors**: the seed administrator
- **Needs**: the stand-in Toadie (`compose.toadie.yaml`); without it, the journey is skipped locally and fails under `CI`.
- **Owns** (exclusive server-side state): two throwaway owners (key `e2e-own-…`), one throwaway database (`e2e-ownerlist-…`) with a
  source schema of its own, and a team of the stand-in Toadie (identifier `e2e-tie-…`) with an entity of that team; removed in
  `finally`. The list is narrowed to that database, so that no question of another journey is on it.

## Scenario: two assets whose owners differ from Toadie's are listed, one is kept and one follows Toadie, and the kept one is found under Kept

1. The stand-in Toadie has a new team and an entity of that team, both read by Hypatia; one owner is tied to the team, a database
   is catalogued, its schema and one table are linked to the entity and both have another owner set by hand (all through the API).
   The administrator signs in, follows **Owners to decide** in the menu and narrows the list to the database.
   - *Expected*: the overview says how many assets wait for a decision on their owner, with the link **Decide on owners** to the whole
     list, and the menu entry has a number (its value is not judged: other journeys may have questions); then two rows, each with a link to its asset, the hand-set owner, the team's owner and "Team <title>".
2. They select all rows, press **Follow Toadie** and then **Cancel** in the dialog.
   - *Expected*: the dialog says that the owners set by hand on 2 assets are removed; nothing is sent. They clear the selection.
3. They select the schema and press **Keep the owners set by hand**.
   - *Expected*: `204`, "1 question answered"; one row is left and the keyboard is on it.
4. They select the table and press **Follow Toadie**.
   - *Expected*: no dialog for one; `204`; "Nothing to decide matches these filters".
5. They choose **Kept** and select the row.
   - *Expected*: the schema, with the hand-set owner and when it was kept; **Follow Toadie** is offered and **Keep the owners set
     by hand** is not.

## Not covered here (and why)

- A question whose owners have changed by the time it is answered, a run that fails or is left, the empty states and a server that
  does not read Toadie: the web tests (`OwnerQuestions.test.tsx`). Which pairs are a question and what becomes of a Keep: the server
  tests (`OwnerQuestionTest`). Keeping and following from the page of an asset: [owners.md](owners.md).
