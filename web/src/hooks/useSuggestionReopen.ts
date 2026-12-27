import { useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { reopenSuggestion, type Suggestion } from "../api/suggestions";
import { saveErrorMessage } from "../utils/saveError";
import { refreshAfterDecision } from "../utils/suggestionInvalidation";
import { useDeleteConfirm } from "./useDeleteConfirm";

/** The problem types of a `409` of reopening, as words. */
const CONFLICTS: Record<string, ParseKeys> = {
  "urn:hypatia:suggestion-not-rejected": "suggestions.reopen.error.notRejected",
  "urn:hypatia:suggestion-end-gone": "suggestions.reopen.error.endGone",
  "urn:hypatia:suggestion-fact-waiting": "suggestions.reopen.error.factWaiting",
};

/** What a failed reopening says in its dialog; never the server's words. */
export function reopenRefusal(error: unknown, t: TFunction): string {
  if (error instanceof ApiError) {
    const conflict = error.type ? CONFLICTS[error.type] : undefined;
    if (conflict) return t(conflict);
    if (error.status === 404) return t("suggestions.approve.error.gone");
  }
  return saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" });
}

/** Whether a second press could only fail: the suggestion is gone, or it is not a rejected one any more. */
export function reopenIsOver(error: unknown): boolean {
  return error instanceof ApiError && (error.status === 404 || error.type === "urn:hypatia:suggestion-not-rejected");
}

/**
 * Makes a rejected suggestion wait again, behind a confirmation that stays up until the lists have been read again: so it closes
 * with the row gone, and [onDone] finds what had the keyboard gone with it. After a refusal that says what was shown is not so any
 * more they are read again too.
 */
export function useSuggestionReopen(onDone: () => void) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useDeleteConfirm<Suggestion>({
    mutationFn: async (row) => {
      try {
        await reopenSuggestion(row.id);
      } catch (error) {
        if (error instanceof ApiError && (error.status === 404 || error.status === 409)) await refreshAfterDecision(queryClient);
        throw error;
      }
      await refreshAfterDecision(queryClient);
    },
    onSuccess: onDone,
    successMessage: t("suggestions.reopen.done"),
  });
}
