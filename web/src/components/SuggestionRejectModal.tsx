import { useState } from "react";
import { Alert, Button, Group, Modal, Stack, Text, TextInput } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { REASON_MAX, type Suggestion } from "../api/suggestions";
import { ApiError } from "../api/http";
import { charCountDescription } from "../utils/charCount";
import { saveErrorMessage } from "../utils/saveError";
import MarkedName from "./MarkedName";

const SHOWN_KEYS = 5;

/**
 * Rejecting suggestions, with a reason that is optional and that the agents read: it says so, and names the keys whose suggestions are
 * among these. The server refuses a reason with an invisible character and says which (`400`): that is shown at the field.
 * Mounted while it is open, so every opening starts with an empty reason.
 */
export default function SuggestionRejectModal({
  rows,
  busy,
  error,
  onEdited,
  onClose,
  onSubmit,
}: {
  rows: ReadonlyArray<Suggestion>;
  busy: boolean;
  /** Why the last attempt failed, if it did. */
  error: unknown;
  /** The reason was changed: what was said about the last one no longer applies. */
  onEdited: () => void;
  onClose: () => void;
  onSubmit: (reason: string | null) => void;
}) {
  const { t, i18n } = useTranslation();
  const [reason, setReason] = useState("");
  const keys = [...new Map(rows.map((row) => [row.client.id, row.client.name])).values()];
  const refusedReason = error instanceof ApiError && error.status === 400;
  return (
    <Modal opened onClose={() => !busy && onClose()} title={t("suggestions.reject.title", { count: rows.length })} centered>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (!busy) onSubmit(reason.trim() || null);
        }}
      >
        <Stack gap="md">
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
              setReason(event.currentTarget.value);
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
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={onClose} disabled={busy}>
              {t("common.action.cancel")}
            </Button>
            <Button type="submit" color="red" loading={busy}>
              {t("suggestions.reject.submit", { count: rows.length })}
            </Button>
          </Group>
        </Stack>
      </form>
    </Modal>
  );
}
