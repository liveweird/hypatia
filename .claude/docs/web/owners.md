# The owner of an asset in the SPA

Part of the frontend guide, `web/CLAUDE.md`, which has the rules for every screen. The Owners page and its form are in
`administration.md`; what an owner is and when Toadie gives one is in `.claude/docs/catalog-model.md` "Owners".

## The owner in effect

`utils/ownerInEffect.ts` is the one place that picks it: `ownerInEffect(asset)` is `owner` (set by hand), else `toadieOwner.owner`, else
`inheritedOwner.owner`, and `inheritedInEffect(asset)` is `inheritedOwner` where that is the one that counts. Every screen that
works it out from an asset uses them; no screen reads `owner ?? inheritedOwner` itself. The graph and the lineage answers come with the
owner already worked out. What is about the hand-set owner alone reads `owner`: the editor and its draft, the bulk action, and what an
owner suggestion replaces.

In lists (`AssetsTable`, the page Toadie opens) the asset's own, by hand or from Toadie, is plain text and one from above is an outlined
badge that says where it is set.

## The asset page

`AssetOwnerView` (`components/AssetOwner.tsx`) shows the owner in effect with its contact and says where it comes from:

- set by hand: the name alone;
- given by Toadie to the asset itself: "From Toadie: team …", the team as a sentence holds it (`toadieTeamText`, `toadie.md`);
- from above: "Inherited from <kind>" with a link to the holder, or "From Toadie, inherited from <kind>" where `source` is `TOADIE`
  (the answer names no team there);
- set by hand while Toadie names **another** owner for the same asset: "Toadie says <name>." below it. The same owner on both sides says
  nothing more, and what Toadie says about an asset above is not compared.

The editor (`AssetOwnerSelect`) edits the hand-set owner only. Its description and placeholder name what counts once the field is
empty: Toadie's owner before the inherited one.

## Reading it again

The owner changes without a new revision when a reference, a tie or a reading of Toadie changes, so it is never kept beside the
revision. Adding or removing a reference and a change of an owner invalidate `["assets"]`, and so does a later reading
(`useFollowReading`, `toadie.md`).
