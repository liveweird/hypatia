import { useEffect, useRef, useState, type ReactNode } from "react";
import { Alert, Badge, Button, Group, Modal, Pill, Progress, Stack, Text } from "@mantine/core";
import type { TFunction } from "i18next";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssets } from "../api/assets";
import { listDatabases } from "../api/databases";
import { DECISION_LIMIT, RUN_LIMIT, type Suggestion } from "../api/suggestions";
import type { DecideAllPhase, RunScope } from "../hooks/useDecideAll";
import { pinName } from "../utils/pinName";
import { loadErrorMessage } from "../utils/saveError";
import { summarizeRun } from "../utils/suggestionRun";
import MarkedName from "./MarkedName";
import RejectReasonFields from "./RejectReasonFields";
import SuggestionOwnerChanges from "./SuggestionOwnerChanges";

/** The filters in force, one chip each: the status is always "waiting" and is not one of them. */
function useScopeChips(scope: RunScope): Array<{ key: string; label: string; value: ReactNode }> {
  const { t } = useTranslation();
  const { filters, table, asset, client, linkFrom, linkTo } = scope;
  const databases = useQuery({
    queryKey: ["databases", "options"],
    queryFn: () => listDatabases({ page: 1, pageSize: 100, sort: "name" }),
    enabled: filters.databaseId !== undefined,
  });
  const schemas = useQuery({
    queryKey: ["assets", "schemaOptions", filters.databaseId ?? null],
    queryFn: () => listAssets({ page: 1, pageSize: 100, sort: "name", kind: "SCHEMA", databaseId: filters.databaseId }),
    enabled: filters.schemaId !== undefined && filters.databaseId !== undefined,
  });
  const chips: Array<{ key: string; label: string; value: ReactNode }> = [];
  if (filters.q) chips.push({ key: "q", label: t("suggestions.filter.text"), value: <MarkedName text={filters.q} /> });
  if (filters.kind) chips.push({ key: "kind", label: t("suggestions.filter.kind"), value: t(`suggestions.kind.${filters.kind}`) });
  if (filters.condition) {
    chips.push({ key: "condition", label: t("suggestions.filter.condition"), value: t(`suggestions.condition.${filters.condition}`) });
  }
  if (filters.databaseId !== undefined) {
    const name = databases.data?.items.find((item) => item.id === filters.databaseId)?.name;
    chips.push({ key: "database", label: t("catalog.kind.DATABASE"), value: <MarkedName text={name ?? `#${filters.databaseId}`} /> });
  }
  if (filters.schemaId !== undefined) {
    const name = schemas.data?.items.find((item) => item.id === filters.schemaId)?.name;
    chips.push({ key: "schema", label: t("catalog.kind.SCHEMA"), value: <MarkedName text={name ?? `#${filters.schemaId}`} /> });
  }
  if (table) chips.push({ key: "table", label: t("suggestions.pin.table").replace(/:$/, ""), value: <MarkedName text={pinName(table)} /> });
  if (asset) chips.push({ key: "asset", label: t("suggestions.pin.asset").replace(/:$/, ""), value: <MarkedName text={pinName(asset)} /> });
  if (client) chips.push({ key: "key", label: t("suggestions.pin.key").replace(/:$/, ""), value: <MarkedName text={pinName(client)} /> });
  if (linkFrom) chips.push({ key: "linkFrom", label: t("suggestions.pin.linkFrom").replace(/:$/, ""), value: <MarkedName text={pinName(linkFrom)} /> });
  if (linkTo) chips.push({ key: "linkTo", label: t("suggestions.pin.linkTo").replace(/:$/, ""), value: <MarkedName text={pinName(linkTo)} /> });
  if (filters.linkKind) {
    chips.push({ key: "linkKind", label: t("suggestions.pin.linkKind").replace(/:$/, ""), value: t(`catalog.link.${filters.linkKind}`) });
  }
  if (filters.linkAction) {
    chips.push({ key: "linkAction", label: t("suggestions.pin.linkAction").replace(/:$/, ""), value: t(`suggestions.linkAction.${filters.linkAction}`) });
  }
  return chips;
}

/**
 * The dialog of "decide all that were found" (`useDecideAll`): while the rows load, then what a decision would do with exactly the
 * rows that were loaded (how many of each kind, how many an approval would leave because they need a closer look, which filters are
 * in force, how many long texts nobody opened in full, which rows can change an owner) with approve or reject, then the progress of the batches with Stop. Mounted
 * while there is a phase, so the reason of a rejection starts empty. The focus moves to the dialog's text at every step.
 */
export default function SuggestionDecideAllDialog({
  phase,
  wasOpened,
  onClose,
  onApprove,
  onReject,
  onRefusalEdited,
  onStop,
}: {
  phase: DecideAllPhase;
  /** Whether a row's cut text was ever opened in the list. */
  wasOpened: (row: Suggestion) => boolean;
  onClose: () => void;
  onApprove: () => void;
  onReject: (reason: string | null) => void;
  onRefusalEdited: () => void;
  onStop: () => void;
}) {
  const { t, i18n } = useTranslation();
  const format = (count: number) => count.toLocaleString(i18n.language);
  const [rejecting, setRejecting] = useState(false);
  const [reason, setReason] = useState("");
  const body = useRef<HTMLDivElement>(null);
  const refused = phase.name === "review" && phase.refused !== null;
  const inReasonStep = rejecting || refused;

  // Every step has new words: the focus goes to them (the reason field in the rejecting step), and not on every tick of the progress.
  // Once the last batch is answered there is no Stop any more: the focus moves to the text, which says the lists are refreshed.
  const finishing = phase.name === "running" && phase.progress.done;
  const step = phase.name === "review" ? (inReasonStep ? "reason" : "review") : finishing ? "refreshing" : phase.name;
  useEffect(() => {
    if (step === "loading") return; // the dialog opens on its Cancel button
    const target = step === "reason" ? body.current?.querySelector<HTMLElement>("input") : body.current;
    target?.focus();
  }, [step]);

  const running = phase.name === "running";
  return (
    <Modal
      opened
      onClose={onClose}
      title={titleOf(phase, t, format)}
      centered
      closeOnEscape={!running}
      closeOnClickOutside={false}
      withCloseButton={!running}
    >
      <Stack gap="md" ref={body} tabIndex={-1} style={{ outline: "none" }}>
        {phase.name === "loading" && (
          <>
            <Text size="sm" role="status" aria-live="polite">
              {t("suggestions.all.loading", { loaded: format(phase.loaded), total: format(phase.total) })}
            </Text>
            <Progress value={phase.total > 0 ? (phase.loaded / phase.total) * 100 : 0} aria-hidden />
            <Group justify="flex-end">
              <Button variant="default" onClick={onClose} data-autofocus>
                {t("common.action.cancel")}
              </Button>
            </Group>
          </>
        )}

        {phase.name === "failed" && (
          <>
            <Alert color="red" variant="light" title={t("suggestions.all.failedTitle")}>
              {loadErrorMessage(phase.error, t)} {t("suggestions.all.failedNothing")}
            </Alert>
            <Group justify="flex-end">
              <Button variant="default" onClick={onClose}>
                {t("common.action.close")}
              </Button>
            </Group>
          </>
        )}

        {phase.name === "review" && (
          <Review
            phase={phase}
            wasOpened={wasOpened}
            rejecting={inReasonStep}
            reason={reason}
            format={format}
            onReason={setReason}
            onReject={() => setRejecting(true)}
            onBack={() => {
              setRejecting(false);
              onRefusalEdited();
            }}
            onClose={onClose}
            onApprove={onApprove}
            onSubmitReject={() => onReject(reason.trim() || null)}
            onRefusalEdited={onRefusalEdited}
          />
        )}

        {phase.name === "running" && (
          <>
            <Text size="sm" role="status" aria-live="polite">
              {finishing
                ? t("suggestions.all.refreshing", { sent: format(phase.progress.sent), of: format(phase.progress.of) })
                : t("suggestions.all.progress", {
                    batch: format(Math.min(phase.progress.batch, phase.progress.batches)),
                    batches: format(phase.progress.batches),
                    sent: format(phase.progress.sent),
                    of: format(phase.progress.of),
                  })}
            </Text>
            <Progress value={phase.progress.of > 0 ? (phase.progress.sent / phase.progress.of) * 100 : 0} aria-hidden />
            {!finishing && (
              <>
                <Text size="xs" c="dimmed">
                  {t("suggestions.all.runningNote")}
                </Text>
                <Group justify="flex-end">
                  <Button variant="default" onClick={onStop} disabled={phase.stopping}>
                    {t(phase.stopping ? "suggestions.all.stopping" : "suggestions.all.stop")}
                  </Button>
                </Group>
              </>
            )}
          </>
        )}
      </Stack>
    </Modal>
  );
}

function titleOf(phase: DecideAllPhase, t: TFunction, format: (count: number) => string): string {
  switch (phase.name) {
    case "loading":
    case "failed":
      return t("suggestions.all.titleLoading");
    case "review":
      return t("suggestions.all.title", { formatted: format(phase.found.rows.length) });
    case "running":
      return t(phase.kind === "approve" ? "suggestions.all.approving" : "suggestions.all.rejecting");
  }
}

function Review({
  phase,
  wasOpened,
  rejecting,
  reason,
  format,
  onReason,
  onReject,
  onBack,
  onClose,
  onApprove,
  onSubmitReject,
  onRefusalEdited,
}: {
  phase: Extract<DecideAllPhase, { name: "review" }>;
  wasOpened: (row: Suggestion) => boolean;
  rejecting: boolean;
  reason: string;
  format: (count: number) => string;
  onReason: (reason: string) => void;
  onReject: () => void;
  onBack: () => void;
  onClose: () => void;
  onApprove: () => void;
  onSubmitReject: () => void;
  onRefusalEdited: () => void;
}) {
  const { t } = useTranslation();
  const { rows, more } = phase.found;
  const summary = summarizeRun(rows, wasOpened);
  const chips = useScopeChips(phase.scope);

  if (rows.length === 0) {
    return (
      <>
        <Text size="sm">{t("suggestions.all.nothing")}</Text>
        <Group justify="flex-end">
          <Button variant="default" onClick={onClose} data-autofocus>
            {t("common.action.close")}
          </Button>
        </Group>
      </>
    );
  }

  if (rejecting) {
    return (
      <form
        onSubmit={(event) => {
          event.preventDefault();
          onSubmitReject();
        }}
      >
        <Stack gap="md">
          <Text size="sm">
            {t("suggestions.all.rejectAll", { count: rows.length, formatted: format(rows.length) })}{" "}
            {t("suggestions.all.batches", { limit: DECISION_LIMIT })}
          </Text>
          <RejectReasonFields rows={rows} reason={reason} onReason={onReason} error={phase.refused} onEdited={onRefusalEdited} />
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={onBack}>
              {t("suggestions.all.back")}
            </Button>
            <Button type="submit" color="red">
              {t("suggestions.all.rejectSubmit", { count: rows.length, formatted: format(rows.length) })}
            </Button>
          </Group>
        </Stack>
      </form>
    );
  }

  return (
    <>
      <Text size="sm">{t("suggestions.all.found", { count: rows.length, formatted: format(rows.length) })}</Text>
      <Group gap={6} role="group" aria-label={t("suggestions.all.byKind")}>
        {summary.byKind.map(([kind, count]) => (
          <Badge key={kind} variant="light" color="gray" tt="none">
            {t(`suggestions.kind.${kind}`)}: {format(count)}
          </Badge>
        ))}
      </Group>
      {more > 0 && (
        <Alert color="orange" variant="light" py={6}>
          {t("suggestions.all.limit", {
            found: format(rows.length + more),
            limit: format(RUN_LIMIT),
            more: format(more),
          })}
        </Alert>
      )}
      <Stack gap={4}>
        <Text size="sm" fw={500}>
          {chips.length > 0 ? t("suggestions.all.filters") : t("suggestions.all.noFilters")}
        </Text>
        {chips.length > 0 && (
          <Group gap={6} role="list" aria-label={t("suggestions.all.filters")}>
            {chips.map(({ key, label, value }) => (
              <Pill key={key} role="listitem">
                {label}: {value}
              </Pill>
            ))}
          </Group>
        )}
      </Stack>
      <Text size="sm">{t("suggestions.all.ready", { count: summary.ready, formatted: format(summary.ready) })}</Text>
      {summary.needsLook > 0 && (
        <Alert color="orange" variant="light" py={6}>
          {t("suggestions.all.needsLook", { count: summary.needsLook, formatted: format(summary.needsLook) })}
        </Alert>
      )}
      {summary.unread > 0 && (
        <Alert color="orange" variant="light" py={6}>
          {t("suggestions.all.unread", { count: summary.unread, formatted: format(summary.unread) })}
        </Alert>
      )}
      <SuggestionOwnerChanges changing={summary.ownerChanging} together={summary.ownerTogether} differing={summary.ownerDiffering} />
      <Text size="xs" c="dimmed">
        {t("suggestions.all.batches", { limit: DECISION_LIMIT })}{" "}
        {t("suggestions.all.late")}
      </Text>
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} data-autofocus>
          {t("common.action.cancel")}
        </Button>
        <Button variant="default" onClick={onReject}>
          {t("suggestions.all.reject", { count: rows.length, formatted: format(rows.length) })}
        </Button>
        <Button color="teal" onClick={onApprove} disabled={summary.ready === 0}>
          {t("suggestions.all.approve", { count: summary.ready, formatted: format(summary.ready) })}
        </Button>
      </Group>
    </>
  );
}
