import { DECISION_LIMIT, decidingText, SUGGESTION_KINDS, type Suggestion, type SuggestionKind } from "../api/suggestions";
import { isReady, ownerRisks, type OwnerDiffering, type OwnerTogether } from "./suggestionRules";
import { isCut } from "./visibleText";

/** The rows in groups of at most `size` (a decision takes `DECISION_LIMIT`), in their order. */
export function batchesOf<T>(items: ReadonlyArray<T>, size = DECISION_LIMIT): T[][] {
  const out: T[][] = [];
  for (let at = 0; at < items.length; at += size) out.push(items.slice(at, at + size));
  return out;
}

/** What a run would do with the rows it loaded, for the dialog that asks before anything is decided. */
export type RunSummary = {
  /** How many of each kind, only the kinds that are there, in the order of the filter. */
  byKind: Array<[SuggestionKind, number]>;
  /** What an approval would send, and what it would leave waiting because it needs a closer look. */
  ready: number;
  needsLook: number;
  /** Of the ones an approval would send: how many have a long text that was shown cut and that nobody opened in full. */
  unread: number;
  /** Of the same: those that can change who owns something, the assets whose rows together may, and those that set an owner other than the one Toadie will name (`ownerRisks`). */
  ownerChanging: Suggestion[];
  ownerTogether: OwnerTogether[];
  ownerDiffering: OwnerDiffering[];
};

export function summarizeRun(rows: ReadonlyArray<Suggestion>, wasOpened: (row: Suggestion) => boolean): RunSummary {
  const counts = new Map<SuggestionKind, number>();
  for (const row of rows) counts.set(row.kind, (counts.get(row.kind) ?? 0) + 1);
  const ready = rows.filter(isReady);
  const owners = ownerRisks(ready);
  return {
    byKind: SUGGESTION_KINDS.filter((kind) => counts.has(kind)).map((kind) => [kind, counts.get(kind) ?? 0]),
    ready: ready.length,
    needsLook: rows.length - ready.length,
    unread: ready.filter((row) => {
      const text = decidingText(row);
      return text !== null && isCut(text) && !wasOpened(row);
    }).length,
    ownerChanging: owners.changing,
    ownerTogether: owners.together,
    ownerDiffering: owners.differing,
  };
}
