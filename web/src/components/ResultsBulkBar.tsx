import { Alert, Button, Group, Paper, Text } from "@mantine/core";
import { useIsMutating } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { DecisionStop, MarkFailure, PickedResult, RunReport, useResultsBulk } from "../hooks/useResultsBulk";
import { decisionRefusal } from "../utils/decisionRefusal";
import { ASSET_CLASSIFICATIONS_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";
import ConfirmActionModal from "./ConfirmActionModal";
import ResultsDecisionModal from "./ResultsDecisionModal";

type Bulk = ReturnType<typeof useResultsBulk>;

/** A result that has left the catalog, or a classification that is gone or does not fit. */
const refusedAsStale = (error: unknown) => error instanceof ApiError && (error.status === 400 || error.status === 404);

/** Why a request ended a run. With no answer at all nothing is known of what it saved, and nothing is claimed. */
const causeOf = (error: unknown, t: TFunction, answered: () => string) =>
  error instanceof ApiError ? answered() : t("lineage.checks.bulk.noAnswer");

const markCause = ({ error, name }: MarkFailure, t: TFunction) =>
  causeOf(error, t, () =>
    refusedAsStale(error)
      ? t("lineage.checks.bulk.markFailed", { name, max: ASSET_CLASSIFICATIONS_MAX })
      : saveErrorMessage(error, t, { failedStatus: "common.error.saveFailedStatus", failed: "common.error.saveFailedNetwork" }),
  );

const decisionCause = ({ error }: DecisionStop, t: TFunction) => causeOf(error, t, () => decisionRefusal(error, t, "exempt"));

/** How a run ended that nobody was there to see. Its selection went with the page, so the words speak of the list only. */
function AwayReport({ report, onDismiss }: { report: RunReport; onDismiss: () => void }) {
  const { t } = useTranslation();
  const lines: string[] = [];
  if (report.kind === "mark" && report.failure) lines.push(markCause(report.failure, t));
  if (report.kind === "decide" && report.failure) {
    const { done, count } = report.failure;
    lines.push(decisionCause(report.failure, t), t("lineage.checks.bulk.awayStopped", { done, count }));
  }
  if (report.failure) lines.push(t("lineage.checks.bulk.awayList"));
  if (report.skipped > 0) lines.push(t("lineage.checks.bulk.skipped", { count: report.skipped }));
  return (
    <Alert
      color={report.failure ? "red" : "orange"}
      variant="light"
      title={t("lineage.checks.bulk.awayTitle")}
      withCloseButton
      closeButtonLabel={t("common.link.dismiss")}
      onClose={onDismiss}
    >
      {lines.join(" ")}
    </Alert>
  );
}

/**
 * The bar over the results to check while rows are ticked, the dialogs that ask before all of them are marked or said not to need
 * it, and what a run has to say afterwards. The selection is the page's: rows that are on screen, so a run is at most a page. While
 * an answer is awaited, of a row or of a run, nothing is started from here.
 */
export default function ResultsBulkBar({
  picked,
  bulk,
  onClear,
  keepFocus,
  toList,
  onRun,
}: {
  picked: ReadonlyArray<PickedResult>;
  bulk: Bulk;
  onClear: () => void;
  /** Told as the keyboard comes to what may leave the page under it. */
  keepFocus: () => void;
  /** Puts the keyboard on the list, where a dialog is closed and the button that opened it has gone. */
  toList: () => void;
  /** Called as a run starts; what it gives back is told which rows the run has settled. */
  onRun: () => (settled: (key: string) => boolean) => void;
}) {
  const { t } = useTranslation();
  const busy = useIsMutating() > 0;
  const count = picked.length;
  /** How many rows a dialog speaks of: what it was opened for, while it runs or fades out; else what is ticked, also none. */
  const spokenOf = (dialog: Bulk["marking"]) => (bulk.running || !dialog.opened ? count || (dialog.target ?? 0) : count);
  const close = (dialog: Bulk["marking"]) => () => {
    dialog.close();
    if (count === 0) toList();
  };

  const { markFailure, stopped } = bulk;
  // Asking again would be answered the same.
  const stale = markFailure !== null && refusedAsStale(markFailure.error);
  const markError = markFailure && {
    title: t("lineage.checks.bulk.markFailedTitle"),
    message: `${markCause(markFailure, t)} ${t(stale ? "lineage.checks.bulk.readAgain" : "lineage.checks.bulk.stillSelected")}`,
  };
  const stoppedMessage =
    stopped && `${decisionCause(stopped, t)} ${t("lineage.checks.bulk.stopped", { done: stopped.done, count: stopped.count })}`;

  return (
    <>
      {bulk.away.map(({ id, report, dismiss }) => (
        <div key={id} onFocus={keepFocus}>
          <AwayReport report={report} onDismiss={dismiss} />
        </div>
      ))}

      {/* In the page before anything is said in it: a status that appears with its text is easily missed. */}
      <div
        role="status"
        aria-live="polite"
        onFocus={keepFocus}
        style={bulk.left > 0 ? undefined : { marginTop: "calc(-1 * var(--mantine-spacing-md))" }}
      >
        {bulk.left > 0 && (
          <Alert
            color="orange"
            variant="light"
            role="note"
            withCloseButton
            closeButtonLabel={t("common.link.dismiss")}
            onClose={bulk.dismissLeft}
          >
            {t("lineage.checks.bulk.skipped", { count: bulk.left })}
          </Alert>
        )}
      </div>

      {count > 0 && (
        <Paper withBorder radius="md" p="sm" role="region" aria-label={t("assets.bulk.region")} onFocus={keepFocus}>
          <Group justify="space-between" gap="sm">
            <Text size="sm" fw={500} aria-live="polite">
              {t("assets.bulk.selected", { count })}
            </Text>
            <Group gap="xs">
              <Button size="xs" variant="default" onClick={() => bulk.openMark(count)} disabled={busy}>
                {t("lineage.checks.bulk.mark")}
              </Button>
              <Button size="xs" variant="default" onClick={() => bulk.openDecision(count)} disabled={busy}>
                {t("lineage.checks.bulk.lack")}
              </Button>
              <Button size="xs" variant="subtle" color="gray" onClick={onClear}>
                {t("assets.bulk.clear")}
              </Button>
            </Group>
          </Group>
        </Paper>
      )}

      <ConfirmActionModal
        opened={bulk.marking.opened}
        onClose={close(bulk.marking)}
        title={t("lineage.checks.bulk.markTitle")}
        message={t("lineage.checks.bulk.markBody", { count: spokenOf(bulk.marking) })}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("lineage.checks.bulk.mark")}
        confirmColor="hypatia"
        onConfirm={() => bulk.mark(picked, onRun())}
        loading={bulk.running}
        confirmDisabled={stale || spokenOf(bulk.marking) === 0}
        error={markError}
      />
      <ResultsDecisionModal
        opened={bulk.deciding.opened}
        count={spokenOf(bulk.deciding)}
        running={bulk.running}
        progress={bulk.progress}
        stopped={stoppedMessage}
        onClose={close(bulk.deciding)}
        onSubmit={(note) => bulk.decide(picked, note, onRun())}
      />
    </>
  );
}
