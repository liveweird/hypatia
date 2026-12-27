import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { createLineageExemption, deleteLineageExemption } from "../api/lineageChecks";
import type { components } from "../api/schema";
import { invalidateAfterAssetChange, invalidateAfterRefusal } from "../utils/assetInvalidation";
import { showSuccessToast } from "../utils/toast";
import { useDeleteConfirm } from "./useDeleteConfirm";

type NewExemption = components["schemas"]["LineageExemptionRequest"];

/**
 * A decision to take back: its id, and the classification it is about. `silent`: it said nothing when it was shown, so taking it
 * back clears it, and only while it still says nothing.
 */
type Taken = { id: number; classificationId: number; silent?: boolean };

/**
 * Says that a result does not need a classification of its source. Pending until what it changed has been read again, also after a
 * refusal that says what was shown is not so any more. [onSaved] and [onFailure] are told what was asked, even when what asked
 * has left the page.
 */
export function useCreateLineageExemption(
  onSaved: (asked: NewExemption) => void,
  onFailure: (error: unknown, asked: NewExemption) => void,
) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: createLineageExemption,
    onSuccess: async (_exemption, asked) => {
      onSaved(asked);
      showSuccessToast(t("lineage.checks.exempted"));
      await invalidateAfterAssetChange(queryClient);
    },
    onError: async (error, asked) => {
      onFailure(error, asked);
      await invalidateAfterRefusal(queryClient, error);
    },
  });
}

/**
 * Takes such a decision back, behind a confirmation that stays up until what it changed has been read again: so it closes with
 * the page as it now is, and [onDone] finds what had the keyboard gone. [onFailure] as above.
 */
export function useTakeBackLineageExemption(onDone: (taken: Taken) => void, onFailure: (error: unknown, taken: Taken) => void) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useDeleteConfirm<Taken>({
    mutationFn: async (taken) => {
      try {
        await deleteLineageExemption(taken.id, taken.silent);
      } catch (error) {
        onFailure(error, taken);
        await invalidateAfterRefusal(queryClient, error);
        throw error;
      }
      await invalidateAfterAssetChange(queryClient);
    },
    // Said here and not by the confirmation's hook: a decision that is cleared brings nothing back among the results.
    onSuccess: (taken) => {
      showSuccessToast(t(taken.silent ? "lineage.checks.cleared" : "lineage.checks.takenBack"));
      onDone(taken);
    },
  });
}
