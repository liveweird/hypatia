import { Alert, Button, Group, Paper, Text } from "@mantine/core";
import { useIsMutating } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { OwnerAnswer } from "../api/ownerQuestions";
import { ownerAnswerError } from "../hooks/useOwnerAnswer";
import type { AnswerStop, ChosenQuestion, useOwnerQuestionsBulk } from "../hooks/useOwnerQuestionsBulk";
import { useModalTarget } from "../hooks/useModalTarget";
import ConfirmActionModal from "./ConfirmActionModal";

/** Why a run ended early and how far it got. With no answer at all nothing is known of what was saved, and nothing is claimed. */
function Stopped({ stop, onDismiss }: { stop: AnswerStop; onDismiss: () => void }) {
  const { t } = useTranslation();
  const cause = stop.error instanceof ApiError ? ownerAnswerError(stop.error, t) : t("lineage.checks.bulk.noAnswer");
  return (
    <Alert
      color="red"
      variant="light"
      title={t("owners.questions.bulk.stoppedTitle")}
      withCloseButton
      closeButtonLabel={t("common.link.dismiss")}
      onClose={onDismiss}
    >
      {cause} {t("owners.questions.bulk.stopped", { done: stop.done, count: stop.count })}
    </Alert>
  );
}

/**
 * The bar over the owners to decide while rows are chosen, the question before several owners set by hand are taken away, and what a
 * run has to say afterwards. The selection is the page's: rows that are on screen, so a run is at most a page.
 */
export default function OwnerQuestionsBulkBar({
  picked,
  bulk,
  offerKeep,
  onClear,
  keepFocus,
  toList,
  onRun,
}: {
  picked: ReadonlyArray<ChosenQuestion>;
  bulk: ReturnType<typeof useOwnerQuestionsBulk>;
  /** Not among the kept ones: they are kept already. */
  offerKeep: boolean;
  onClear: () => void;
  /** Told as the keyboard comes to what may leave the page under it. */
  keepFocus: () => void;
  /** Puts the keyboard on the list, where a dialog is closed and the button that opened it has gone. */
  toList: () => void;
  /** Called as a run starts; what it gives back is told which rows the run is done with. */
  onRun: () => (settled: (key: string) => boolean) => void;
}) {
  const { t } = useTranslation();
  const busy = useIsMutating() > 0;
  const count = picked.length;
  /** How many rows the dialog was opened for. */
  const following = useModalTarget<number>();
  /** What the dialog speaks of: what it was opened for, while it runs or fades out; else what is chosen, also none. */
  const spokenOf = bulk.running || !following.opened ? (following.target ?? 0) : count;

  const start = (answer: OwnerAnswer) => {
    const settle = onRun();
    bulk.answer(answer, picked, (report) => {
      settle(report.settled);
      following.close();
    });
  };

  return (
    <>
      {bulk.reports.map(
        ({ id, report, dismiss }) =>
          report.stopped && (
            <div key={id} onFocus={keepFocus}>
              <Stopped stop={report.stopped} onDismiss={dismiss} />
            </div>
          ),
      )}

      {/* In the page before anything is said in it: a status that appears with its text is easily missed. */}
      <div
        role="status"
        aria-live="polite"
        onFocus={keepFocus}
        style={bulk.reports.some(({ report }) => report.skipped > 0) ? undefined : { marginTop: "calc(-1 * var(--mantine-spacing-md))" }}
      >
        {bulk.reports.map(
          ({ id, report, dismiss }) =>
            report.skipped > 0 && (
              <Alert
                key={id}
                color="orange"
                variant="light"
                role="note"
                withCloseButton
                closeButtonLabel={t("common.link.dismiss")}
                onClose={dismiss}
              >
                {t("owners.questions.bulk.skipped", { count: report.skipped })}
              </Alert>
            ),
        )}
      </div>

      {count > 0 && (
        <Paper withBorder radius="md" p="sm" role="region" aria-label={t("assets.bulk.region")} onFocus={keepFocus}>
          <Group justify="space-between" gap="sm">
            <Text size="sm" fw={500} aria-live="polite">
              {t("assets.bulk.selected", { count })}
            </Text>
            <Group gap="xs">
              {offerKeep && (
                <Button size="xs" variant="default" onClick={() => start("keep")} disabled={busy}>
                  {t("owners.questions.bulk.keep")}
                </Button>
              )}
              <Button size="xs" variant="default" onClick={() => (count === 1 ? start("follow") : following.open(count))} disabled={busy}>
                {t("owners.questions.bulk.follow")}
              </Button>
              {/* A run is not stopped by it, so it is off while one goes. */}
              <Button size="xs" variant="subtle" color="gray" onClick={onClear} disabled={bulk.running}>
                {t("assets.bulk.clear")}
              </Button>
            </Group>
          </Group>
        </Paper>
      )}

      <ConfirmActionModal
        opened={following.opened}
        onClose={() => {
          following.close();
          if (count === 0) toList();
        }}
        title={t("owners.questions.bulk.followTitle")}
        message={t("owners.questions.bulk.followBody", { count: spokenOf })}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("owners.questions.bulk.follow")}
        onConfirm={() => start("follow")}
        loading={bulk.running}
        confirmDisabled={spokenOf === 0}
      />
    </>
  );
}
