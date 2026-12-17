import type { ParseKeys } from "i18next";
import type { ToadieReferenceKind } from "../api/toadie";

/** How a reference reads in a sentence ("the same as", "used by"), for the confirmation of a removal and for the history. */
export const TOADIE_PHRASES: Record<ToadieReferenceKind, ParseKeys> = {
  SAME: "assets.toadie.phrase.SAME",
  USED_BY: "assets.toadie.phrase.USED_BY",
};
