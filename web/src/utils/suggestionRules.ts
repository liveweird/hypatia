import type { ParseKeys } from "i18next";
import type { Suggestion, SuggestionAction, SuggestionCondition, SuggestionKind, SuggestionSkipReason } from "../api/suggestions";

/** What a bulk approval applies (or, for `ALREADY_SO`, only marks as approved); every other condition it skips. */
export function isReady(suggestion: Suggestion): boolean {
  return suggestion.condition === "OK" || suggestion.condition === "ALREADY_SO";
}

const FORCEABLE: ReadonlyArray<SuggestionCondition> = ["CHANGED_SINCE", "REJECTED_BEFORE", "RIVAL", "ASSET_REMOVED"];

/** Whether a person who has seen what is there can approve it anyway: what the contract lets `force` pass (not a link to a removed end, nor a reference to Toadie of a removed asset). */
export function canForce(suggestion: Suggestion): boolean {
  const { condition, kind } = suggestion;
  return condition !== null && FORCEABLE.includes(condition) && !(condition === "ASSET_REMOVED" && (kind === "LINK" || kind === "REFERENCE"));
}

/** Whether the person may change the value before approving: a description, an origin note, an origin or an owner to set, the transformation of a derived link to add or to correct, or the note of a reference to Toadie to add. */
export function canEdit(suggestion: Suggestion): boolean {
  const { kind, action, linkKind } = suggestion;
  if (action === "SET") return kind === "DESCRIPTION" || kind === "ORIGIN_NOTE" || kind === "ORIGIN" || kind === "OWNER";
  if (kind === "REFERENCE") return action === "ADD";
  return kind === "LINK" && (action === "ADD" || action === "CHANGE") && linkKind === "DERIVED_FROM";
}

const CHANGE_LABELS: Partial<Record<`${SuggestionKind}.${SuggestionAction}`, ParseKeys>> = {
  "DESCRIPTION.SET": "suggestions.change.descriptionSet",
  "DESCRIPTION.CLEAR": "suggestions.change.descriptionClear",
  "ORIGIN.SET": "suggestions.change.originSet",
  "ORIGIN.CLEAR": "suggestions.change.originClear",
  "ORIGIN_NOTE.SET": "suggestions.change.originNoteSet",
  "ORIGIN_NOTE.CLEAR": "suggestions.change.originNoteClear",
  "CLASSIFICATION.ADD": "suggestions.change.classificationAdd",
  "CLASSIFICATION.REMOVE": "suggestions.change.classificationRemove",
  "LINK.ADD": "suggestions.change.linkAdd",
  "LINK.REMOVE": "suggestions.change.linkRemove",
  "LINK.CHANGE": "suggestions.change.linkChange",
  "OWNER.SET": "suggestions.change.ownerSet",
  "OWNER.CLEAR": "suggestions.change.ownerClear",
  "REFERENCE.ADD": "suggestions.change.referenceAdd",
  "REFERENCE.REMOVE": "suggestions.change.referenceRemove",
};

/**
 * The note and the transformation the link of a correction or a removal has now, or null where `current` cannot be taken for what
 * would be replaced or deleted: a decided suggestion (the link says what it became, which may be what was suggested), and a link
 * that is gone (both come back empty, which is not "no note"): of a correction `LINK_GONE`, of a removal `ALREADY_SO`. Under a
 * removed end, which the condition names first, two empty values may be either.
 */
export function linkAsItIs(suggestion: Suggestion): Pick<Suggestion["current"], "text" | "transformation"> | null {
  const { action, status, condition, current } = suggestion;
  if (status !== "PENDING" || condition === "LINK_GONE" || (action === "REMOVE" && condition === "ALREADY_SO")) return null;
  if (condition === "ASSET_REMOVED" && current.text === null && current.transformation === null) return null;
  return current;
}

/** The words for what a suggestion would do ("Set the description"). */
export function changeLabelKey({ kind, action }: Pick<Suggestion, "kind" | "action">): ParseKeys {
  return CHANGE_LABELS[`${kind}.${action}`] ?? `suggestions.kind.${kind}`;
}

/**
 * The words that explain a condition. A reference to Toadie is changed since for other reasons than a value somebody wrote: what
 * its names mean in Toadie moved, or somebody removed such a reference.
 */
export function conditionHintKey({ kind }: Pick<Suggestion, "kind">, condition: SuggestionCondition): ParseKeys {
  if (kind === "REFERENCE" && condition === "CHANGED_SINCE") return "suggestions.conditionHint.referenceChanged";
  // A reference is about a database, a schema or a table, and one whose asset is gone is only ever rejected.
  if (kind === "REFERENCE" && condition === "ASSET_REMOVED") return "suggestions.conditionHint.referenceAssetRemoved";
  return `suggestions.conditionHint.${condition}`;
}

/** The words for why a decision left a row as it was; some reasons read differently for a reference to Toadie. */
export function skipReasonKey({ kind }: Pick<Suggestion, "kind">, why: SuggestionSkipReason | "NEEDS_LOOK"): ParseKeys {
  if (kind === "REFERENCE" && why === "LIMIT") return "suggestions.approve.error.referenceLimit";
  if (kind === "REFERENCE" && (why === "CHANGED_SINCE" || why === "ASSET_REMOVED")) return conditionHintKey({ kind }, why);
  return `suggestions.skip.${why}`;
}

/**
 * A waiting `SAME` addition while Toadie is not read: the server can work out no effect, and that is not the same as there being
 * none. Not where the owner was set by hand, which stays whatever Toadie says, nor where approving adds nothing.
 */
function mayGiveAnOwnerOnceRead({ action, reference, current, status, condition }: Suggestion): boolean {
  if (action !== "ADD" || reference?.kind !== "SAME" || reference.toadieState !== "NOT_READ") return false;
  return status === "PENDING" && !current.owner && condition !== "ALREADY_SO" && condition !== "ASSET_REMOVED";
}

/**
 * The owner that Toadie names for the asset, where approving an owner suggestion with the owner `ownerId` (the suggested one, or the
 * one the person picked) would leave the asset with a question to decide; else null. Toadie's own owner answers a question instead
 * of making one, and the one the asset has already is not written. Taking the owner away makes none either, and a suggestion of a
 * deleted owner cannot be approved. `named` is the owner Toadie names: now, unless the caller knows what it names after what else
 * is approved (`ownerRisks`).
 */
export function toadieOwnerPassedOver(
  { kind, action, condition, current }: Suggestion,
  ownerId: number | undefined,
  named: Suggestion["current"]["toadieOwner"] = current.toadieOwner,
): Suggestion["current"]["toadieOwner"] {
  if (kind !== "OWNER" || action !== "SET" || condition === "OWNER_GONE" || !named || ownerId === undefined) return null;
  return ownerId === named.id || ownerId === current.owner?.id ? null : named;
}

/**
 * What to say about the owner before an approval, with the name the words hold; null where there is nothing to say.
 *
 * Of an owner suggestion: that Toadie names another owner than `ownerId` (`toadieOwnerPassedOver`).
 *
 * Of a suggested reference: that it would change the owner Toadie gives (`ownerEffect`), or may once Toadie is read. An owner set by
 * hand on the asset wins over all of it, so then only that is said. Without one, the asset may still inherit an owner, which the
 * server does not tell: the words claim nothing about who it has afterwards.
 */
export function ownerEffectOf(suggestion: Suggestion, ownerId = suggestion.owner?.id): { key: ParseKeys; name: string } | null {
  const { kind, action, reference, current } = suggestion;
  if (kind === "OWNER") {
    const named = toadieOwnerPassedOver(suggestion, ownerId);
    return named && { key: "suggestions.owner.toadieDiffers", name: named.name };
  }
  const effect = reference?.ownerEffect;
  if (!effect) return mayGiveAnOwnerOnceRead(suggestion) ? { key: "suggestions.reference.ownerOnceRead", name: "" } : null;
  if (current.owner) return { key: "suggestions.reference.ownOwnerStays", name: current.owner.name };
  if (effect.toadieOwnerThen) return { key: "suggestions.reference.ownerGiven", name: effect.toadieOwnerThen.name };
  if (!effect.toadieOwnerNow) return null;
  const key = action === "REMOVE" ? "suggestions.reference.ownerTakenByRemove" : "suggestions.reference.ownerTakenByAdd";
  return { key, name: effect.toadieOwnerNow.name };
}

/** Whether approving this one can change who owns its asset and what is below it: not where an owner was set by hand. */
export function canChangeOwner({ reference, current }: Suggestion): boolean {
  return Boolean(reference?.ownerEffect) && !current.owner;
}

/** An asset that several of the rows about `SAME` references are about, and how many of them. */
export type OwnerTogether = { asset: Suggestion["asset"]; count: number };

/**
 * A row that sets an owner other than the one Toadie names once everything sent with it is approved. `NOW`: nothing sent with it
 * changes what Toadie names. `THEN`: the one `SAME` row of its asset does, and Toadie will name `name`. `MAY`: several may do so
 * together, so which owner Toadie will name is not known, and it may be another.
 */
export type OwnerDiffering = { row: Suggestion } & ({ toadie: "NOW" | "MAY" } | { toadie: "THEN"; name: string });

/** What approving several rows can do to owners: see `ownerRisks`. */
export type OwnerRisks = { changing: Suggestion[]; together: OwnerTogether[]; differing: OwnerDiffering[] };

type OwnerEffect = NonNullable<NonNullable<Suggestion["reference"]>["ownerEffect"]>;

/** A `SAME` row that would be written: whether it takes a reference away, and what it changes on its own about the owner Toadie gives. */
type SameWritten = { removes: boolean; effect: OwnerEffect | null };

function sameWrittenByAsset(ready: ReadonlyArray<Suggestion>): Map<number, SameWritten[]> {
  const byAsset = new Map<number, SameWritten[]>();
  for (const { asset, action, condition, reference } of ready) {
    if (condition !== "OK" || reference?.kind !== "SAME") continue;
    byAsset.set(asset.id, [...(byAsset.get(asset.id) ?? []), { removes: action === "REMOVE", effect: reference.ownerEffect ?? null }]);
  }
  return byAsset;
}

/** Whether approving the row gives its asset an owner set by hand that it does not have yet. */
function writesAnOwner({ kind, action, owner, current }: Suggestion): boolean {
  return kind === "OWNER" && action === "SET" && owner != null && owner.id !== current.owner?.id;
}

/**
 * The row with what Toadie will name, where its owner is another one, or may be; else null. `beside` are the `SAME` rows of its
 * asset. Toadie names an owner where all the references of an asset name one team, so what several rows do together:
 *
 * - additions only: an owner it names then is the one it names now or one that some addition gives alone, so only those are compared;
 * - with a removal among them: any owner. The team that is left, or that an addition brings in place of the one taken away, may show
 *   in the effect of none of them alone.
 */
function differingOwner(row: Suggestion, beside: ReadonlyArray<SameWritten>): OwnerDiffering | null {
  if (row.condition !== "OK") return null;
  const passed = (named: Suggestion["current"]["toadieOwner"]) => toadieOwnerPassedOver(row, row.owner?.id, named);
  const effects = beside.flatMap(({ effect }) => effect ?? []);
  if (beside.length > 1 && beside.some(({ removes }) => removes)) return writesAnOwner(row) ? { row, toadie: "MAY" } : null;
  if (effects.length === 0) return passed(row.current.toadieOwner) ? { row, toadie: "NOW" } : null;
  if (beside.length === 1) {
    const then = passed(effects[0].toadieOwnerThen);
    return then ? { row, toadie: "THEN", name: then.name } : null;
  }
  const possible = [row.current.toadieOwner, ...effects.map((effect) => effect.toadieOwnerThen)];
  return possible.some((named) => passed(named)) ? { row, toadie: "MAY" } : null;
}

/**
 * What an approval of several can do to owners, for the rows it would send: those that each approved on its own would change one
 * (`canChangeOwner`), those that write an owner other than the one Toadie will name (`OwnerDiffering`), and the assets that two or
 * more rows about `SAME` references are about. What the latter do together the server
 * does not work out: two removals of one team's references may change the owner though neither alone does, and two additions of two
 * teams give none though each alone gives one. An owner set by hand stays, so such an asset is in neither of the two about
 * references; a row that is already so writes nothing, so it does nothing together with another.
 */
export function ownerRisks(ready: ReadonlyArray<Suggestion>): OwnerRisks {
  const same = new Map<number, OwnerTogether>();
  for (const { asset, condition, reference, current } of ready) {
    if (condition !== "OK" || reference?.kind !== "SAME" || current.owner) continue;
    same.set(asset.id, { asset, count: (same.get(asset.id)?.count ?? 0) + 1 });
  }
  const beside = sameWrittenByAsset(ready);
  return {
    changing: ready.filter(canChangeOwner),
    together: [...same.values()].filter(({ count }) => count > 1),
    differing: ready.flatMap((row) => differingOwner(row, beside.get(row.asset.id) ?? []) ?? []),
  };
}

/** The asset a suggestion is about, with its table in front of a column ("orders.total"): a name alone is the same in many tables. */
export function qualifiedName({ asset, table }: Pick<Suggestion, "asset" | "table">): string {
  return table ? `${table.name}.${asset.name}` : asset.name;
}
