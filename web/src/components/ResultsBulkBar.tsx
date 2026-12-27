import { Alert, Button, Group, Paper, Text } from "@mantine/core";
import { useIsMutating } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import type { PickedResult, useResultsBulk } from "../hooks/useResultsBulk";
import { ASSET_CLASSIFICATIONS_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";
import ConfirmActionModal from "./ConfirmActionModal";
import ResultsDecisionModal from "./ResultsDecisionModal";

/** The most rows one run settles: each decision is a request of its own, a line in a history and an audit event. */
const RESULTS_BULK_LIMIT = 100;

type Bulk = ReturnType<typeof useResultsBulk>;

/**
 * The bar over the results to check while rows are ticked, the dialogs that ask before all of them are marked or said not to need
 * it, and what a run has to say afterwards. The selection is the page's. While a row's own answer is awaited nothing is started
 * from here, as no row can be answered while a run is under way.
 */
export default function ResultsBulkBar({
  picked,
  bulk,
  onClear,
  keepFocus,
  onRun,
}: {
  picked: ReadonlyArray<PickedResult>;
  bulk: Bulk;
  onClear: () => void;
  /** Told as a button is pressed that takes itself off the page. */
  keepFocus: () => void;
  /** Called as a run starts; what it gives back is told which rows the run has settled. */
  onRun: () => (settled: (key: string) => boolean) => void;
}) {
  const { t } = useTranslation();
  const rowAtWork = useIsMutating() > 0;
  const count = picked.length;
  const tooMany = count > RESULTS_BULK_LIMIT;
  const off = tooMany || rowAtWork;

  const { markFailure } = bulk;
  // A result that has left the catalog, or a classification that is gone or does not fit: asking again is answered the same.
  const stale = markFailure?.error instanceof ApiError && (markFailure.error.status === 400 || markFailure.error.status === 404);
  const markError = markFailure && {
    title: t("lineage.checks.bulk.markFailedTitle"),
    message: stale
      ? t("lineage.checks.bulk.markFailed", { name: markFailure.name, max: ASSET_CLASSIFICATIONS_MAX })
      : `${saveErrorMessage(markFailure.error, t, {
          failedStatus: "common.error.saveFailedStatus",
          failed: "common.error.saveFailedNetwork",
        })} ${t("lineage.checks.bulk.stillSelected")}`,
  };

  return (
    <>
      {/* In the page before anything is said in it: a status that appears with its text is easily missed. */}
      <div role="status" aria-live="polite" style={bulk.left > 0 ? undefined : { marginTop: "calc(-1 * var(--mantine-spacing-md))" }}>
        {bulk.left > 0 && (
          <Alert
            color="orange"
            variant="light"
            role="note"
            withCloseButton
            closeButtonLabel={t("common.link.dismiss")}
            onClose={() => {
              keepFocus();
              bulk.dismissLeft();
            }}
          >
            {t("lineage.checks.bulk.skipped", { count: bulk.left })}
          </Alert>
        )}
      </div>

      {count > 0 && (
        <Paper withBorder radius="md" p="sm" role="region" aria-label={t("assets.bulk.region")}>
          <Group justify="space-between" gap="sm">
            <Text size="sm" fw={500} aria-live="polite">
              {t("assets.bulk.selected", { count })}
            </Text>
            <Group gap="xs">
              <Button size="xs" variant="default" onClick={() => bulk.openMark(count)} disabled={off}>
                {t("lineage.checks.bulk.mark")}
              </Button>
              <Button size="xs" variant="default" onClick={() => bulk.openDecision(count)} disabled={off}>
                {t("lineage.checks.bulk.lack")}
              </Button>
              <Button
                size="xs"
                variant="subtle"
                color="gray"
                onClick={() => {
                  keepFocus();
                  onClear();
                }}
              >
                {t("assets.bulk.clear")}
              </Button>
            </Group>
          </Group>
          {tooMany && (
            <Alert color="orange" variant="light" mt="sm">
              {t("lineage.checks.bulk.tooMany", { limit: RESULTS_BULK_LIMIT })}
            </Alert>
          )}
        </Paper>
      )}

      <ConfirmActionModal
        opened={bulk.marking.opened}
        onClose={bulk.marking.close}
        title={t("lineage.checks.bulk.markTitle")}
        // As the dialog fades out after a run nothing is selected any more: it goes on saying what it was opened for.
        message={t("lineage.checks.bulk.markBody", { count: count || (bulk.marking.target ?? 0) })}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("lineage.checks.bulk.mark")}
        confirmColor="hypatia"
        onConfirm={() => void bulk.mark(picked, onRun())}
        loading={bulk.running}
        confirmDisabled={stale}
        error={markError}
      />
      <ResultsDecisionModal
        opened={bulk.deciding.opened}
        count={count || (bulk.deciding.target ?? 0)}
        running={bulk.running}
        progress={bulk.progress}
        stopped={bulk.stopped}
        onClose={bulk.deciding.close}
        onSubmit={(note) => void bulk.decide(picked, note, onRun())}
      />
    </>
  );
}
