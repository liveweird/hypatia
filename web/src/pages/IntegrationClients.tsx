import { useEffect, useState } from "react";
import { Link as RouterLink, Navigate } from "react-router-dom";
import {
  Alert,
  Badge,
  Button,
  Group,
  Paper,
  Stack,
  Table,
  Text,
  TextInput,
} from "@mantine/core";
import { keepPreviousData, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconChecklist, IconKey, IconKeyOff, IconPencil, IconPlus } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import AgentAccessNotice from "../components/AgentAccessNotice";
import DataTable from "../components/DataTable";
import {
  createIntegrationClient,
  type IntegrationClient,
  type IntegrationClientCreated,
  type IntegrationScope,
  listIntegrationClients,
  revokeIntegrationClient,
} from "../api/integrationClients";
import { ApiError, ownsCurrentSession, sessionBoundary } from "../api/http";
import { isAdmin } from "../api/session";
import { subscribeAuthLifecycle } from "../auth";
import { useModalTarget } from "../hooks/useModalTarget";
import { useLastPageFallback, usePagedSort } from "../hooks/usePagedSort";
import { suggestionsOfKeyLink } from "../utils/viewLinks";
import ConfirmActionModal from "../components/ConfirmActionModal";
import EmptyState from "../components/EmptyState";
import KeyAccessFields from "../components/KeyAccessFields";
import KeyAccessModal from "../components/KeyAccessModal";
import PageHeader from "../components/PageHeader";
import PaginationBar from "../components/PaginationBar";
import RevealablePassword from "../components/RevealablePassword";
import TableLoadingRow from "../components/TableLoadingRow";
import ToadieConnectionCard from "../components/ToadieConnectionCard";
import { charCountDescription } from "../utils/charCount";
import { accessBody, accessSummary, NEW_KEY_ACCESS, SCOPE_BADGES } from "../utils/keyAccess";
import { createBusyMessage, dropDeletedDatabases } from "../utils/keyAccessErrors";
import { keyboardScroll } from "../utils/keyboardScroll";
import { FORM_MAX_WIDTH } from "../utils/layout";
import { INTEGRATION_CLIENT_NAME_MAX } from "../utils/limits";
import { formatDateTime } from "../utils/relativeTime";
import { busyDatabases, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const SETTINGS_KEY = "integrationClients";

const COLUMN_COUNT = 7;

export default function IntegrationClients() {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  // The server orders the list by id (the one sort the contract has: the oldest key first), and no column is that sort; the hook
  // is used for the page, the remembered page size and the reset of the page.
  const { page, setPage, pageSize, setPageSize } = usePagedSort<"id">("id", [], { key: SETTINGS_KEY, sortFields: ["id"] });
  const [name, setName] = useState("");
  const [access, setAccess] = useState(NEW_KEY_ACCESS);
  const [created, setCreated] = useState<IntegrationClientCreated | null>(null);
  const [createError, setCreateError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [revokeTarget, setRevokeTarget] = useState<IntegrationClient | null>(null);
  const [revokeError, setRevokeError] = useState<string | null>(null);
  const [revoking, setRevoking] = useState(false);
  const editing = useModalTarget<IntegrationClient>();
  const closeEditing = editing.close;
  const admin = isAdmin();

  useEffect(() => subscribeAuthLifecycle(() => {
    // The one-time key and every pending form/modal belong to the login family that created
    // them. The shell may stay mounted across a cross-tab admin-to-admin replacement.
    setPage(1);
    setName("");
    setAccess(NEW_KEY_ACCESS);
    setCreated(null);
    setCreateError(null);
    setCreating(false);
    setRevokeTarget(null);
    setRevokeError(null);
    setRevoking(false);
    closeEditing();
  }), [setPage, closeEditing]);

  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["integrationClients", page, pageSize],
    queryFn: () => listIntegrationClients(page, pageSize),
    placeholderData: keepPreviousData,
    enabled: admin,
  });

  useLastPageFallback(data, { page, pageSize, setPage });

  if (!admin) return <Navigate to="/" replace />;

  const trimmedName = name.trim();
  const nameValid = trimmedName.length > 0 && trimmedName.length <= INTEGRATION_CLIENT_NAME_MAX && !/[\r\n]/.test(trimmedName);

  async function addClient() {
    const owner = sessionBoundary();
    setCreating(true);
    setCreateError(null);
    try {
      const response = await createIntegrationClient(trimmedName, accessBody(access));
      if (!ownsCurrentSession(owner)) return;
      // Show the only copy immediately. A slow or failed list refresh must never hide it.
      setCreated(response);
      setName("");
      setAccess(NEW_KEY_ACCESS);
      setCreating(false);
      // Ownership was checked immediately before this call. A response arriving after a
      // replacement session never invalidates that session's cache.
      void queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
    } catch (err) {
      if (!ownsCurrentSession(owner)) return;
      const busy = busyDatabases(err);
      if (busy) {
        setCreateError(createBusyMessage(busy, t));
        return;
      }
      // A database chosen in the form may have been deleted meanwhile: it is taken off, and nothing is created by itself.
      if (err instanceof ApiError && err.status === 400) {
        const left = await dropDeletedDatabases(queryClient, access);
        if (!ownsCurrentSession(owner)) return;
        if (left !== access) {
          setAccess(left);
          setCreateError(t("integration.error.databaseDeleted"));
          return;
        }
      }
      setCreateError(
        saveErrorMessage(err, t, {
          forbidden: "integration.error.permission",
          // With databases chosen the refusal may be about them too, also where they could not be read again.
          invalid: access.seesAll && access.changesAll ? "integration.error.invalidName" : "integration.error.invalidNameOrChoice",
          failedStatus: "integration.error.createFailedStatus",
          failed: "integration.error.createFailed",
        }),
      );
    } finally {
      if (ownsCurrentSession(owner)) setCreating(false);
    }
  }

  async function revokeClient() {
    if (!revokeTarget) return;
    const owner = sessionBoundary();
    const target = revokeTarget;
    setRevoking(true);
    setRevokeError(null);
    try {
      await revokeIntegrationClient(target.id);
      if (!ownsCurrentSession(owner)) return;
      setCreated((current) => (current?.client.id === target.id ? null : current));
      await queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
      if (!ownsCurrentSession(owner)) return;
      showSuccessToast(t("integration.toast.revoked"));
      setRevokeTarget(null);
    } catch (err) {
      if (!ownsCurrentSession(owner)) return;
      if (err instanceof ApiError && (err.status === 404 || err.status === 409)) {
        // The server knows more than the page: the key is revoked already (409) or the client is gone (404), so its one-time
        // key is dead. Read the list again and drop the key; the dialog stays with its message.
        setCreated((current) => (current?.client.id === target.id ? null : current));
        void queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
      }
      setRevokeError(
        saveErrorMessage(err, t, {
          forbidden: "integration.error.permission",
          notFound: "integration.error.gone",
          conflict: "integration.error.alreadyRevoked",
          failedStatus: "integration.error.revokeFailedStatus",
          failed: "integration.error.revokeFailed",
        }),
      );
    } finally {
      if (ownsCurrentSession(owner)) setRevoking(false);
    }
  }

  const total = data?.total ?? 0;

  return (
    <Stack gap="md">
      <PageHeader title={t("integration.title")} description={t("integration.hint")} />

      <AgentAccessNotice />

      <Paper withBorder p="md" radius="md">
        <Stack gap="sm">
          <form
            noValidate
            onSubmit={(event) => {
              event.preventDefault();
              if (nameValid && !creating) void addClient();
            }}
          >
            <Stack gap="md" maw={FORM_MAX_WIDTH}>
              <TextInput
                label={t("integration.name")}
                value={name}
                onChange={(event) => {
                  setName(event.currentTarget.value);
                  setCreateError(null);
                }}
                maxLength={INTEGRATION_CLIENT_NAME_MAX}
                description={charCountDescription(name.length, INTEGRATION_CLIENT_NAME_MAX)}
                w={280}
              />
              <KeyAccessFields
                value={access}
                onChange={(value) => {
                  setAccess(value);
                  setCreateError(null);
                }}
                disabled={creating}
              />
              <Group>
                <Button type="submit" leftSection={<IconPlus size={16} />} loading={creating} disabled={!nameValid}>
                  {t("integration.addClient")}
                </Button>
              </Group>
            </Stack>
          </form>
          {createError && <Alert color="red" variant="light">{createError}</Alert>}
        </Stack>
      </Paper>

      {created && (
        <Alert
          key={created.client.id}
          color="orange"
          variant="light"
          title={t("integration.keyPanelTitle", { name: created.client.name })}
          withCloseButton
          closeButtonLabel={t("common.action.close")}
          onClose={() => setCreated(null)}
          styles={{ body: { minWidth: 0 }, title: { overflowWrap: "anywhere" } }}
        >
          <Stack gap="xs">
            <Text size="sm">{t("integration.keyPanelWarning")}</Text>
            <RevealablePassword password={created.apiKey} copyLabel={t("integration.copyKey")} />
          </Stack>
        </Alert>
      )}

      {isError && (
        <Alert color="red" variant="light" title={t("integration.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}

      <Table.ScrollContainer minWidth={960} scrollAreaProps={keyboardScroll(t("integration.title"))}>
        {/* Seven columns and three buttons a row: narrower cells than elsewhere keep the Polish table inside a 1280 px window. */}
        <DataTable label={t("integration.title")} horizontalSpacing={8}>
          <Table.Thead>
            <Table.Tr>
              <Table.Th>{t("integration.name")}</Table.Th>
              <Table.Th>{t("integration.column.status")}</Table.Th>
              <Table.Th>{t("integration.column.scope")}</Table.Th>
              <Table.Th>{t("integration.column.databases")}</Table.Th>
              <Table.Th>{t("integration.column.createdBy")}</Table.Th>
              <Table.Th>{t("integration.column.lastUsed")}</Table.Th>
              <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {isLoading && !data ? (
              <TableLoadingRow colSpan={COLUMN_COUNT} />
            ) : data && data.items.length > 0 ? (
              data.items.map((client) => (
                <Table.Tr key={client.id}>
                  <Table.Td><Text size="sm" fw={500}>{client.name}</Text></Table.Td>
                  <Table.Td>
                    <Group gap={4} wrap="wrap">
                      <StatusBadge revoked={client.revoked} />
                    </Group>
                  </Table.Td>
                  <Table.Td>
                    <ScopeBadge scope={client.scope} />
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm">{accessSummary(client, t)}</Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm">{client.createdByName}</Text>
                    <Text size="xs" c="dimmed">{formatDateTime(client.createdAt, i18n.language)}</Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c={client.lastUsedAt == null ? "dimmed" : undefined}>
                      {client.lastUsedAt == null
                        ? t("integration.neverUsed")
                        : formatDateTime(client.lastUsedAt, i18n.language)}
                    </Text>
                  </Table.Td>
                  <Table.Td style={{ width: 1 }} ta="right">
                    <Group gap={6} wrap="nowrap" justify="flex-end">
                      {/* A revoked key keeps what it suggested, waiting for a person: its way to it stays. */}
                      <Button
                        component={RouterLink}
                        to={suggestionsOfKeyLink(client)}
                        size="compact-xs"
                        variant="light"
                        leftSection={<IconChecklist size={14} />}
                        aria-label={t("integration.suggestionsAria", { name: client.name })}
                      >
                        {t("integration.suggestions")}
                      </Button>
                      {!client.revoked && (
                        <Button
                          size="compact-xs"
                          variant="light"
                          leftSection={<IconPencil size={14} />}
                          aria-label={t("integration.editAria", { name: client.name })}
                          onClick={() => editing.open(client)}
                        >
                          {t("common.action.edit")}
                        </Button>
                      )}
                      {!client.revoked && (
                        <Button
                          size="compact-xs"
                          color="red"
                          variant="light"
                          leftSection={<IconKeyOff size={14} />}
                          aria-label={t("integration.revokeAria", { name: client.name })}
                          onClick={() => {
                            setRevokeError(null);
                            setRevokeTarget(client);
                          }}
                        >
                          {t("integration.revoke")}
                        </Button>
                      )}
                    </Group>
                  </Table.Td>
                </Table.Tr>
              ))
            ) : !isError ? (
              <Table.Tr>
                <Table.Td colSpan={COLUMN_COUNT}>
                  <EmptyState icon={IconKey} label={t("integration.empty")} />
                </Table.Td>
              </Table.Tr>
            ) : null}
          </Table.Tbody>
        </DataTable>
      </Table.ScrollContainer>

      <PaginationBar
        total={total}
        page={page}
        pageSize={pageSize}
        onPageChange={setPage}
        onPageSizeChange={setPageSize}
      />

      <KeyAccessModal
        opened={editing.opened}
        client={editing.target}
        onClose={editing.close}
        onDead={(id) => setCreated((current) => (current?.client.id === id ? null : current))}
      />

      <ConfirmActionModal
        opened={revokeTarget !== null}
        onClose={() => setRevokeTarget(null)}
        title={t("integration.revokeTitle")}
        message={revokeTarget ? t("integration.revokeMessage", { name: revokeTarget.name }) : ""}
        cancelLabel={t("common.action.cancel")}
        confirmLabel={t("integration.revoke")}
        onConfirm={() => void revokeClient()}
        loading={revoking}
        error={revokeError ? { title: t("integration.revokeFailed"), message: revokeError } : null}
      />

      {/* The other integration, Hypatia reading Toadie: its connection is set here. Last, so that a new key stays in sight on a phone. */}
      <ToadieConnectionCard />
    </Stack>
  );
}

/** The Scope column badge. A scope this build does not know (a newer server) shows its raw text in a neutral badge rather than crashing the page. */
function ScopeBadge({ scope }: { scope: string }) {
  const { t } = useTranslation();
  const known = Object.hasOwn(SCOPE_BADGES, scope) ? SCOPE_BADGES[scope as IntegrationScope] : undefined;
  const color = known?.color ?? "gray";
  return (
    <Badge color={color} size="sm" tt="none" miw="max-content">
      {known ? t(known.label) : scope}
    </Badge>
  );
}

/** Active (teal) or revoked (gray). */
function StatusBadge({ revoked }: { revoked: boolean }) {
  const { t } = useTranslation();
  const color = revoked ? "gray" : "teal";
  return (
    <Badge color={color} size="sm" tt="none" miw="max-content">
      {t(revoked ? "integration.status.revoked" : "integration.status.active")}
    </Badge>
  );
}
