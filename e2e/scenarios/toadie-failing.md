# A Toadie that fails, and its connection

- **Spec**: [tests/toadie-failing.spec.ts](../tests/toadie-failing.spec.ts)
- **Actors**: the seed administrator, and in the second and third journeys a throwaway user who is no administrator
- **Owns** (exclusive server-side state): **the one connection to Toadie and the one reading of it**, which are everybody's, so the file
  is the Playwright project `toadie-failing`: it runs after the `chromium` project, one test at a time. Also one throwaway database per
  journey (`e2e-toadie-fail-…`, `-held-…`, `-connection-…`, `-users-…`), entities of the stand-in under a prefix of the journey's own and
  a throwaway user. In `finally` the stand-in answers again, the connection is saved as it was found, a held reading is accepted, and all
  of it is removed. The stack needs the overlay `e2e/compose.toadie.yaml`, as in [toadie-reading.md](toadie-reading.md).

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

## Scenario: an administrator edits the connection to Toadie in the app, where a wrong key fails its test, another address asks for the key and switching reading off and on acts at once, while an ordinary person is refused

1. A table is said to be the same as a resource that Hypatia has read. A person who is no administrator asks the API for the
   connection, to set it and to try one.
   - *Expected*: `403` for each of the three.
2. The administrator opens the table.
   - *Expected*: the link under the resource's title.
3. They open **Integration clients** and, on the card **Reading Toadie**, press **Edit connection**.
   - *Expected*: the card says "Toadie as of <time>"; the dialog "Connection to Toadie" shows the server address, the address for links,
     how often it reads and **Read Toadie** switched on, with **API key** empty.
4. They press **Test connection**.
   - *Expected*: "The connection works": the stored key was tried.
5. They type a wrong key and test, then the right key and test.
   - *Expected*: "The connection does not work" with "Toadie refused Hypatia's key.", then "The connection works".
6. They clear the key and change the server address.
   - *Expected*: the dialog says the server address changed and the key has to be entered again; **Save** and **Test connection** are
     disabled. Through the API the same change and the same test without a key are `400` naming `apiKey`, and nothing is saved.
7. They switch **Read Toadie** off and **Save**, then open the table.
   - *Expected*: the card says "Reading Toadie is switched off."; on the table the link goes by the blueprint and identifier, the title
     is nowhere and nothing is said about a reading.
8. They switch it on again, without typing the key, and **Save**, then open the table.
   - *Expected*: the state of the reading is back on the card, and the link reads as the title again.
9. The answers the API gave on the way are searched for both keys.
   - *Expected*: neither is in any of them.

## Scenario: a linked database shows who uses it with their team, taking the relation out of the connection removes them without a new reading, and putting it back brings them back

1. Toadie has a team, a resource and a service of that team that uses the resource, and Hypatia has read them. A database is said to be
   the same as the resource. The administrator opens the database's page, on a desktop window and then 390 px wide.
   - *Expected*: "Uses it, according to Toadie:" with the service's title as a link into Toadie in a new tab, its blueprint and identifier
     below, its team and "(uses)"; no WCAG A/AA violation, and nothing wider than the phone.
2. They open **Edit connection**, take `uses` out of **Relations that mean use** and **Save**, then open the database's page.
   - *Expected*: "Toadie names nobody who uses it.", no list, and no entity of Toadie was read again (the stand-in's count).
3. They open **Edit connection**, pick `uses` from the names offered and **Save**, then open the database's page.
   - *Expected*: the service is listed again, with its team.

## Not covered here (and why)

- A list long enough to fold, "and N more in Toadie", who sees "nobody" and who sees nothing: `ToadieUsers.test.tsx` and the server
  tests.
- The other reasons a reading fails, a hold because the address names another Toadie, what a `409` and a `429` say in the dialog:
  `ToadieRefreshTest`, `ToadieRoutesTest` and `ToadieReadingStatus.test.tsx`.
- The first connection (**Connect Toadie**, the stack being connected before the journeys start), an unreadable key, a save over somebody
  else's and the sealing of the key: `ToadieConnectionTest` and `ToadieConnectionCard.test.tsx`.
