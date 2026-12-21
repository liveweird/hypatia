import { useState } from "react";
import { Button, Group, Modal, Stack } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Suggestion } from "../api/suggestions";
import RejectReasonFields from "./RejectReasonFields";

/**
 * Rejecting suggestions, with a reason that is optional and that the agents read (`RejectReasonFields`: it says so, names the keys
 * and shows a `400` at the field). Mounted while it is open, so every opening starts with an empty reason.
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
  const { t } = useTranslation();
  const [reason, setReason] = useState("");
  return (
    <Modal opened onClose={() => !busy && onClose()} title={t("suggestions.reject.title", { count: rows.length })} centered>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (!busy) onSubmit(reason.trim() || null);
        }}
      >
        <Stack gap="md">
          <RejectReasonFields rows={rows} reason={reason} onReason={setReason} error={error} onEdited={onEdited} />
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
