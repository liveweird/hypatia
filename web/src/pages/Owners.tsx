import { Navigate } from "react-router-dom";
import { Alert, Button, Code, Paper, Stack, Table, Text } from "@mantine/core";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { IconPlus, IconUsersGroup } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { OWNERS_KEY, OWNER_TIED, deleteOwner, listOwners, type Owner } from "../api/owners";
import { isAdmin } from "../api/session";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import LoadingBlock from "../components/LoadingBlock";
import OwnerFormModal from "../components/OwnerFormModal";
import OwnerTeam from "../components/OwnerTeam";
import PageHeader from "../components/PageHeader";
import RowEditDelete from "../components/RowEditDelete";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { useModalTarget } from "../hooks/useModalTarget";
import { invalidateAfterOwnerChange } from "../utils/ownerInvalidation";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";

export default function Owners() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const admin = isAdmin();
  const form = useModalTarget<{ owner: Owner | null }>();

  const { data, isLoading, isError, error } = useQuery({ queryKey: OWNERS_KEY, queryFn: listOwners, enabled: admin });

  const deleteConfirm = useDeleteConfirm<Owner>({
    mutationFn: (row) => deleteOwner(row.id),
    onSuccess: () => invalidateAfterOwnerChange(queryClient),
    successMessage: t("owners.toast.deleted"),
  });

  if (!admin) return <Navigate to="/" replace />;

  // The column is there once an owner is tied: an installation without Toadie never sees it.
  const anyTied = data?.some((row) => row.toadieTeam !== null) ?? false;

  return (
    <Stack gap="md">
      <PageHeader
        title={t("owners.title")}
        description={t("owners.subtitle")}
        actions={
          <Button leftSection={<IconPlus size={16} />} onClick={() => form.open({ owner: null })}>
            {t("owners.new")}
          </Button>
        }
      />

      {isError && (
        <Alert color="red" variant="light" title={t("owners.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}
      {isLoading && <LoadingBlock />}
      {data && data.length === 0 && (
        <Paper withBorder radius="md">
          <EmptyState icon={IconUsersGroup} label={t("owners.empty")} hint={t("owners.emptyHint")} />
        </Paper>
      )}

      {data && data.length > 0 && (
        <Table.ScrollContainer minWidth={anyTied ? 900 : 700}>
          <DataTable label={t("owners.title")}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("common.field.name")}</Table.Th>
                {anyTied && <Table.Th>{t("owners.team.label")}</Table.Th>}
                <Table.Th>{t("owners.column.contact")}</Table.Th>
                <Table.Th>{t("owners.column.description")}</Table.Th>
                <Table.Th ta="right">{t("owners.column.assets")}</Table.Th>
                <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {data.map((row) => (
                <Table.Tr key={row.id}>
                  <Table.Td>
                    <Stack gap={2} align="flex-start">
                      <Text size="sm" fw={500} style={{ overflowWrap: "anywhere" }}>
                        {row.name}
                      </Text>
                      <Code>{row.key}</Code>
                    </Stack>
                  </Table.Td>
                  {anyTied && (
                    <Table.Td>
                      {row.toadieTeam ? (
                        <OwnerTeam team={row.toadieTeam} />
                      ) : (
                        <Text size="sm" c="dimmed">
                          —
                        </Text>
                      )}
                    </Table.Td>
                  )}
                  <Table.Td>
                    <Text size="sm" c={row.contact ? undefined : "dimmed"} style={{ overflowWrap: "anywhere" }}>
                      {row.contact ?? "—"}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c={row.description ? undefined : "dimmed"} style={{ overflowWrap: "anywhere", whiteSpace: "pre-line" }}>
                      {row.description ?? "—"}
                    </Text>
                  </Table.Td>
                  <Table.Td ta="right">
                    <Text size="sm">{t("owners.assets", { count: row.assetCount })}</Text>
                  </Table.Td>
                  <Table.Td style={{ width: 1 }} ta="right">
                    <RowEditDelete
                      name={row.name}
                      onEdit={() => form.open({ owner: row })}
                      onDelete={() => deleteConfirm.requestDelete(row)}
                    />
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </DataTable>
        </Table.ScrollContainer>
      )}

      {/* Kept mounted and toggled, so closing returns the focus to the button that opened it. */}
      <OwnerFormModal opened={form.opened} opening={form.opening} owner={form.target?.owner ?? null} onClose={form.close} />

      <ConfirmDeleteModal
        confirm={deleteConfirm}
        title={t("owners.deleteTitle")}
        errorTitle={t("owners.deleteFailed")}
        errorMessage={(err) =>
          saveErrorMessage(err, t, {
            forbidden: "owners.error.permission",
            notFound: "owners.error.gone",
            conflict: err instanceof ApiError && err.type === OWNER_TIED ? "owners.error.tied" : "owners.error.inUse",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
        body={(target) => t("owners.deleteBody", { name: target.name })}
      />
    </Stack>
  );
}
