import { Alert } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { RowFailure } from "../hooks/useDecisionFailure";

/** What failed for a row that is not on screen: nothing is lost because the row left. */
export default function FailuresElsewhere({
  failures,
  onDismiss,
}: {
  failures: ReadonlyArray<RowFailure>;
  onDismiss: (failure: RowFailure) => void;
}) {
  const { t } = useTranslation();
  return failures.map((failure) => (
    <Alert
      key={failure.attempt}
      color="red"
      variant="light"
      title={t("lineage.results.failureTitle", { to: failure.to, name: failure.name, from: failure.from })}
      withCloseButton
      closeButtonLabel={t("common.link.dismiss")}
      onClose={() => onDismiss(failure)}
      style={{ overflowWrap: "anywhere" }}
    >
      {failure.message}
    </Alert>
  ));
}
