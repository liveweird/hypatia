import { Navigate } from "react-router-dom";
import { Alert, Badge, Button, Code, Paper, Stack, Table, Text, Title } from "@mantine/core";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { IconPlus, IconTags } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import {
  CLASSIFICATIONS_KEY,
  CLASSIFICATION_CATEGORIES,
  deleteClassification,
  listClassifications,
  type Classification,
} from "../api/classifications";
import { isAdmin } from "../api/session";
import ClassificationFormModal from "../components/ClassificationFormModal";
import ConfirmDeleteModal from "../components/ConfirmDeleteModal";
import DataTable from "../components/DataTable";
import EmptyState from "../components/EmptyState";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import RowEditDelete from "../components/RowEditDelete";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { useModalTarget } from "../hooks/useModalTarget";
import { CATEGORY_KEYS } from "../utils/classificationVocabulary";
import { invalidateAfterClassificationChange } from "../utils/classificationInvalidation";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";

export default function Classifications() {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const admin = isAdmin();
  const form = useModalTarget<{ classification: Classification | null }>();

  const { data, isLoading, isError, error } = useQuery({
    queryKey: CLASSIFICATIONS_KEY,
    queryFn: listClassifications,
    enabled: admin,
  });

  const deleteConfirm = useDeleteConfirm<Classification>({
    mutationFn: (row) => deleteClassification(row.id),
    onSuccess: () => invalidateAfterClassificationChange(queryClient),
    successMessage: t("classifications.toast.deleted"),
  });

  if (!admin) return <Navigate to="/" replace />;

  const nextPosition = data && data.length > 0 ? Math.max(...data.map((c) => c.position)) + 1 : 0;

  return (
    <Stack gap="md">
      <PageHeader
        title={t("classifications.title")}
        description={t("classifications.subtitle")}
        actions={
          <Button leftSection={<IconPlus size={16} />} onClick={() => form.open({ classification: null })}>
            {t("classifications.new")}
          </Button>
        }
      />

      {isError && (
        <Alert color="red" variant="light" title={t("classifications.loadFailed")}>
          {loadErrorMessage(error, t)}
        </Alert>
      )}
      {isLoading && <LoadingBlock />}
      {data && data.length === 0 && (
        <Paper withBorder radius="md">
          <EmptyState icon={IconTags} label={t("classifications.empty")} />
        </Paper>
      )}

      {data &&
        CLASSIFICATION_CATEGORIES.map((category) => {
          const rows = data.filter((c) => c.category === category);
          if (rows.length === 0) return null;
          return (
            <Stack key={category} gap="xs">
              <Title order={3} size="h4">{t(CATEGORY_KEYS[category])}</Title>
              <Table.ScrollContainer minWidth={700}>
                <DataTable label={t(CATEGORY_KEYS[category])}>
                  <Table.Thead>
                    <Table.Tr>
                      <Table.Th>{t("classifications.column.key")}</Table.Th>
                      <Table.Th>{t("common.field.name")}</Table.Th>
                      <Table.Th>{t("classifications.column.description")}</Table.Th>
                      <Table.Th ta="right">{t("classifications.column.usedBy")}</Table.Th>
                      <Table.Th aria-label={t("common.table.operations")} style={{ width: 1 }} />
                    </Table.Tr>
                  </Table.Thead>
                  <Table.Tbody>
                    {rows.map((row) => (
                      <Table.Tr key={row.id}>
                        <Table.Td>
                          <Code>{row.key}</Code>
                        </Table.Td>
                        <Table.Td>
                          <Badge color={row.color} size="sm" tt="none">
                            {row.name}
                          </Badge>
                        </Table.Td>
                        <Table.Td>
                          <Text size="sm" c={row.description ? undefined : "dimmed"} style={{ overflowWrap: "anywhere" }}>
                            {row.description ?? "—"}
                          </Text>
                        </Table.Td>
                        <Table.Td ta="right">
                          <Text size="sm">{t("classifications.usedBy", { count: row.assetCount })}</Text>
                        </Table.Td>
                        <Table.Td style={{ width: 1 }} ta="right">
                          <RowEditDelete
                            name={row.name}
                            onEdit={() => form.open({ classification: row })}
                            onDelete={() => deleteConfirm.requestDelete(row)}
                          />
                        </Table.Td>
                      </Table.Tr>
                    ))}
                  </Table.Tbody>
                </DataTable>
              </Table.ScrollContainer>
            </Stack>
          );
        })}

      {/* Kept mounted and toggled, so closing returns the focus to the button that opened it. */}
      <ClassificationFormModal
        opened={form.opened}
        classification={form.target?.classification ?? null}
        nextPosition={nextPosition}
        onClose={form.close}
      />

      <ConfirmDeleteModal
        confirm={deleteConfirm}
        title={t("classifications.deleteTitle")}
        errorTitle={t("classifications.deleteFailed")}
        errorMessage={(err) =>
          saveErrorMessage(err, t, {
            forbidden: "classifications.error.permission",
            notFound: "classifications.error.gone",
            conflict: "classifications.error.inUse",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
        body={(target) => t("classifications.deleteBody", { name: target.name })}
      />
    </Stack>
  );
}
