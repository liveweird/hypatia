# The owner of an asset in the SPA

Part of the frontend guide, `web/CLAUDE.md`, which has the rules for every screen. The Owners page and its form are in
`administration.md`; what an owner is and when Toadie gives one is in `.claude/docs/catalog-model.md` "Owners".

## The owner in effect

`utils/ownerInEffect.ts` is the one place that picks it: `ownerInEffect(asset)` is `owner` (set by hand), else `toadieOwner.owner`, else
`inheritedOwner.owner`, and `inheritedInEffect(asset)` is `inheritedOwner` where that is the one that counts. Every screen that
works it out from an asset uses them; no screen reads `owner ?? inheritedOwner` itself. The graph and the lineage answers come with the
owner already worked out. What is about the hand-set owner alone reads `owner`: the editor and its draft, the bulk action, and what an
owner suggestion replaces. What is said before suggested owners are approved, and which owner of Toadie it is compared with when a
"Same as" reference is approved with one: `suggestions.md`.

In lists (`AssetsTable`, the page Toadie opens) the asset's own, by hand or from Toadie, is plain text and one from above is an outlined
badge that says where it is set.

## The asset page

`AssetOwnerView` (`components/AssetOwner.tsx`) shows the owner in effect with its contact and says where it comes from:

- set by hand: the name alone;
- given by Toadie to the asset itself: "From Toadie: team …", the team as a sentence holds it (`toadieTeamText`, `toadie.md`);
- from above: "Inherited from <kind>" with a link to the holder, or "From Toadie, inherited from <kind>" where `source` is `TOADIE`
  (the answer names no team there);
- set by hand while Toadie names **another** owner for the same asset: "Toadie says <name>." below it, and the question below that
  (next section). The same owner on both sides says nothing more, and what Toadie says about an asset above is not compared.

The database page shows the same view of its own asset, question included.

The editor (`AssetOwnerSelect`) edits the hand-set owner only. Its description and placeholder name what counts once the field is
empty: Toadie's owner before the inherited one.

## Which of the two counts

What the question is: `.claude/docs/catalog-model.md` "Owners to decide". `ownerQuestion` of the asset decides what is offered: while
`OPEN`, **Keep <name>** and **Follow Toadie**; once `KEPT`, who kept it and **Follow Toadie** alone; `null`, nothing.

`hooks/useOwnerAnswer.ts` sends an answer, with the pair of owners as the person saw it, for every screen that offers one.

- A success says so in a toast and calls `invalidateAfterAssetChange`: Follow changes the metadata, Keep only the history and the
  question.
- A `409` of type `OWNER_QUESTION_CHANGED` says that the question is no longer as shown and reads the same again. `ownerAnswerError`
  gives the words of any failure.
- The key of the list of questions starts with `OWNER_QUESTIONS_KEY`, which is under `assets`: whatever reads the assets again
  reads the questions too.

The hook is held by what outlives the owner's view (the Metadata card, `DatabaseOwner` on the database page) and handed to
`AssetOwnerView`. While an answer is under way both buttons are off, and so is the card's **Edit**: the answer may move the revision
that a draft would be saved with. What an answer takes away gives the keyboard to the owner's
group, a button that stays gets it back after a failure, and the failure is said below the owner even when nothing is left to ask.
The history reads `OWNER_KEPT`, and a `METADATA_CHANGED` with `followedToadie`, each as one sentence.

## Reading it again

The owner changes without a new revision when a reference, a tie or a reading of Toadie changes, so it is never kept beside the
revision. Adding or removing a reference and a change of an owner invalidate `["assets"]`, and so does a later reading
(`useFollowReading`, `toadie.md`).

## The page Owners to decide

`pages/OwnerQuestions.tsx` at `/owner-questions` lists the assets with a question (`GET /api/v1/owner-questions`, no sort): each with its
kind and path, the owner set by hand, the one Toadie names with its team and, under `state=KEPT`, who kept it and when. Anybody signed in
answers. `state` (To decide by default, Kept) and `databaseId` are filters in the address. The menu and the palette offer the page only
where Toadie is read (`useToadieRead`, `NavLeaf.toadieOnly`); opened by its address elsewhere it says that Toadie is not read.

How many wait is `hooks/useOpenOwnerQuestionCount.ts` (`GET /api/v1/owner-questions?state=OPEN&pageSize=1`, `total`), asked only where
Toadie is read: elsewhere nothing is sent. It is refetched every 60 s, never in a hidden tab, and whenever the assets are read again (its
key starts with `OWNER_QUESTIONS_KEY`, with a word where the list's key has its filters). The menu shows it beside Owners to decide
(`NavLeaf.badge`) and the overview in a note of its own under the one of the suggestions (`Home.tsx`), above zero only; a failed count
shows nothing. The note's link is the address `/owner-questions?filters=none` (`utils/viewLinks.ts` `openOwnerQuestionsLink`): it opens
those to decide and leaves what the person remembers for the list as it is.

It is built as the list of results to check (`results-to-check.md` "Several rows at once"), with these differences:

- A row is answered only from the bar over the list (`components/OwnerQuestionsBulkBar.tsx`), for the rows chosen on the screen: **Keep
  the owners set by hand** (not offered under Kept) or **Follow Toadie**, one request for each row with the pair of owners the row shows.
  A row's key holds that pair, so a row whose owners change is no longer chosen.
- **Follow Toadie asks first where more than one row is chosen**, with their number, because it takes away owners that people set.
- A `409` of type `OWNER_QUESTION_CHANGED` or a `404` is counted and passed over; any other failure ends the run. A run
  (`hooks/useOwnerQuestionsBulk.ts`) is a mutation that goes on when the page is left and stops when the person signs out. What it
  passed over and why it ended early is said above the list, until dismissed or until the next run starts. The toast counts what was
  answered. At the end `invalidateAfterAssetChange` reads the list (its key starts with `OWNER_QUESTIONS_KEY`), the assets and their
  history again.

Shared with the results: the choosing of rows (`useResultsSelection`), the keyboard as rows leave (`hooks/useRowFocus.ts`) and the
database filter (`hooks/useDatabaseFilter.ts`). Tests: `OwnerQuestions.test.tsx`; e2e `owner-questions.spec.ts`.
