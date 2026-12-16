import { useState } from "react";
import { Alert, Button, Group, Modal, MultiSelect, Paper, Select, Stack, Text } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import {
  DATA_ORIGINS,
  bulkUpdateAssetMetadata,
  type AssetBulkMetadataRequest,
  type DataOrigin,
} from "../api/assets";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

/** The most assets one bulk request takes. */
const BULK_LIMIT = 500;

type Action = "add" | "remove" | "origin";

/**
 * The bar over a list with rows selected: how many, and the three bulk changes. The selection is the caller's; it is cleared
 * through `onDone` only after the server accepted the change, so a failed request leaves it to be retried.
 */
export default function AssetBulkBar({
  ids,
  onClear,
  onDone,
}: {
  ids: number[];
  onClear: () => void;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [action, setAction] = useState<Action | null>(null);
  const [classificationIds, setClassificationIds] = useState<string[]>([]);
  const [origin, setOrigin] = useState<DataOrigin | null>(null);
  const classifications = useQuery({ queryKey: CLASSIFICATIONS_KEY, queryFn: listClassifications, enabled: action !== null });
  const tooMany = ids.length > BULK_LIMIT;

  const mutation = useMutation({
    mutationFn: (body: AssetBulkMetadataRequest) => bulkUpdateAssetMetadata(body),
    onSuccess: async () => {
      showSuccessToast(t("assets.bulk.saved"));
      close();
      onDone();
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });

  function open(next: Action) {
    mutation.reset();
    setClassificationIds([]);
    setOrigin(null);
    setAction(next);
  }
  function close() {
    if (!mutation.isPending) setAction(null);
  }
  function submit() {
    const chosen = classificationIds.map(Number);
    if (action === "add") mutation.mutate({ assetIds: ids, addClassificationIds: chosen });
    else if (action === "remove") mutation.mutate({ assetIds: ids, removeClassificationIds: chosen });
    else if (origin) mutation.mutate({ assetIds: ids, origin });
  }

  const ready = action === "origin" ? origin !== null : classificationIds.length > 0;
  const title =
    action === "add" ? t("assets.bulk.addTitle") : action === "remove" ? t("assets.bulk.removeTitle") : t("assets.bulk.originTitle");

  return (
    <Paper withBorder radius="md" p="sm" role="region" aria-label={t("assets.bulk.region")}>
      <Group justify="space-between" gap="sm">
        <Text size="sm" fw={500} aria-live="polite">
          {t("assets.bulk.selected", { count: ids.length })}
        </Text>
        <Group gap="xs">
          <Button size="xs" variant="default" onClick={() => open("add")} disabled={tooMany}>
            {t("assets.bulk.add")}
          </Button>
          <Button size="xs" variant="default" onClick={() => open("remove")} disabled={tooMany}>
            {t("assets.bulk.remove")}
          </Button>
          <Button size="xs" variant="default" onClick={() => open("origin")} disabled={tooMany}>
            {t("assets.bulk.setOrigin")}
          </Button>
          <Button size="xs" variant="subtle" color="gray" onClick={onClear}>
            {t("assets.bulk.clear")}
          </Button>
        </Group>
      </Group>
      {tooMany && (
        <Alert color="orange" variant="light" mt="sm">
          {t("assets.bulk.tooMany", { limit: BULK_LIMIT })}
        </Alert>
      )}

      <Modal opened={action !== null} onClose={close} title={title} centered>
        <Stack gap="md">
          <Text size="sm">{t("assets.bulk.scope", { count: ids.length })}</Text>
          {action === "origin" ? (
            <Select
              label={t("assets.field.origin")}
              data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
              value={origin}
              onChange={(value) => setOrigin(DATA_ORIGINS.find((o) => o === value) ?? null)}
              allowDeselect={false}
              searchable
            />
          ) : (
            <MultiSelect
              label={t("assets.field.classifications")}
              data={(classifications.data ?? []).map((c) => ({ value: String(c.id), label: c.name }))}
              value={classificationIds}
              onChange={setClassificationIds}
              searchable
            />
          )}
          {mutation.isError && (
            <Alert color="red" variant="light" title={t("assets.bulk.failedTitle")}>
              {saveErrorMessage(mutation.error, t, {
                invalid: "assets.bulk.invalid",
                notFound: "assets.bulk.notFound",
                failedStatus: "common.error.saveFailedStatus",
                failed: "common.error.saveFailedNetwork",
              })}
            </Alert>
          )}
          <Group justify="flex-end" gap="sm">
            <Button variant="default" onClick={close} disabled={mutation.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button onClick={submit} loading={mutation.isPending} disabled={!ready}>
              {t("assets.bulk.apply")}
            </Button>
          </Group>
        </Stack>
      </Modal>
    </Paper>
  );
}
