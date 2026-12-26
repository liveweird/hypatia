import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { bulkUpdateAssetMetadata } from "../api/assets";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { showSuccessToast } from "../utils/toast";

/**
 * Puts a classification on one result column: the bulk edit of one asset, which adds and never takes away, so that a mark somebody
 * else put meanwhile is a success like any other. Whatever asked stays pending until what it changed has been read again.
 */
export function useResultMark() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  return useMutation({
    mutationFn: ({ resultId, classificationId }: { resultId: number; classificationId: number }) =>
      bulkUpdateAssetMetadata({ assetIds: [resultId], addClassificationIds: [classificationId] }),
    onSuccess: async () => {
      showSuccessToast(t("lineage.checks.saved"));
      await invalidateAfterAssetChange(queryClient);
    },
  });
}
