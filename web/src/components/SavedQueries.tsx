import { useState } from "react";
import { Alert, Badge, Button, Group, Select, Text } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { IconDeviceFloppy, IconPencil, IconTrash } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { getUserId } from "../api/session";
import {
  createSavedQuery,
  deleteSavedQuery,
  listSavedQueries,
  updateSavedQuery,
  type SavedQuery,
} from "../api/queries";
import { useDeleteConfirm } from "../hooks/useDeleteConfirm";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import ConfirmDeleteModal from "./ConfirmDeleteModal";
import SavedQueryModal from "./SavedQueryModal";

const SAVED_KEY = ["queries", "saved"] as const;

type Dialog = "create" | "edit" | null;

/**
 * The saved-query row of the Query page: pick one into the editor, save the editor's text as a new one,
 * and, for the viewer's own, write the editor's text back, rename or re-share, and delete. Somebody else's
 * public query can be picked and run, never changed.
 */
export default function SavedQueries({
  draft,
  selectedId,
  onSelect,
}: {
  draft: string;
  selectedId: number | null;
  /** `null` when the selection is dropped (the selected query was deleted). */
  onSelect: (saved: SavedQuery | null) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [dialog, setDialog] = useState<Dialog>(null);
  const list = useQuery({ queryKey: SAVED_KEY, queryFn: listSavedQueries });
  const items = list.data ?? [];
  const selected = items.find((item) => item.id === selectedId) ?? null;
  const userId = getUserId();
  const own = selected !== null && selected.createdBy === userId;
  const modified = selected !== null && selected.query !== draft;

  const refresh = () => queryClient.invalidateQueries({ queryKey: SAVED_KEY });
  const writeBack = useMutation({
    mutationFn: (saved: SavedQuery) =>
      updateSavedQuery(saved.id, { name: saved.name, visibility: saved.visibility, query: draft }),
    onSuccess: async () => {
      showSuccessToast(t("queries.toast.saved"));
      await refresh();
    },
  });
  const remove = useDeleteConfirm<SavedQuery>({
    mutationFn: (saved) => deleteSavedQuery(saved.id),
    onSuccess: async () => {
      onSelect(null);
      await refresh();
    },
    successMessage: t("queries.toast.deleted"),
  });

  const mine = items.filter((item) => item.createdBy === userId);
  const shared = items.filter((item) => item.createdBy !== userId);
  const data = [
    ...(mine.length > 0
      ? [{ group: t("queries.saved.mine"), items: mine.map((q) => ({ value: String(q.id), label: q.name })) }]
      : []),
    ...(shared.length > 0
      ? [
          {
            group: t("queries.saved.shared"),
            items: shared.map((q) => ({
              value: String(q.id),
              label: t("queries.saved.sharedLabel", { name: q.name, author: q.createdByName }),
            })),
          },
        ]
      : []),
  ];

  return (
    <>
      <Group gap="xs" align="flex-end" wrap="wrap">
        <Select
          label={t("queries.saved.pick")}
          placeholder={t("queries.saved.none")}
          data={data}
          value={selected === null ? null : String(selected.id)}
          onChange={(value) => onSelect(items.find((item) => String(item.id) === value) ?? null)}
          disabled={list.isLoading}
          nothingFoundMessage={t("queries.saved.empty")}
          searchable
          clearable
          w={260}
        />
        {modified && (
          <Badge color="orange" variant="light" size="lg">
            {t("queries.saved.modified")}
          </Badge>
        )}
        <Button
          size="xs"
          variant="default"
          leftSection={<IconDeviceFloppy size={14} />}
          onClick={() => setDialog("create")}
          disabled={draft.trim() === ""}
        >
          {t("queries.saved.saveNew")}
        </Button>
        {own && (
          <>
            <Button
              size="xs"
              variant="default"
              onClick={() => writeBack.mutate(selected)}
              loading={writeBack.isPending}
              disabled={!modified || draft.trim() === ""}
            >
              {t("queries.saved.update")}
            </Button>
            <Button size="xs" variant="default" leftSection={<IconPencil size={14} />} onClick={() => setDialog("edit")}>
              {t("queries.saved.rename")}
            </Button>
            <Button
              size="xs"
              variant="default"
              color="red"
              leftSection={<IconTrash size={14} />}
              onClick={() => remove.requestDelete(selected)}
            >
              {t("common.action.delete")}
            </Button>
          </>
        )}
        {selected !== null && !own && (
          <Text size="xs" c="dimmed">
            {t("queries.saved.readOnly", { author: selected.createdByName })}
          </Text>
        )}
      </Group>
      {list.isError && (
        <Alert color="red" variant="light" title={t("queries.saved.loadFailed")}>
          {loadErrorMessage(list.error, t)}
        </Alert>
      )}
      {writeBack.isError && (
        <Alert color="red" variant="light" title={t("queries.saved.saveFailed")}>
          {saveErrorMessage(writeBack.error, t, {
            invalid: "queries.saved.invalid",
            forbidden: "queries.saved.forbidden",
            notFound: "queries.saved.notFound",
            conflict: "queries.saved.nameTaken",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
        </Alert>
      )}
      {/* Kept mounted and toggled, so closing returns the focus to the button that opened it. */}
      <SavedQueryModal
        opened={dialog === "create"}
        title={t("queries.saved.saveNew")}
        initial={{ name: "", visibility: "PRIVATE" }}
        save={async (values) => {
          const created = await createSavedQuery({ ...values, query: draft });
          showSuccessToast(t("queries.toast.created"));
          await refresh();
          onSelect(created);
        }}
        onClose={() => setDialog(null)}
      />
      <SavedQueryModal
        opened={dialog === "edit" && selected !== null}
        title={t("queries.saved.rename")}
        initial={{ name: selected?.name ?? "", visibility: selected?.visibility ?? "PRIVATE" }}
        save={async (values) => {
          if (selected === null) return;
          await updateSavedQuery(selected.id, { ...values, query: selected.query });
          showSuccessToast(t("queries.toast.saved"));
          await refresh();
        }}
        onClose={() => setDialog(null)}
      />
      <ConfirmDeleteModal
        confirm={remove}
        title={t("queries.saved.deleteTitle")}
        errorTitle={t("queries.saved.deleteFailed")}
        body={(saved) => t("queries.saved.deleteBody", { name: saved.name })}
        errorMessage={(error) =>
          saveErrorMessage(error, t, {
            forbidden: "queries.saved.forbidden",
            notFound: "queries.saved.notFound",
            failedStatus: "common.error.actionFailedStatus",
            failed: "common.error.actionFailed",
          })
        }
      />
    </>
  );
}
