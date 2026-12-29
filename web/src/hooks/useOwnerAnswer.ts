import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { OWNER_QUESTION_CHANGED, answerOwnerQuestion, type OwnerAnswer, type OwnerQuestionPair } from "../api/ownerQuestions";
import { invalidateAfterAssetChange, invalidateAfterRefusal } from "../utils/assetInvalidation";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

/** The start of the key of the list of questions. It is under `assets`, so that whatever reads the assets again reads it too. */
export const OWNER_QUESTIONS_KEY = ["assets", "ownerQuestions"] as const;

/** One answer: which asset, what was chosen, and the two owners as the person saw them. */
type OwnerAnswering = { assetId: number; answer: OwnerAnswer; pair: OwnerQuestionPair };

/** What an answer that failed says. */
export function ownerAnswerError(error: unknown, t: TFunction): string {
  if (error instanceof ApiError && error.type === OWNER_QUESTION_CHANGED) return t("assets.owner.questionChanged");
  return saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" });
}

/**
 * Answers which of an asset's two owners counts. Pending until what it changed has been read again: the asset, its history, the
 * lists and the open questions, also after a refusal that says what was shown is not so any more.
 */
export function useOwnerAnswer() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ assetId, answer, pair }: OwnerAnswering) => answerOwnerQuestion(assetId, answer, pair),
    onSuccess: async (_nothing, { answer }) => {
      showSuccessToast(t(answer === "keep" ? "assets.owner.toast.kept" : "assets.owner.toast.followed"));
      await invalidateAfterAssetChange(queryClient);
    },
    onError: (error) => invalidateAfterRefusal(queryClient, error),
  });
}
