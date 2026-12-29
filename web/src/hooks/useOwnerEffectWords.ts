import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import { ownerEffectOf } from "../utils/suggestionRules";

/** What a suggested reference would do to the owner, in words (`ownerEffectOf`); null where there is nothing to say. */
export function useOwnerEffectWords(suggestion: Suggestion): string | null {
  const { t } = useTranslation();
  const effect = ownerEffectOf(suggestion);
  return effect ? t(effect.key, { name: effect.name, page: t("owners.questions.title") }) : null;
}
