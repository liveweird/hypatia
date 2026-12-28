import { useRef, useState } from "react";
import { Alert, Button, Group, Modal, Stack, Text, Textarea } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { components } from "../api/schema";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import type { useCreateLineageExemption } from "../hooks/useLineageExemptions";
import { EXEMPTION_NOTE_MAX } from "../utils/limits";
import { isDatabaseBusy } from "../utils/saveError";

type ClassificationRef = components["schemas"]["ClassificationRef"];

type FormProps = {
  /** The two columns of the pair: their ids, and what they are called on screen. */
  fromId: number;
  toId: number;
  from: string;
  to: string;
  classification: ClassificationRef;
  /** The one request, kept by whoever opens the dialog. */
  save: ReturnType<typeof useCreateLineageExemption>;
  /** What to say of a failed one. */
  errorMessage: (error: unknown) => string;
  onClose: () => void;
  onDone: () => void;
};

function ExemptionForm({ fromId, toId, from, to, classification, save, errorMessage, onClose, onDone }: FormProps) {
  const { t } = useTranslation();
  const [note, setNote] = useState("");
  const submit = useRef<HTMLButtonElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  // Gone, or decided already: asking again would be answered the same.
  const stale =
    save.error instanceof ApiError && (save.error.status === 404 || save.error.status === 409) && !isDatabaseBusy(save.error);
  useFocusAfterFailure(save.isError, () => (stale ? cancel.current : submit.current));

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        save.mutate({ fromId, toId, classificationId: classification.id, note: note.trim() || null }, { onSuccess: onDone });
      }}
    >
      <Stack gap="md">
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {t("lineage.exemption.what", { from, to, name: classification.name })}
        </Text>
        <Textarea
          label={t("lineage.exemption.why")}
          description={t("lineage.exemption.whyHint")}
          value={note}
          onChange={(event) => setNote(event.currentTarget.value)}
          autosize
          minRows={2}
          maxRows={6}
          maxLength={EXEMPTION_NOTE_MAX}
          data-autofocus
        />
        {save.isError && (
          <Alert color="red" variant="light">
            {errorMessage(save.error)}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button ref={cancel} variant="default" onClick={onClose} disabled={save.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button ref={submit} type="submit" loading={save.isPending} disabled={stale}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}

/**
 * Asks, before a result is said not to need a classification, why (if the person wants to say) and tells what the decision
 * does. Kept mounted, so that closing gives the keyboard back to the button that opened it; it cannot be closed while the answer
 * is awaited.
 */
export default function LineageExemptionModal({
  opened,
  classification,
  ...form
}: Omit<FormProps, "classification"> & { opened: boolean; classification: ClassificationRef | null }) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={opened}
      onClose={() => {
        if (!form.save.isPending) form.onClose();
      }}
      title={classification ? t("lineage.exemption.title", { to: form.to, name: classification.name }) : ""}
      centered
    >
      {/* The modal takes its content away once it has faded out, so each opening starts with an empty form. */}
      {classification && <ExemptionForm classification={classification} {...form} />}
    </Modal>
  );
}
