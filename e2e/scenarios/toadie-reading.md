# What Hypatia reads of Toadie

- **Spec**: [tests/toadie-reading.spec.ts](../tests/toadie-reading.spec.ts)
- **Actors**: the seed administrator, and in the last journey a throwaway user who is no administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-toadie-read-…`, `-gone-…`, `-unknown-…`, `-long-…`)
  with a source schema of its own, entities of the stand-in Toadie whose identifiers start with a prefix of the journey's own, and in the
  last one a throwaway user; all removed in `finally`. The stack needs the overlay `e2e/compose.toadie.yaml`, and `global-setup.ts`
  connects the app to the stand-in through the API: locally the journeys skip themselves without it, or where the suite was not told
  which stack to use ([README](../README.md), "Toadie"), under `CI` they fail. Each journey
  also checks that Hypatia asked the stand-in for nothing it never may.

## Scenario: an entity found by searching is linked to a table, is followed through a rename in Toadie, and the page Toadie opens finds the table under the new identifier only

1. A team of the journey's own and a resource with a title that names it are added to Toadie. Once Hypatia has read them, the
   administrator opens a table.
   - *Expected*: the Toadie card says nothing is said yet, and "Toadie as of <time>".
2. They press **Add a reference**, type the title into **Find in Toadie** and pick the entity.
   - *Expected*: blueprint and identifier are filled in.
3. They press **Save**.
   - *Expected*: `201`; the link reads as the title, with "resource / <identifier>" below, and leads to
     `<address>/entities/resource/<identifier>`; the card says the team, by its title, is not tied to an owner, with a link to Owners.
4. The entity gets another identifier and title in Toadie, and a second team. The administrator presses **Read now** (again, if Hypatia says it is too soon).
   - *Expected*: the card on screen shows the new title, identifier and address, without the page being loaded again; it says the
     entity names several teams, so no owner follows, with no link to Owners; the History keeps the old identifier.
5. They open `/toadie/resource/<new identifier>`, then `/toadie/resource/<old identifier>`.
   - *Expected*: the first is headed by the new title and lists the table under "Same as"; the second says nothing is linked and "Not
     found in Toadie".

## Scenario: an entity deleted in Toadie reads as gone with no link, and one made again under its name is another, linked beside it

1. A table is said to be the same as a resource, which is then deleted in Toadie. Once Hypatia has read that, the administrator opens the
   table.
   - *Expected*: the card keeps the title, says "No longer in Toadie since <time>" and has no link into Toadie.
2. They open `/toadie/resource/<identifier>`.
   - *Expected*: headed by the title, "No longer in Toadie since <time>", the table still listed, and no **Open in Toadie**.
3. A resource with the same identifier and another title is added to Toadie. After Hypatia has read it they open the table again.
   - *Expected*: the reference reads as before: gone, under the old title, with no link.
4. They press **Add a reference**, search for the identifier, pick the one result and **Save**.
   - *Expected*: only the new entity is offered; `201`; two rows, the new one with its link and the old one gone, with menus whose names
     tell them apart.
5. They open `/toadie/resource/<identifier>`.
   - *Expected*: headed by the new title, one row, nothing said to be gone.

## Scenario: a name that Toadie does not have reads as not found, and resolves once an entity of that name appears there

1. The administrator opens a table, presses **Add a reference** and searches for an identifier Toadie does not have.
   - *Expected*: "No matching entity in Toadie".
2. They type the blueprint and identifier by hand and **Save**.
   - *Expected*: `201`; the link leads to `<address>/entities/resource/<identifier>`, and once Toadie has been read again, "Not found in Toadie" and why that may be.
3. An entity of that name, with a title, is added to Toadie. After Hypatia has read it the administrator reloads.
   - *Expected*: the link reads as the title and "Not found in Toadie" is gone.

## Scenario: an ordinary person sees how the reading of Toadie goes without its buttons, and a title of 200 characters wraps on a phone

1. A resource whose title is one word of 200 characters is linked to a table through the API. A person who is no administrator signs in and
   opens the table.
   - *Expected*: the card shows the title and "Toadie as of <time>", with no button about the reading; no axe violation.
2. At phone width (390 px) they look at the card.
   - *Expected*: neither the page nor the link goes past the screen; no axe violation.
3. They press **Add a reference**, search for the identifier and pick the entity.
   - *Expected*: the option and the dialog stay within the screen; no axe violation.
4. They open the page Toadie opens for the entity.
   - *Expected*: its heading, the title, wraps within the screen; the state of the reading has no button; no axe violation.

## Not covered here (and why)

- A Toadie that fails or goes back to an older state: [toadie-failing.md](toadie-failing.md), which runs after all other journeys.
- How a reading is done (pages, limits, claims), which entity a reference means, and the settings: the server tests (`ToadieRefreshTest`,
  `ToadieReferenceCopyTest`, `ToadieSettingsTest`). The same states and names in both languages: the web tests.
