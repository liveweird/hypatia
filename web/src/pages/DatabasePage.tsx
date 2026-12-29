import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { Link as RouterLink, useLocation, useParams } from "react-router-dom";
import { Alert, Anchor, Badge, Button, Group, List, Paper, Stack, Table, Text, Title } from "@mantine/core";
import { keepPreviousData, useMutation, useQuery, useQueryClient, type UseMutationResult } from "@tanstack/react-query";
import {
  IconEye,
  IconFileImport,
  IconPencil,
  IconPlayerPlay,
  IconPlugConnected,
  IconBinaryTree,
  IconHistory,
} from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { getAsset, type Asset } from "../api/assets";
import {
  getDatabase,
  listSyncRuns,
  startSync,
  testConnection,
  type ConnectionTest,
  type Database,
  type TrustedCertificate,
} from "../api/databases";
import { isAdmin } from "../api/session";
import { AssetOwnerView } from "../components/AssetOwner";
import CertificateFacts from "../components/CertificateFacts";
import ClassificationBadges from "../components/ClassificationBadges";
import DataTable from "../components/DataTable";
import DatabaseFormModal from "../components/DatabaseFormModal";
import EmptyState from "../components/EmptyState";
import LoadingBlock from "../components/LoadingBlock";
import MarkdownView from "../components/MarkdownView";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import PresentedCertificates from "../components/PresentedCertificates";
import SchemaDocumentModal from "../components/SchemaDocumentModal";
import SyncRunBadge from "../components/SyncRunBadge";
import SyncRunDrawer from "../components/SyncRunDrawer";
import TableLoadingRow from "../components/TableLoadingRow";
import TimeAgo from "../components/TimeAgo";
import { useOwnerAnswer } from "../hooks/useOwnerAnswer";
import { useLastPageFallback } from "../hooks/usePagedSort";
import { PROBLEM_KEYS, SYNC_SOURCE_KEYS, TLS_KEYS, intervalLabel } from "../utils/databaseVocabulary";
import { invalidateAfterImport } from "../utils/importInvalidation";
import { SCAN_DEFAULT_KEYS, SCAN_DEFAULT_SECONDS } from "../utils/limits";
import { formatDateTime } from "../utils/relativeTime";
import { loadErrorMessage, saveErrorMessage, unreadableConnectionKey } from "../utils/saveError";

const RUN_POLL_MILLIS = 1500;
const HISTORY_PAGE_SIZES = [10, 20, 40];

type OpenRun = { id: number; justStarted: boolean };

export default function DatabasePage() {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const location = useLocation();
  const { id: idParam } = useParams();
  const id = Number(idParam);
  const admin = isAdmin();
  const [editing, setEditing] = useState(false);
  // A certificate that a connection test showed and an administrator chose to trust: the form opens with it added.
  const [trustPem, setTrustPem] = useState<string | null>(null);
  const [documentOpen, setDocumentOpen] = useState(false);
  const [openRun, setOpenRun] = useState<OpenRun | null>(() => {
    const runId = (location.state as { runId?: number } | null)?.runId;
    return runId === undefined ? null : { id: runId, justStarted: true };
  });
  const [historyPage, setHistoryPage] = useState(1);
  const [historyPageSize, setHistoryPageSize] = useState(HISTORY_PAGE_SIZES[0]);

  const database = useQuery({
    queryKey: ["databases", "detail", id],
    queryFn: () => getDatabase(id),
    enabled: Number.isInteger(id),
  });
  const asset = useQuery({
    queryKey: ["assets", "detail", database.data?.assetId],
    queryFn: () => getAsset(database.data?.assetId as number),
    enabled: database.data !== undefined,
  });
  const history = useQuery({
    queryKey: ["databases", id, "runs", historyPage, historyPageSize],
    queryFn: () => listSyncRuns(id, historyPage, historyPageSize),
    enabled: Number.isInteger(id),
    placeholderData: keepPreviousData,
    // A run in progress ends without anyone touching the page, so its row follows it.
    refetchInterval: (query) =>
      query.state.data?.items.some((run) => run.status === "RUNNING") ? RUN_POLL_MILLIS : false,
  });

  // An import that ends changes what the catalog shows, whether or not its drawer is open: the polled history is what
  // sees a run turn from RUNNING to finished, and the drawer reports the run this person started. Each run refreshes once.
  const refreshed = useRef(new Set<number>());
  const refreshOnce = useCallback(
    (runId: number) => {
      if (refreshed.current.has(runId)) return;
      refreshed.current.add(runId);
      void invalidateAfterImport(queryClient);
    },
    [queryClient],
  );
  const running = useRef(new Set<number>());
  useEffect(() => {
    for (const run of history.data?.items ?? []) {
      if (run.status === "RUNNING") running.current.add(run.id);
      else if (running.current.delete(run.id) && !run.preview) refreshOnce(run.id);
    }
  }, [history.data, refreshOnce]);
  useLastPageFallback(history.data, { page: historyPage, pageSize: historyPageSize, setPage: setHistoryPage });

  const sync = useMutation({
    mutationFn: (preview: boolean) => startSync(id, preview),
    onSuccess: (run, preview) => {
      setOpenRun({ id: run.id, justStarted: !preview });
      setHistoryPage(1);
      void queryClient.invalidateQueries({ queryKey: ["databases", id, "runs"] });
    },
  });
  const test = useMutation({ mutationFn: () => testConnection(id) });

  if (!Number.isInteger(id) || database.isError) {
    return (
      <Stack gap="md">
        <PageHeader title={t("databases.title")} backTo={{ to: "/databases", label: t("databases.backToList") }} />
        <Alert color="red" variant="light" title={t("databases.page.loadFailed")}>
          {Number.isInteger(id) ? loadErrorMessage(database.error, t) : t("databases.error.gone")}
        </Alert>
      </Stack>
    );
  }
  if (!database.data) {
    return (
      <Stack gap="md">
        <PageHeader title={t("databases.title")} backTo={{ to: "/databases", label: t("databases.backToList") }} />
        <LoadingBlock />
      </Stack>
    );
  }

  const db = database.data;
  const canImport = admin && db.hasConnection;
  const syncError = sync.isError
    ? saveErrorMessage(sync.error, t, {
        forbidden: "databases.error.permission",
        notFound: "databases.error.gone",
        conflict: unreadableConnectionKey(sync.error) ?? "databases.error.cannotImport",
        tooManyRequests: "databases.error.importsBusy",
        failedStatus: "common.error.actionFailedStatus",
        failed: "common.error.actionFailed",
      })
    : null;
  const syncing = sync.isPending;

  return (
    <Stack gap="md">
      <PageHeader
        title={db.name}
        description={t(`catalog.engine.${db.engine}`)}
        backTo={{ to: "/databases", label: t("databases.backToList") }}
        actions={
          <>
            <Button component={RouterLink} to="/explorer" variant="default" leftSection={<IconBinaryTree size={16} />}>
              {t("databases.page.explorer")}
            </Button>
            {admin && (
              <>
                <Button
                  variant="default"
                  leftSection={<IconPencil size={16} />}
                  onClick={() => {
                    setTrustPem(null);
                    setEditing(true);
                  }}
                >
                  {t("common.action.edit")}
                </Button>
                <Button variant="default" leftSection={<IconFileImport size={16} />} onClick={() => setDocumentOpen(true)}>
                  {t("databases.page.importDocument")}
                </Button>
              </>
            )}
            {canImport && (
              <>
                <Button
                  variant="default"
                  leftSection={<IconPlugConnected size={16} />}
                  loading={test.isPending}
                  onClick={() => test.mutate()}
                >
                  {t("databases.page.testConnection")}
                </Button>
                <Button
                  variant="default"
                  leftSection={<IconEye size={16} />}
                  disabled={syncing}
                  onClick={() => sync.mutate(true)}
                >
                  {t("databases.page.previewChanges")}
                </Button>
                <Button leftSection={<IconPlayerPlay size={16} />} disabled={syncing} onClick={() => sync.mutate(false)}>
                  {t("databases.importNow")}
                </Button>
              </>
            )}
          </>
        }
      />

      {syncError && (
        <Alert color="red" variant="light" title={t("databases.page.importFailed")}>
          {syncError}
        </Alert>
      )}
      <TestResult
        test={test}
        trusted={new Set((db.connection?.trustedCertificates ?? []).map((certificate) => certificate.sha256))}
        verified={db.connection?.tls === "VERIFIED"}
        trustsNone={(db.connection?.trustedCertificates ?? []).length === 0}
        onTrust={(certificate) => {
          setTrustPem(certificate.pem);
          setEditing(true);
        }}
      />

      <Paper withBorder p="md" radius="md">
        <Stack gap="xs">
          <Title order={3} size="h4">{t("databases.page.about")}</Title>
          {asset.data?.asset.description ? (
            <MarkdownView>{asset.data.asset.description}</MarkdownView>
          ) : (
            <Text size="sm" c="dimmed">
              {t("databases.page.noDescription")}
            </Text>
          )}
          {asset.data && <ClassificationBadges own={asset.data.asset.classifications} />}
          {asset.data && <DatabaseOwner key={asset.data.asset.id} asset={asset.data.asset} />}
          <Text size="sm" c="dimmed">
            {t("databases.page.counts", {
              schemas: db.counts.schemas.toLocaleString(i18n.language),
              tables: db.counts.tables.toLocaleString(i18n.language),
              columns: db.counts.columns.toLocaleString(i18n.language),
            })}
          </Text>
          <Anchor component={RouterLink} to={`/assets/${db.assetId}`} size="sm">
            {t("databases.page.editMetadata")}
          </Anchor>
        </Stack>
      </Paper>

      <ConnectionCard database={db} admin={admin} />

      <Stack gap="xs">
        <Title order={3} size="h4">{t("databases.history.title")}</Title>
        {history.isError && (
          <Alert color="red" variant="light" title={t("databases.history.loadFailed")}>
            {loadErrorMessage(history.error, t)}
          </Alert>
        )}
        <Table.ScrollContainer minWidth={620}>
          <DataTable label={t("databases.history.title")}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("databases.history.started")}</Table.Th>
                <Table.Th>{t("databases.history.source")}</Table.Th>
                <Table.Th>{t("databases.history.outcome")}</Table.Th>
                <Table.Th>{t("databases.history.by")}</Table.Th>
                <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {history.isLoading && !history.data ? (
                <TableLoadingRow colSpan={5} />
              ) : history.data && history.data.items.length > 0 ? (
                history.data.items.map((run) => (
                  <Table.Tr key={run.id}>
                    <Table.Td>
                      <TimeAgo at={run.startedAt} />
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{t(SYNC_SOURCE_KEYS[run.source])}</Text>
                    </Table.Td>
                    <Table.Td>
                      <SyncRunBadge run={run} tabStop={false} />
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{run.scheduled ? t("databases.history.scheduledBy", { name: run.startedByName }) : run.startedByName}</Text>
                    </Table.Td>
                    <Table.Td style={{ width: 1 }} ta="right">
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="gray"
                        aria-label={t("databases.history.openAria", { id: run.id })}
                        onClick={() => setOpenRun({ id: run.id, justStarted: false })}
                      >
                        {t("databases.history.open")}
                      </Button>
                    </Table.Td>
                  </Table.Tr>
                ))
              ) : !history.isError ? (
                <Table.Tr>
                  <Table.Td colSpan={5}>
                    <EmptyState icon={IconHistory} label={t("databases.history.empty")} />
                  </Table.Td>
                </Table.Tr>
              ) : null}
            </Table.Tbody>
          </DataTable>
        </Table.ScrollContainer>
        <PaginationBar
          total={history.data?.total ?? 0}
          page={historyPage}
          pageSize={historyPageSize}
          pageSizes={HISTORY_PAGE_SIZES}
          onPageChange={setHistoryPage}
          onPageSizeChange={(size) => {
            setHistoryPageSize(size);
            setHistoryPage(1);
          }}
        />
      </Stack>

      <SyncRunDrawer
        databaseId={id}
        runId={openRun?.id ?? null}
        justStarted={openRun?.justStarted ?? false}
        onImportFinished={refreshOnce}
        onClose={() => setOpenRun(null)}
      />
      {/* Kept mounted and toggled, so closing returns the focus to the button that opened it. */}
      {admin && <DatabaseFormModal opened={editing} database={db} trustPem={trustPem} onClose={() => setEditing(false)} />}
      {admin && (
        <SchemaDocumentModal
          databaseId={id}
          opened={documentOpen}
          onClose={() => setDocumentOpen(false)}
          onFinished={(runId) => {
            setHistoryPage(1);
            setOpenRun({ id: runId, justStarted: false });
            void queryClient.invalidateQueries({ queryKey: ["databases", id, "runs"] });
          }}
        />
      )}
    </Stack>
  );
}

function TestResult({
  test,
  trusted,
  verified,
  trustsNone,
  onTrust,
}: {
  test: UseMutationResult<ConnectionTest, Error, void>;
  trusted: ReadonlySet<string>;
  /** The connection checks certificates. */
  verified: boolean;
  /** It trusts none of its own: it relies on what the installation trusts. */
  trustsNone: boolean;
  onTrust: (certificate: TrustedCertificate) => void;
}) {
  const { t } = useTranslation();
  if (test.isError) {
    return (
      <Alert color="red" variant="light" title={t("databases.test.failedTitle")}>
        {saveErrorMessage(test.error, t, {
          forbidden: "databases.error.permission",
          notFound: "databases.error.gone",
          conflict: unreadableConnectionKey(test.error) ?? "databases.error.noConnection",
          tooManyRequests: "databases.error.importsBusy",
          failedStatus: "common.error.actionFailedStatus",
          failed: "common.error.actionFailed",
        })}
      </Alert>
    );
  }
  const result = test.data;
  if (!result) return null;
  if (!result.ok) {
    return (
      <Alert color="red" variant="light" title={t("databases.test.problemTitle")}>
        {result.problem ? t(PROBLEM_KEYS[result.problem]) : t("databases.problem.FAILED")}
        <PresentedCertificates
          certificates={result.serverCertificates}
          leftOut={result.serverCertificatesLeftOut}
          // A failure of the certificate is what pinning is for; any other failure of a checked connection came after it was accepted.
          withheld={verified && !result.problem?.startsWith("CERTIFICATE_") ? "passed" : null}
          trusted={trusted}
          onTrust={onTrust}
        />
      </Alert>
    );
  }
  return (
    <Alert color="teal" variant="light" title={t("databases.test.okTitle")}>
      <Stack gap={2}>
        {result.serverVersion && <Text size="sm">{t("databases.test.version", { version: result.serverVersion })}</Text>}
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {result.schemas.length > 0
            ? t("databases.test.schemas", { count: result.schemas.length, list: result.schemas.join(", ") })
            : t("databases.test.noSchemas")}
        </Text>
      </Stack>
      <PresentedCertificates
        certificates={result.serverCertificates}
        leftOut={result.serverCertificatesLeftOut}
        withheld={verified && trustsNone ? "default" : null}
        trusted={trusted}
        onTrust={onTrust}
      />
    </Alert>
  );
}

/** The owner of the database. Keyed by its asset, so that what an answer says of one is never said of another. */
function DatabaseOwner({ asset }: { asset: Asset }) {
  const answering = useOwnerAnswer();
  return <AssetOwnerView asset={asset} answering={answering} />;
}

function ConnectionCard({ database, admin }: { database: Database; admin: boolean }) {
  const { t } = useTranslation();
  const connection = database.connection;
  return (
    <Paper withBorder p="md" radius="md">
      <Stack gap="xs">
        <Title order={3} size="h4">{t("databases.page.connection")}</Title>
        {connection && admin ? (
          <ConnectionFacts connection={connection} engine={database.engine} />
        ) : database.hasConnection ? (
          <Text size="sm" c="dimmed">
            {t("databases.page.connectionHidden")}
          </Text>
        ) : (
          <Text size="sm" c="dimmed">
            {t("databases.page.noConnection")}
          </Text>
        )}
        <Text size="xs" c="dimmed">
          {t("databases.page.readOnlyNote")}
        </Text>
      </Stack>
    </Paper>
  );
}

/** Whom the connection trusts, for an administrator: what each certificate is and how long it vouches, so that it is renewed in time. */
function TrustedCertificates({ certificates, unreadable }: { certificates: TrustedCertificate[]; unreadable: boolean }) {
  const { t } = useTranslation();
  // The moment the page was read: a page left open does not turn a certificate red by itself, a reload does.
  const [now] = useState(() => Date.now());
  if (unreadable) return <UnreadableTrustedCertificates />;
  if (certificates.length === 0) return <NoTrustedCertificates />;
  return (
    <List listStyleType="none" spacing="xs" aria-label={t("databases.page.trustedCertificates")}>
      {certificates.map((certificate) => (
        <List.Item key={certificate.sha256}>
          <CertificateFacts certificate={certificate} now={now} />
        </List.Item>
      ))}
    </List>
  );
}

/** A connection that checks the certificate and has none of its own: the installation's decide. */
function NoTrustedCertificates() {
  const { t } = useTranslation();
  return <Text size="sm">{t("databases.page.trustedCertificatesNone")}</Text>;
}

/**
 * What is stored no longer reads (the list is empty for that reason). It must not say that the installation's own certificates decide:
 * the connection was meant to have its own, and connects to nobody until they are entered again.
 */
function UnreadableTrustedCertificates() {
  const { t } = useTranslation();
  return (
    <Text size="sm" c="red.8" data-unreadable="certificates">
      {t("databases.page.trustedCertificatesUnreadable")}
    </Text>
  );
}

function ConnectionFacts({ connection, engine }: { connection: NonNullable<Database["connection"]>; engine: Database["engine"] }) {
  const { t, i18n } = useTranslation();
  const isRedis = engine === "REDIS";
  const scanLimitText = (stored: number | null, standard: number, key: ParseKeys) => {
    const text = t(key, { n: (stored ?? standard).toLocaleString(i18n.language) });
    return stored === null ? t("databases.page.scanDefault", { value: text }) : text;
  };
  const rows: Array<[string, ReactNode]> = [
    [t("databases.form.host"), connection.host],
    [t("databases.form.port"), connection.port],
    // A Redis has no database to name: its logical databases are the schemas below.
    ...(isRedis ? [] : [[t("databases.form.databaseName"), connection.databaseName] as [string, ReactNode]]),
    [t(isRedis ? "databases.form.aclUser" : "databases.form.username"), connection.username],
    [
      t("databases.form.password"),
      <Group key="password" gap={6}>
        {connection.passwordUnreadable ? (
          <>
            <Badge size="sm" variant="light" color="red" tt="none" data-unreadable="password">
              {t("databases.page.passwordUnreadable")}
            </Badge>
            <Text size="xs" c="red.8" data-unreadable="password-hint">
              {t("databases.page.passwordUnreadableHint")}
            </Text>
          </>
        ) : (
          <Badge size="sm" variant="outline" color="gray" tt="none">
            {t(connection.hasPassword ? "databases.page.passwordStored" : "databases.page.passwordNone")}
          </Badge>
        )}
        {connection.passwordToUnverifiedServer && (
          <Badge size="sm" variant="light" color="orange" tt="none">
            {t("databases.page.passwordToUnverified")}
          </Badge>
        )}
      </Group>,
    ],
    [t("databases.form.tls"), t(TLS_KEYS[connection.tls])],
    // Only a checked certificate has anybody to trust: elsewhere what is pasted is not kept.
    ...(connection.tls === "VERIFIED"
      ? [[t("databases.page.trustedCertificates"), <TrustedCertificates key="trusted" certificates={connection.trustedCertificates} unreadable={connection.trustedCertificatesUnreadable} />] as [string, ReactNode]]
      : []),
    [
      t(isRedis ? "databases.form.logicalDatabases" : "databases.form.schemas"),
      connection.schemas.length > 0
        ? connection.schemas.join(", ")
        : t(isRedis ? "databases.page.everyLogicalDatabase" : "databases.page.everySchema"),
    ],
    // What one import of a Redis is held to: null is unset, which means the default (marked as such).
    ...(isRedis
      ? ([
          [t("databases.form.scanMaxKeys"), scanLimitText(connection.scanMaxKeys, SCAN_DEFAULT_KEYS, "databases.page.scanKeys")],
          [t("databases.form.scanMaxSeconds"), scanLimitText(connection.scanMaxSeconds, SCAN_DEFAULT_SECONDS, "databases.page.scanSeconds")],
        ] as Array<[string, ReactNode]>)
      : []),
    [
      t("databases.form.schedule"),
      connection.schedule
        ? t(connection.schedule.setByName === null ? "databases.page.scheduleNobody" : "databases.page.schedule", {
            interval: intervalLabel(connection.schedule.everyHours, t),
            next: formatDateTime(connection.schedule.nextAt, i18n.language),
            name: connection.schedule.setByName ?? "",
          })
        : t("databases.schedule.never"),
    ],
  ];
  return (
    <Stack gap={4}>
      {rows.map(([label, value]) => (
        <Group key={label} gap="sm" align="baseline" wrap="nowrap">
          <Text size="sm" c="dimmed" w={150} style={{ flexShrink: 0 }}>
            {label}
          </Text>
          <Text size="sm" style={{ overflowWrap: "anywhere" }} component="div">
            {value}
          </Text>
        </Group>
      ))}
    </Stack>
  );
}
