import { Alert, Text, TextInput } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { REASON_MAX, type Suggestion } from "../api/suggestions";
import { ApiError } from "../api/http";
import { charCountDescription } from "../utils/charCount";
import { saveErrorMessage } from "../utils/saveError";
import MarkedName from "./MarkedName";

const SHOWN_KEYS = 5;

/**
 * The part of a rejection that is the same for a few rows and for a run of thousands: it says that the agents read the reason and
 * names the keys whose suggestions are among these, takes the optional one-line reason, and shows what went wrong. The server
 * refuses a reason with an invisible character and says which (`400`): that is shown at the field, any other failure above the buttons.
 */
export default function RejectReasonFields({
  rows,
  reason,
  onReason,
  error,
  onEdited,
}: {
  rows: ReadonlyArray<Suggestion>;
  reason: string;
  onReason: (reason: string) => void;
  /** Why the last attempt failed, if it did. */
  error: unknown;
  /** The reason was changed: what was said about the last one no longer applies. */
  onEdited: () => void;
}) {
  const { t, i18n } = useTranslation();
  const keys = [...new Map(rows.map((row) => [row.client.id, row.client.name])).values()];
  const refusedReason = error instanceof ApiError && error.status === 400;
  return (
    <>
      <Text size="sm">
        {t("suggestions.reject.agentsRead", { count: keys.length })}{" "}
        {keys.slice(0, SHOWN_KEYS).map((name, index) => (
          <span key={name}>
            {index > 0 && ", "}
            <MarkedName text={name} />
          </span>
        ))}
        {keys.length > SHOWN_KEYS && ` ${t("suggestions.reject.moreKeys", { count: keys.length - SHOWN_KEYS, formatted: (keys.length - SHOWN_KEYS).toLocaleString(i18n.language) })}`}
      </Text>
      <TextInput
        label={t("suggestions.reject.reason")}
        description={charCountDescription(reason.length, REASON_MAX) ?? t("suggestions.reject.reasonHint")}
        value={reason}
        onChange={(event) => {
          onReason(event.currentTarget.value);
          if (refusedReason) onEdited();
        }}
        maxLength={REASON_MAX}
        error={refusedReason ? (error.detail ?? t("suggestions.reject.reasonInvalid")) : undefined}
        data-autofocus
      />
      {error !== null && !refusedReason && (
        <Alert color="red" variant="light" title={t("suggestions.decide.failedTitle")}>
          {saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" })}
        </Alert>
      )}
    </>
  );
}
