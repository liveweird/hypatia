import { useEffect } from "react";
import { Alert, Badge, Code, Drawer, Group, Stack, Table, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { getSyncRun, type SyncChange, type SyncRunDetail } from "../api/databases";
import { loadErrorMessage } from "../utils/saveError";
import { keyboardScroll } from "../utils/keyboardScroll";
import {
  CHANGE_ACTIONS,
  CHANGED_FIELD_KEYS,
  PROBLEM_KEYS,
  SYNC_SOURCE_KEYS,
  changeDetails,
} from "../utils/databaseVocabulary";
import DataTable from "./DataTable";
import LoadingBlock from "./LoadingBlock";
import SyncRunBadge from "./SyncRunBadge";
import TimeAgo from "./TimeAgo";

const POLL_MILLIS = 1500;
const SUMMARY_ROWS = ["added", "removed", "restored", "renamed", "changed"] as const;
const SUMMARY_COLUMNS = ["schemas", "tables", "columns"] as const;

/**
 * One import: its outcome and, once it succeeded, what it counted and the changes it made. One that is still going or failed
 * has nothing to say about the schema, so only its state and its problem show. A run that is still going is read again every
 * 1.5 s until it ends; `justStarted` marks the run this person began, whose end is reported to `onImportFinished` (the
 * page refreshes the catalog views, once per run).
 */
export default function SyncRunDrawer({
  databaseId,
  runId,
  justStarted,
  onImportFinished,
  onClose,
}: {
  databaseId: number;
  runId: number | null;
  justStarted: boolean;
  onImportFinished: (runId: number) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["databases", databaseId, "run", runId],
    queryFn: () => getSyncRun(databaseId, runId as number),
    enabled: runId !== null,
    refetchInterval: (query) => (query.state.data?.run.status === "RUNNING" ? POLL_MILLIS : false),
  });
  const status = data?.run.status;
  useEffect(() => {
    if (justStarted && runId !== null && status && status !== "RUNNING") onImportFinished(runId);
  }, [justStarted, runId, status, onImportFinished]);

  return (
    <Drawer opened={runId !== null} onClose={onClose} position="right" size="xl" title={t("databases.run.title")}>
      {isLoading ? (
        <LoadingBlock />
      ) : isError ? (
        <Alert color="red" variant="light" title={t("databases.run.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      ) : data ? (
        <RunBody detail={data} />
      ) : null}
    </Drawer>
  );
}

function startedKey(run: SyncRunDetail["run"]): ParseKeys {
  if (run.scheduled) return "databases.run.scheduledBy";
  return run.startedByAgent ? "databases.run.startedByAgent" : "databases.run.startedBy";
}

function RunBody({ detail }: { detail: SyncRunDetail }) {
  const { t, i18n } = useTranslation();
  const number = (value: number) => value.toLocaleString(i18n.language);
  const { run, changes, changesTotal } = detail;
  return (
    <Stack gap="md">
      <Group gap="sm" wrap="wrap">
        <SyncRunBadge run={run} explained />
        <Text size="sm" c="dimmed">
          {t(SYNC_SOURCE_KEYS[run.source])}
        </Text>
      </Group>
      <Text size="sm">
        {t(startedKey(run), { name: run.startedByName })}{" "}
        <TimeAgo at={run.startedAt} />
        {run.finishedAt !== null && (
          <>
            {" · "}
            {t("databases.run.finished")} <TimeAgo at={run.finishedAt} />
          </>
        )}
      </Text>

      {run.status === "RUNNING" && (
        <Alert color="gray" variant="light" role="status">
          {t("databases.run.running")}
        </Alert>
      )}
      {run.status === "FAILED" && (
        <Alert color="red" variant="light" title={t("databases.run.failedTitle")}>
          {run.problem ? t(PROBLEM_KEYS[run.problem]) : t("databases.problem.FAILED")}
          {run.problemDetail && <Text size="sm">{run.problemDetail}</Text>}
        </Alert>
      )}
      {run.status === "SUCCEEDED" && run.summary.sampled && (
        <Alert color="orange" variant="light" title={t("databases.run.sampled")}>
          {t("databases.run.sampledBody")}
        </Alert>
      )}
      {run.preview && run.status !== "FAILED" && (
        <Text size="sm" c="dimmed">
          {t("databases.run.previewNote")}
        </Text>
      )}

      {run.status === "SUCCEEDED" && (
        <>
          <DataTable label={t("databases.run.summary")}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("databases.run.summary")}</Table.Th>
                {SUMMARY_COLUMNS.map((column) => (
                  <Table.Th key={column} ta="right">
                    {t(`databases.run.count.${column}`)}
                  </Table.Th>
                ))}
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {SUMMARY_ROWS.map((row) => (
                <Table.Tr key={row}>
                  <Table.Td>{t(`databases.run.row.${row}`)}</Table.Td>
                  {SUMMARY_COLUMNS.map((column) => (
                    <Table.Td key={column} ta="right">
                      {number(run.summary[row][column])}
                    </Table.Td>
                  ))}
                </Table.Tr>
              ))}
            </Table.Tbody>
          </DataTable>
          <Text size="sm">
            {t("databases.run.links", {
              added: number(run.summary.linksAdded),
              removed: number(run.summary.linksRemoved),
            })}
          </Text>

          <Stack gap="xs">
            <Text fw={600}>{t("databases.run.changes")}</Text>
            {changes.length === 0 ? (
              <Text size="sm" c="dimmed">
                {t("databases.run.noChanges")}
              </Text>
            ) : (
              <Table.ScrollContainer minWidth={560} scrollAreaProps={keyboardScroll(t("databases.run.changes"))}>
                <DataTable label={t("databases.run.changes")}>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>{t("databases.run.column.action")}</Table.Th>
                      <Table.Th>{t("databases.run.column.what")}</Table.Th>
                      <Table.Th>{t("databases.run.column.details")}</Table.Th>
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {changes.map((change, index) => (
                      <ChangeRow key={`${index}:${change.action}:${change.path}`} change={change} />
                    ))}
                  </Table.Tbody>
                </DataTable>
              </Table.ScrollContainer>
            )}
            {changesTotal > changes.length && (
              <Text size="sm" c="dimmed">
                {t("databases.run.truncated", { shown: number(changes.length), count: changesTotal, total: number(changesTotal) })}
              </Text>
            )}
          </Stack>
        </>
      )}
    </Stack>
  );
}

function ChangeRow({ change }: { change: SyncChange }) {
  const { t } = useTranslation();
  const action = CHANGE_ACTIONS[change.action];
  return (
    <Table.Tr>
      <Table.Td>
        <Badge size="sm" color={action.color} tt="none">
          {t(action.label)}
        </Badge>
      </Table.Td>
      <Table.Td>
        <Text size="xs" c="dimmed">
          {t(`catalog.kind.${change.kind}`)}
        </Text>
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {change.path}
        </Text>
      </Table.Td>
      <Table.Td>
        <ChangeDetails change={change} />
      </Table.Td>
    </Table.Tr>
  );
}

function ChangeDetails({ change }: { change: SyncChange }) {
  const { t, i18n } = useTranslation();
  if (change.action === "CHANGED" || change.action === "RENAMED") {
    return (
      <Stack gap={2}>
        {changeDetails(change.details).map((entry) => {
          const label = entry.field in CHANGED_FIELD_KEYS ? t(CHANGED_FIELD_KEYS[entry.field]) : entry.field;
          return (
            <Text key={entry.field} size="sm" style={{ overflowWrap: "anywhere" }}>
              <Text span fw={500}>
                {label}
              </Text>
              {": "}
              {entry.type === "change" && (
                <>
                  <Code>{entry.from ?? "—"}</Code> → <Code>{entry.to ?? "—"}</Code>
                </>
              )}
              {entry.type === "list" && (
                <>
                  {entry.added.length > 0 && <Text span c="teal">{t("databases.run.added", { list: entry.added.join(", ") })}</Text>}
                  {entry.added.length > 0 && entry.removed.length > 0 && " "}
                  {entry.removed.length > 0 && <Text span c="orange">{t("databases.run.removed", { list: entry.removed.join(", ") })}</Text>}
                </>
              )}
              {entry.type === "named" && t("databases.run.tooLong")}
            </Text>
          );
        })}
      </Stack>
    );
  }
  const { tables, columns } = change.details;
  // The server sends the counts as text; a number reads with the language's grouping.
  const count = (value: string) => (value.trim() !== "" && Number.isFinite(Number(value)) ? Number(value).toLocaleString(i18n.language) : value);
  if (tables === undefined && columns === undefined) return null;
  return (
    <Text size="sm" c="dimmed">
      {[
        tables !== undefined && t("databases.run.withTables", { n: count(tables) }),
        columns !== undefined && t("databases.run.withColumns", { n: count(columns) }),
      ]
        .filter(Boolean)
        .join(" · ")}
    </Text>
  );
}
