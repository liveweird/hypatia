import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import { ownerEffectOf } from "../utils/suggestionRules";

/**
 * What to say about the owner before approving a suggestion about an owner or a reference, in words (`ownerEffectOf`, also for
 * `ownerId`); null where there is nothing to say.
 */
export function useOwnerEffectWords(suggestion: Suggestion, ownerId?: number): string | null {
  const { t } = useTranslation();
  const effect = ownerEffectOf(suggestion, ownerId);
  return effect ? t(effect.key, { name: effect.name, page: t("owners.questions.title") }) : null;
}
