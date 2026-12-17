import type { ParseKeys } from "i18next";
import type { ToadieReferenceKind } from "../api/toadie";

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
