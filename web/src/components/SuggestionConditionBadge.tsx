import { type MantineColor } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { SuggestionCondition, SuggestionKind } from "../api/suggestions";
import { conditionHintKey } from "../utils/suggestionRules";
import HintedBadge from "./HintedBadge";

// Teal: nothing against it. Orange: a reason to look twice. Gray: nothing to do or nothing left to change. Red: it cannot be approved.
const COLORS: Record<SuggestionCondition, MantineColor> = {
  OK: "teal",
  ASSET_REMOVED: "gray",
  CLASSIFICATION_GONE: "red",
  OWNER_GONE: "red",
  LINK_GONE: "red",
  ALREADY_SO: "gray",
  CHANGED_SINCE: "orange",
  REJECTED_BEFORE: "orange",
  RIVAL: "orange",
};

/** Whether a waiting suggestion could be approved now, in words, and why it could not. */
export default function SuggestionConditionBadge({ condition, kind }: { condition: SuggestionCondition; kind: SuggestionKind }) {
  const { t } = useTranslation();
  return (
    <HintedBadge
      color={COLORS[condition]}
      label={t(`suggestions.condition.${condition}`)}
      hint={t(conditionHintKey({ kind }, condition))}
    />
  );
}
