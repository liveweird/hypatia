# References to Toadie

- **Spec**: [tests/toadie-references.spec.ts](../tests/toadie-references.spec.ts)
- **Actors**: the seed administrator
- **Owns** (exclusive server-side state): one throwaway database (`e2e-toadie-…`) with a source schema of its own, removed in
  `finally`. The stack must give an address for links into Toadie (`TOADIE_BROWSER_URL`; `e2e.yml` and `global-setup.ts` set one
  that does not exist): locally the journey skips itself without one, under `CI` it fails. No link is ever followed and nothing is sent to Toadie.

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
   - *Expected*: `204`, "Reference removed"; the link is gone and the History says "Toadie reference removed: the same as resource / customers-db".

## Not covered here (and why)

- The rules of the server (the limit of 50 and its race, the case of a blueprint, a column, a removed asset, a deleted database, locks
  and audit): `ToadieReferenceTest`. The two address forms and their encoding, and a pasted link that does not parse: `toadieLinks.test.ts`
  and `AssetToadieCard.test.tsx`.
- That the card is absent where no address is set: `AssetToadieCard.test.tsx` and `AssetPage.test.tsx`; the e2e stack always has one.
