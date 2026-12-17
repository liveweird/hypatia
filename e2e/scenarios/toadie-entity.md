# The page Toadie opens

- **Spec**: [tests/toadie-entity.spec.ts](../tests/toadie-entity.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database per journey (`e2e-entity-…`, `e2e-link-it-…`) with a source schema of
  its own, a throwaway owner in the first, and identifiers of entities of Toadie that carry the run's stamp. Nothing is sent to Toadie
  and no link into it is followed. The second journey needs the address of Toadie (`TOADIE_BROWSER_URL`; CI and a stack the suite
  starts itself set one): locally it skips itself without, under `CI` it fails.

`/toadie/{blueprint}/{identifier}` is a **public, stable address**: Toadie shows it on its own entity pages as a calculated property
(`<hypatia>/toadie/<blueprint>/` and the identifier percent-encoded as one path segment), so renaming it breaks every one of those pages.
This suite is the end-to-end guard on it.

## Scenario: an entity that tables are linked to opens a page that shows them in two groups, with their classifications and owners, and never redirects

1. A table is classified and owned through the API; it is said to be "the same as" `resource` / `<entity>` with a note, and its schema "used
   by" the same entity. The administrator opens `/toadie/RESOURCE/<ENTITY>`, the same entity in capitals.
   - *Expected*: the heading names the entity as written in the address; both keys compare without case, so the page finds it.
2. They read the **Same as** table.
   - *Expected*: one row, the table as a link to its page, its kind and place, its classification, its owner with the contact, the note and
     who said it. The address of the browser has not changed: a single match is shown, not redirected to.
3. They read the **Used by** table.
   - *Expected*: the schema, as a link to its page, with its kind.
4. They look for the way into and out of Toadie.
   - *Expected*: with the address of Toadie set, **Open in Toadie** links to `<address>/entities/RESOURCE/<ENTITY>` in a new tab
     (`rel="noopener noreferrer"`) and **Link it** is there; without it neither is.
5. They follow the table's link.
   - *Expected*: the table's own page.

## Scenario: an entity with nothing linked says so, and a table is linked to it from there

1. The administrator opens `/toadie/resource/<entity>` for an identifier nobody has linked.
   - *Expected*: the heading names the entity and the page says "Nothing is linked to resource / <entity> yet.", with no error alert.
2. They press **Link it**.
   - *Expected*: the dialog has the entity filled in and read-only, and **Save** is disabled until an asset is picked.
3. They search "customers", pick the table of the throwaway database, write a note and press **Save**.
   - *Expected*: `201` (`POST /api/v1/assets/{id}/toadie-references`), "Reference added".
4. They read the page.
   - *Expected*: the page has read again: a **Same as** table with the table and the note, and no empty state.
5. They open the table's own page.
   - *Expected*: its Toadie card links to the entity, "Same as", at `<address>/entities/resource/<entity>`.

## Scenario: an address of Toadie survives the sign-in round trip with its percent-encoding, and loads hard whatever the identifier holds

1. With no session, someone opens `/toadie/resource/team%2F<stamp>`, an identifier with a slash, as a link from Toadie would.
   - *Expected*: the sign-in page.
2. They sign in.
   - *Expected*: the browser is back at `/toadie/resource/team%2F<stamp>`, percent-encoding intact; the heading reads
     `resource / team/<stamp>`, one identifier decoded once (had the `%2F` been a separator the lookup would have asked for `team`), and
     the page says nothing is linked.
3. They load, hard, `/toadie/resource/v1.`, `/toadie/resource/a%2Bb%3Ac` and `/toadie/resource/it's`.
   - *Expected*: the server answers each with the app (`200`) and the page names the entity with its identifier as written: a trailing dot,
     a plus and a colon survive.
4. The lookup is asked for without a session.
   - *Expected*: `401`.

## Not covered here (and why)

- The rules of the lookup (both keys, paging, the order, REMOVED assets, 400s, 401, owners and classifications of every asset) are
  `ToadieMatchTest`; that the server answers such paths with the app, including `v1.`, `%2F` and `edit`: `SpaFallbackTest`.
- The page without the address of Toadie, a REMOVED asset's mark, the column that cannot be picked, and the refusals of the link:
  `ToadieEntity.test.tsx`. How the identifier is decoded once from the address: `toadieLinks.test.ts`.
- That the page passes axe and fits a phone: `accessibility.spec.ts` and `responsive-layout.spec.ts`.
