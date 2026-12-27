import { useRef, useState } from "react";
import { Alert, Button, Group, Modal, Stack, Text, Textarea } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { decisionRefusal } from "../utils/decisionRefusal";
import { EXEMPTION_NOTE_MAX } from "../utils/limits";

type FormProps = {
  /** How many rows are asked about. */
  count: number;
  running: boolean;
  /** How far the run is. */
  progress: { done: number; count: number } | null;
  /** What ended the run early, and after how many rows. */
  stopped: { error: unknown; done: number; count: number } | null;
  onClose: () => void;
  onSubmit: (note: string | null) => void;
};

function DecisionForm({ count, running, progress, stopped, onClose, onSubmit }: FormProps) {
  const { t } = useTranslation();
  const [note, setNote] = useState("");
  const submit = useRef<HTMLButtonElement>(null);
  useFocusAfterFailure(stopped !== null, () => submit.current);

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        onSubmit(note.trim() || null);
      }}
    >
      <Stack gap="md">
        <Text size="sm">{t("lineage.checks.bulk.lackBody", { count })}</Text>
        <Textarea
          label={t("lineage.exemption.why")}
          description={t("lineage.exemption.whyHint")}
          value={note}
          onChange={(event) => setNote(event.currentTarget.value)}
          readOnly={running}
          autosize
          minRows={2}
          maxRows={6}
          maxLength={EXEMPTION_NOTE_MAX}
          data-autofocus
        />
        <Text size="sm" aria-live="polite">
          {running && progress && t("lineage.checks.bulk.progress", progress)}
        </Text>
        {stopped && (
          <Alert color="red" variant="light">
            {decisionRefusal(stopped.error, t, "exempt")} {t("lineage.checks.bulk.stopped", { done: stopped.done, count: stopped.count })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={running}>
            {t("common.action.cancel")}
          </Button>
          <Button ref={submit} type="submit" loading={running}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}

/**
 * Asks once, with one reason for all of them, before several results are said not to need the classification of their rows. It
 * cannot be closed while the run is going.
 */
export default function ResultsDecisionModal({ opened, ...form }: FormProps & { opened: boolean }) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={opened}
      onClose={() => {
        if (!form.running) form.onClose();
      }}
      title={t("lineage.checks.bulk.lackTitle")}
      centered
    >
      {/* The modal takes its content away once it has faded out, so each opening starts with an empty form. */}
      <DecisionForm {...form} />
    </Modal>
  );
}
