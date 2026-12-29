import type { ParseKeys } from "i18next";
import type { ToadieLinkFilter, ToadieReferenceKind } from "../api/toadie";

/** The relation as it heads the references of one kind ("Same as", "Used by"). */
export const TOADIE_GROUP_LABELS: Record<ToadieReferenceKind, ParseKeys> = {
  SAME: "assets.toadie.group.SAME",
  USED_BY: "assets.toadie.group.USED_BY",
};

/** How a reference reads in a sentence ("the same as", "used by"), for the confirmation of a removal and for the history. */
export const TOADIE_PHRASES: Record<ToadieReferenceKind, ParseKeys> = {
  SAME: "assets.toadie.phrase.SAME",
  USED_BY: "assets.toadie.phrase.USED_BY",
};

/** The kind of a reference as a person picks it, from the asset's side ("The same as this entity"). */
export const TOADIE_KIND_OPTIONS: Record<ToadieReferenceKind, ParseKeys> = {
  SAME: "assets.toadie.kindOption.SAME",
  USED_BY: "assets.toadie.kindOption.USED_BY",
};

/** The choices of the filter by what is said about Toadie. */
export const TOADIE_FILTER_OPTIONS: Record<ToadieLinkFilter, ParseKeys> = {
  ANY: "catalog.filter.toadieOption.ANY",
  SAME: "catalog.filter.toadieOption.SAME",
  USED_BY: "catalog.filter.toadieOption.USED_BY",
  NONE: "catalog.filter.toadieOption.NONE",
};
