import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { LineageCheck } from "../api/lineageChecks";
import type { useTakeBackLineageExemption } from "../hooks/useLineageExemptions";
import { decisionRefusal } from "../utils/decisionRefusal";
import ConfirmActionModal from "./ConfirmActionModal";

/**
 * Asks before a decision is taken back. One that says nothing now is cleared instead, in words of its own: taking it back brings
 * nothing back among the results. [check] is the row it was opened for, kept while the dialog fades out.
 */
export default function TakeBackDecisionModal({
  takeBack,
  check,
  onClose,
}: {
  takeBack: ReturnType<typeof useTakeBackLineageExemption>;
  check: LineageCheck | null;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const clearing = check !== null && check.silentBecause !== null;
  return (
    <ConfirmActionModal
      opened={takeBack.opened}
      onClose={onClose}
      title={t(clearing ? "lineage.checks.clearTitle" : "lineage.checks.takeBackTitle")}
      message={t(clearing ? "lineage.checks.clearBody" : "lineage.checks.takeBackBody", {
        to: check?.to.path ?? "",
        name: check?.classification.name ?? "",
      })}
      cancelLabel={t("common.action.cancel")}
      confirmLabel={t(clearing ? "lineage.checks.clear" : "lineage.checks.takeBack")}
      onConfirm={takeBack.confirmDelete}
      loading={takeBack.mutation.isPending}
      // A decision that is gone cannot be taken back a second time either.
      confirmDisabled={takeBack.mutation.error instanceof ApiError && takeBack.mutation.error.status === 404}
      error={
        takeBack.mutation.isError
          ? {
              title: t(clearing ? "lineage.checks.clearFailed" : "lineage.checks.takeBackFailed"),
              message: decisionRefusal(takeBack.mutation.error, t, "takeBack"),
            }
          : null
      }
    />
  );
}
