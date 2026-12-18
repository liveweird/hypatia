import { useState } from "react";
import { Link as RouterLink, useLocation, useNavigate } from "react-router-dom";
import { Alert, Anchor, Group, Menu, Select, Stack, Table, Text, Button } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { keepPreviousData, useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconDatabase, IconPencil, IconPlayerPlay, IconPlus, IconTrash } from "@tabler/icons-react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { DATABASE_ENGINES, deleteDatabase, listDatabases, startSync, type Database, type DatabaseEngine } from "../api/databases";
import { isAdmin } from "../api/session";
import ClearableTextInput from "../components/ClearableTextInput";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import DataTable from "../components/DataTable";
import DatabaseFormModal from "../components/DatabaseFormModal";
import EmptyState from "../components/EmptyState";
import FilterPanel from "../components/FilterPanel";
import HintedBadge from "../components/HintedBadge";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import RowActionsMenu from "../components/RowActionsMenu";
import SortHeader from "../components/SortHeader";
import SyncRunBadge from "../components/SyncRunBadge";
import TableLoadingRow from "../components/TableLoadingRow";
import TimeAgo from "../components/TimeAgo";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { useModalTarget } from "../hooks/useModalTarget";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { FILTER_TEXT_MAX_LENGTH, isFilterText, isOneOfOrNull, useStoredState } from "../hooks/useStoredState";
import { worstExpiry } from "../utils/certificateExpiry";
import { invalidateAfterImport } from "../utils/importInvalidation";
import { loadErrorMessage, saveErrorMessage, unreadableConnectionKey } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const SORT_FIELDS = ["name", "engine"] as const;
type SortField = (typeof SORT_FIELDS)[number];
const SETTINGS_KEY = "databases";

function connectionText(database: Database, t: TFunction) {
  if (database.connection) return `${database.connection.host}:${database.connection.port}`;
  return t(database.hasConnection ? "databases.connectionSet" : "databases.schemaDocumentOnly");
}

/** A trusted certificate of the connection has run out or runs out within a month, which an administrator is the only one to see. */
function CertificateMark({ expiry }: { expiry: "expired" | "soon" | null }) {
  const { t } = useTranslation();
  if (expiry === null) return null;
  return (
    <HintedBadge
      size="sm"
      color={expiry === "expired" ? "red" : "orange"}
      label={t(expiry === "expired" ? "databases.certificateExpired" : "databases.certificateSoon")}
      hint={t(expiry === "expired" ? "databases.certificateExpiredHint" : "databases.certificateSoonHint")}
      tabStop={false}
    />
  );
}

export default function Databases() {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const location = useLocation();
  const admin = isAdmin();
  const [q, setQ] = useStoredState(`${SETTINGS_KEY}.filter.q`, "", isFilterText);
  const [engine, setEngine] = useStoredState<DatabaseEngine | null>(
    `${SETTINGS_KEY}.filter.engine`,
    null,
    isOneOfOrNull(DATABASE_ENGINES),
  );
  const [debouncedQ] = useDebouncedValue(q.trim(), 300);
  const activeFilterCount = (q.trim() ? 1 : 0) + (engine ? 1 : 0);
  // The empty overview sends an administrator here to add the first database.
  const form = useModalTarget<{ database: Database | null }>(
    admin && (location.state as { openCreate?: boolean } | null)?.openCreate ? { database: null } : null,
  );
  const [importTarget, setImportTarget] = useState<string | null>(null);
  // The moment the list was opened: a page left open does not turn a mark on by itself, a reload does.
  const [now] = useState(() => Date.now());

  const { page, setPage, pageSize, setPageSize, sortField, sortDir, sortParam, toggleSort } =
    usePagedSort<SortField>("name", [debouncedQ, engine], { key: SETTINGS_KEY, sortFields: SORT_FIELDS });

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["databases", "list", page, pageSize, sortParam, debouncedQ, engine],
    queryFn: () =>
      listDatabases({ page, pageSize, sort: sortParam, q: debouncedQ || undefined, engine: engine ?? undefined }),
    placeholderData: keepPreviousData,
  });

  useLastPageFallback(data, { page, pageSize, setPage });

  const deleteConfirm = useDeleteConfirm<Database>({
    mutationFn: (row) => deleteDatabase(row.id),
    onSuccess: () => invalidateAfterImport(queryClient),
    successMessage: t("databases.toast.deleted"),
  });

  const importNow = useMutation({
    mutationFn: (database: Database) => startSync(database.id, false),
    onMutate: (database) => setImportTarget(database.name),
    onSuccess: (run, database) => {
      showSuccessToast(t("databases.toast.importStarted"));
      void queryClient.invalidateQueries({ queryKey: ["databases"] });
      navigate(`/databases/${database.id}`, { state: { runId: run.id } });
    },
  });

  const columnCount = admin ? 8 : 7;
  const total = data?.total ?? 0;

  return (
    <Stack gap="md">
      <PageHeader
        title={t("databases.title")}
        description={t("databases.subtitle")}
        actions={
          admin && (
            <Button leftSection={<IconPlus size={16} />} onClick={() => form.open({ database: null })}>
              {t("databases.new")}
            </Button>
          )
        }
      />

      <FilterPanel activeFilterCount={activeFilterCount} storageKey={SETTINGS_KEY}>
        <ClearableTextInput
          label={t("common.field.name")}
          value={q}
          onChange={setQ}
          clearLabel={t("common.filter.clearName")}
          maxLength={FILTER_TEXT_MAX_LENGTH}
        />
        <Select
          label={t("databases.engine")}
          placeholder={t("common.state.any")}
          data={DATABASE_ENGINES.map((value) => ({ value, label: t(`catalog.engine.${value}`) }))}
          value={engine}
          onChange={(value) => setEngine(value as DatabaseEngine | null)}
          clearable
          clearButtonProps={{ "aria-label": t("databases.clearEngine") }}
        />
      </FilterPanel>

      {isError && (
        <Alert color="red" variant="light" title={t("databases.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}
      {importNow.isError && (
        <Alert color="red" variant="light" title={t("databases.importFailed", { name: importTarget })}>
          {saveErrorMessage(importNow.error, t, {
            forbidden: "databases.error.permission",
            notFound: "databases.error.gone",
            conflict: unreadableConnectionKey(importNow.error) ?? "databases.error.cannotImport",
            tooManyRequests: "databases.error.tooManyImports",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })}
        </Alert>
      )}

      <Table.ScrollContainer minWidth={860}>
        <DataTable label={t("databases.title")}>
          <Table.Thead>
            <Table.Tr>
              <SortHeader field="name" label={t("common.field.name")} activeField={sortField} activeDir={sortDir} onToggle={toggleSort} />
              <SortHeader field="engine" label={t("databases.engine")} activeField={sortField} activeDir={sortDir} onToggle={toggleSort} />
              <Table.Th>{t("databases.connection")}</Table.Th>
              <Table.Th ta="right">{t("databases.schemas")}</Table.Th>
              <Table.Th ta="right">{t("databases.tables")}</Table.Th>
              <Table.Th ta="right">{t("databases.columns")}</Table.Th>
              <Table.Th>{t("databases.lastImport")}</Table.Th>
              {admin && <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />}
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isLoading && !data ? (
              <TableLoadingRow colSpan={columnCount} />
            ) : data && data.items.length > 0 ? (
              data.items.map((database) => (
                <Table.Tr key={database.id}>
                  <Table.Td>
                    <Anchor component={RouterLink} to={`/databases/${database.id}`} size="sm" fw={500}>
                      {database.name}
                    </Anchor>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm">{t(`catalog.engine.${database.engine}`)}</Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c={database.hasConnection ? undefined : "dimmed"} style={{ overflowWrap: "anywhere" }}>
                      {connectionText(database, t)}
                    </Text>
                    <CertificateMark expiry={worstExpiry(database.connection, now)} />
                  </Table.Td>
                  <Table.Td ta="right">{database.counts.schemas.toLocaleString(i18n.language)}</Table.Td>
                  <Table.Td ta="right">{database.counts.tables.toLocaleString(i18n.language)}</Table.Td>
                  <Table.Td ta="right">{database.counts.columns.toLocaleString(i18n.language)}</Table.Td>
                  <Table.Td>
                    {database.lastSync ? (
                      <Group gap="xs" wrap="nowrap">
                        <TimeAgo at={database.lastSync.startedAt} />
                        <SyncRunBadge run={database.lastSync} />
                      </Group>
                    ) : (
                      <Text size="sm" c="dimmed">
                        {t("databases.neverImported")}
                      </Text>
                    )}
                  </Table.Td>
                  {admin && (
                    <Table.Td style={{ width: 1 }} ta="right">
                      <RowActionsMenu label={t("common.table.operationsAria", { name: database.name })}>
                        <Menu.Item
                          leftSection={<IconPencil size={14} />}
                          onClick={() => form.open({ database })}
                          aria-label={t("common.action.editAria", { name: database.name })}
                        >
                          {t("common.action.edit")}
                        </Menu.Item>
                        {database.hasConnection && (
                          <Menu.Item
                            leftSection={<IconPlayerPlay size={14} />}
                            onClick={() => importNow.mutate(database)}
                            aria-label={t("databases.importNowAria", { name: database.name })}
                          >
                            {t("databases.importNow")}
                          </Menu.Item>
                        )}
                        <Menu.Divider />
                        <Menu.Item
                          color="red"
                          leftSection={<IconTrash size={14} />}
                          onClick={() => deleteConfirm.requestDelete(database)}
                          aria-label={t("common.action.deleteAria", { name: database.name })}
                        >
                          {t("common.action.delete")}
                        </Menu.Item>
                      </RowActionsMenu>
                    </Table.Td>
                  )}
                </Table.Tr>
              ))
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={columnCount}>
                  <EmptyState icon={IconDatabase} label={t(activeFilterCount > 0 ? "databases.noMatches" : "databases.empty")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>

      <PaginationBar total={total} page={page} pageSize={pageSize} onPageChange={setPage} onPageSizeChange={setPageSize} />

      {/* Kept mounted and toggled, so closing returns the focus to the button that opened it. */}
      {admin && <DatabaseFormModal opened={form.opened} database={form.target?.database ?? null} onClose={form.close} />}

      <ConfirmDeleteModal
        confirm={deleteConfirm}
        title={t("databases.deleteTitle")}
        errorTitle={t("databases.deleteFailed")}
        errorMessage={(err) =>
          saveErrorMessage(err, t, {
            forbidden: "databases.error.permission",
            notFound: "databases.error.gone",
            conflict: "databases.error.importRunning",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
        body={(target) => (
          <>
            {t("databases.deleteBody", { name: target.name })} {t("databases.deleteMetadata")}
          </>
        )}
      />
    </Stack>
  );
}
