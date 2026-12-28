import { useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { reopenSuggestion, type DecidedSuggestion } from "../api/suggestions";
import { isDatabaseBusy, saveErrorMessage } from "../utils/saveError";
import { refreshAfterDecision } from "../utils/suggestionInvalidation";
import { useDeleteConfirm } from "./useDeleteConfirm";

/** The problem types of a `409` of reopening, as words. */
const CONFLICTS: Record<string, ParseKeys> = {
  "urn:hypatia:suggestion-not-rejected": "suggestions.reopen.error.notRejected",
  "urn:hypatia:suggestion-decided-again": "suggestions.reopen.error.decidedAgain",
  "urn:hypatia:suggestion-end-gone": "suggestions.reopen.error.endGone",
  "urn:hypatia:suggestion-fact-waiting": "suggestions.reopen.error.factWaiting",
};

/** The refusals after which the same dialog can only be refused again: what it was opened for is not there to reopen. */
const OVER = new Set(["urn:hypatia:suggestion-not-rejected", "urn:hypatia:suggestion-decided-again"]);

/** What a failed reopening says in its dialog; never the server's words. */
export function reopenRefusal(error: unknown, t: TFunction): string {
  if (error instanceof ApiError) {
    const conflict = error.type ? CONFLICTS[error.type] : undefined;
    if (conflict) return t(conflict);
    if (error.status === 404) return t("suggestions.approve.error.gone");
  }
  return saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" });
}

/**
 * Whether a second press could only fail: the suggestion is gone, it is not a rejected one any more, or it was rejected again
 * since, which this dialog does not name.
 */
export function reopenIsOver(error: unknown): boolean {
  return error instanceof ApiError && (error.status === 404 || (error.type !== undefined && OVER.has(error.type)));
}

/**
 * Makes a rejected suggestion wait again, behind a confirmation that stays up until the lists have been read again: so it closes
 * with the row gone, and [onDone] finds what had the keyboard gone with it. After a refusal that says what was shown is not so any
 * more they are read again too. It names the rejection of the row as it was when the dialog was opened, never one read since:
 * the server then refuses to drop a rejection that nobody here has seen.
 */
export function useSuggestionReopen(onDone: () => void) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useDeleteConfirm<DecidedSuggestion>({
    mutationFn: async (row) => {
      try {
        await reopenSuggestion(row.id, row.decidedAt);
      } catch (error) {
        const stale = error instanceof ApiError && (error.status === 404 || error.status === 409) && !isDatabaseBusy(error);
        if (stale) await refreshAfterDecision(queryClient);
        throw error;
      }
      await refreshAfterDecision(queryClient);
    },
    onSuccess: onDone,
    successMessage: t("suggestions.reopen.done"),
  });
}
