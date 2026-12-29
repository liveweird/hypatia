import type { ParseKeys } from "i18next";
import type { Suggestion, SuggestionAction, SuggestionCondition, SuggestionKind } from "../api/suggestions";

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

/** Whether the person may change the value before approving: a description, an origin note, an origin or an owner to set, or the transformation of a derived link to add or to correct. */
export function canEdit(suggestion: Suggestion): boolean {
  const { kind, action, linkKind } = suggestion;
  if (action === "SET") return kind === "DESCRIPTION" || kind === "ORIGIN_NOTE" || kind === "ORIGIN" || kind === "OWNER";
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

/** The asset a suggestion is about, with its table in front of a column ("orders.total"): a name alone is the same in many tables. */
export function qualifiedName({ asset, table }: Pick<Suggestion, "asset" | "table">): string {
  return table ? `${table.name}.${asset.name}` : asset.name;
}
