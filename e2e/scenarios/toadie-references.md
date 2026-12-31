# References to Toadie

- **Spec**: [tests/toadie-references.spec.ts](../tests/toadie-references.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): throwaway databases (`e2e-toadie-…`, and for the filter `e2e-toadie-linked-…` and `e2e-toadie-alone-…`), each with a source schema of its own, removed in
  `finally`. The stack must have an address for links into Toadie, which `global-setup.ts` sets through the API where the stack has
  none (a host that does not exist): locally the journey skips itself without one, under `CI` it fails. No link is ever followed. What
  Hypatia reads of Toadie (titles, states) is [toadie-reading.md](toadie-reading.md).

## Scenario: a table is said to be the same as an entity of Toadie and used by another, the links open Toadie in a new tab, the schema's reference shows below, and removing asks first

1. The administrator opens a table. Then a reference "same as `resource` / `shop-db`" is put on its schema through the API and the
   page is reloaded.
   - *Expected*: first the **Toadie** card says nothing is said about Toadie yet; then it shows the schema's reference as a link
     to `<address>/entities/resource/shop-db`, with "Said on" and a link to the schema's page, and no menu to change it here.
2. They press **Add a reference** and paste a link of another site.
   - *Expected*: the field says the address does not lie under the stack's address and **Save** is disabled.
3. They paste `<address>/entities/resource/customers-db`, add a note and **Save**.
   - *Expected*: the blueprint and the identifier are filled in first; `201`, "Reference added"; the card lists the entity under
     "Same as" with the note and who said it, as a link to `<address>/entities/resource/customers-db` that opens in a new tab
     (`target="_blank"`, `rel="noopener noreferrer"`).
4. They add another, "Used by this entity", with the blueprint `service` and the identifier `it's+1`.
   - *Expected*: `201`; the card has the groups "Same as" and "Used by"; the link is `<address>/entities/service/it%27s%2B1`.
5. They add `SERVICE` / `IT'S+1` as "used by" (the same entity in other letters: Toadie compares without case).
   - *Expected*: `409`; the dialog says the asset already says this.
6. They open a column of the table.
   - *Expected*: the card shows the table's and the schema's references, and offers no **Add a reference**.
7. They open the table again and read the History.
   - *Expected*: "Toadie reference added: used by service / it's+1" and "Toadie reference added: the same as resource / customers-db".
8. They open the menu of the first reference, choose **Delete**, and cancel.
   - *Expected*: the dialog says the asset will no longer be said to be the same as the entity; the reference is still there.
9. They delete it again and confirm.
   - *Expected*: `204`, "Reference removed"; the link is gone and the History says "Toadie reference removed: the same as resource / customers-db", with the note that went with it.

## Scenario: tables are filtered by what is said about Toadie, a reference on a schema counts for its tables, and the choice is in the address

1. Two databases are catalogued. Through the API a reference "used by `service` / `billing`" is put on the schema of the first; nothing is
   said about the second. The administrator opens Tables and narrows it to the first database.
   - *Expected*: its six tables, and the **Linked to Toadie** select is in the filters (the stack has an address for Toadie).
2. They choose "Used by something".
   - *Expected*: the address holds `toadieReference=USED_BY`; all six tables stay, the schema's reference counting for each.
3. They choose "Same as something".
   - *Expected*: `toadieReference=SAME` is in the address and no table is shown: nothing says it.
4. They choose "Not linked", then switch the database to the second.
   - *Expected*: `toadieReference=NONE`; none of the first database's tables show, and all six of the second do.
5. They reload.
   - *Expected*: the select still says "Not linked" and the list is the same: the address is the view.

## Not covered here (and why)

- The rules of the server (the limit of 50 and its race, the case of a blueprint, a column, a removed asset, a deleted database, locks
  and audit): `ToadieReferenceTest`. The two address forms and their encoding, and a pasted link that does not parse: `toadieLinks.test.ts`
  and `AssetToadieCard.test.tsx`.
- That the card is absent where no address is set: `AssetToadieCard.test.tsx` and `AssetPage.test.tsx`; the e2e stack always has one.
