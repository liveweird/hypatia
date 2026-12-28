import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import HintedBadge from "./HintedBadge";

/**
 * What has happened to the key since it suggested this, which a reviewer should know before they decide: it was revoked, or an
 * administrator narrowed its access so that it could not suggest this today. Nothing for a key that still could.
 */
export default function SuggestionKeyState({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const { revoked } = suggestion.client;
  if (!revoked && !suggestion.keyNarrowed) return null;
  return (
    <div>
      <HintedBadge
        color="gray"
        label={revoked ? t("suggestions.revoked.label") : t("suggestions.narrowed.label")}
        hint={revoked ? t("suggestions.revoked.hint") : t("suggestions.narrowed.hint")}
      />
    </div>
  );
}
