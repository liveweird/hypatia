import { useState } from "react";
import { Alert, Button, Group, Loader, Modal, MultiSelect, Paper, Select, Stack, Text } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import {
  DATA_ORIGINS,
  bulkUpdateAssetMetadata,
  type AssetBulkMetadataRequest,
  type DataOrigin,
} from "../api/assets";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import { useOwners } from "../hooks/useOwners";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { BULK_ASSET_LIMIT } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { OwnersLoadFailed } from "./AssetOwner";

type Action = "add" | "remove" | "origin" | "owner";

/** The owner picker's choice that takes the own owner away; the others are owners' ids, which are numbers. */
const NO_OWN_OWNER = "none";

const TITLES: Record<Action, ParseKeys> = {
  add: "assets.bulk.addTitle",
  remove: "assets.bulk.removeTitle",
  origin: "assets.bulk.originTitle",
  owner: "assets.bulk.ownerTitle",
};

/**
 * The bar over a list with rows selected: how many, and the bulk changes. The selection is the caller's; it is cleared
 * through `onDone` only after the server accepted the change, so a failed request leaves it to be retried. Columns have no
 * owner of their own, so a list of them cannot set one.
 */
export default function AssetBulkBar({
  ids,
  kind,
  onClear,
  onDone,
}: {
  ids: number[];
  kind: "TABLE" | "COLUMN";
  onClear: () => void;
  onDone: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [action, setAction] = useState<Action | null>(null);
  const [classificationIds, setClassificationIds] = useState<string[]>([]);
  const [origin, setOrigin] = useState<DataOrigin | null>(null);
  const [owner, setOwner] = useState<string | null>(null);
  const classifications = useQuery({ queryKey: CLASSIFICATIONS_KEY, queryFn: listClassifications, enabled: action !== null });
  const owners = useOwners(action === "owner");
  const tooMany = ids.length > BULK_ASSET_LIMIT;

  const mutation = useMutation({
    mutationFn: (body: AssetBulkMetadataRequest) => bulkUpdateAssetMetadata(body),
    onSuccess: async () => {
      showSuccessToast(t("assets.bulk.saved"));
      close();
      onDone();
      await invalidateAfterAssetChange(queryClient);
    },
  });

  function open(next: Action) {
    mutation.reset();
    setClassificationIds([]);
    setOrigin(null);
    setOwner(null);
    setAction(next);
  }
  function close() {
    if (!mutation.isPending) setAction(null);
  }
  function submit() {
    const chosen = classificationIds.map(Number);
    if (action === "add") mutation.mutate({ assetIds: ids, addClassificationIds: chosen });
    else if (action === "remove") mutation.mutate({ assetIds: ids, removeClassificationIds: chosen });
    else if (action === "owner" && owner === NO_OWN_OWNER) mutation.mutate({ assetIds: ids, clearOwner: true });
    else if (action === "owner" && owner) mutation.mutate({ assetIds: ids, ownerId: Number(owner) });
    else if (origin) mutation.mutate({ assetIds: ids, origin });
  }

  const ready = action === "origin" ? origin !== null : action === "owner" ? owner !== null : classificationIds.length > 0;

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
          {kind !== "COLUMN" && (
            <Button size="xs" variant="default" onClick={() => open("owner")} disabled={tooMany}>
              {t("assets.bulk.setOwner")}
            </Button>
          )}
          <Button size="xs" variant="subtle" color="gray" onClick={onClear}>
            {t("assets.bulk.clear")}
          </Button>
        </Group>
      </Group>
      {tooMany && (
        <Alert color="orange" variant="light" mt="sm">
          {t("assets.bulk.tooMany", { limit: BULK_ASSET_LIMIT })}
        </Alert>
      )}

      <Modal opened={action !== null} onClose={close} title={action ? t(TITLES[action]) : ""} centered>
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
          ) : action === "owner" ? (
            <>
              <Select
                label={t("assets.field.owner")}
                description={t("assets.bulk.ownerHint")}
                data={[
                  { value: NO_OWN_OWNER, label: t("assets.bulk.ownerNoneOwn") },
                  ...(owners.data ?? []).map((o) => ({ value: String(o.id), label: o.name })),
                ]}
                value={owner}
                onChange={setOwner}
                disabled={owners.data === undefined}
                rightSection={owners.isPending ? <Loader size="xs" role="status" aria-label={t("common.loading")} /> : undefined}
                allowDeselect={false}
                searchable
              />
              {owners.isError && <OwnersLoadFailed error={owners.error} />}
            </>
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
