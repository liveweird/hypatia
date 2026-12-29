import { useRef, useState } from "react";
import { Alert, Button, Group, Loader, MultiSelect, Paper, Select, Stack, Text, Textarea, Title } from "@mantine/core";
import { IconPencil } from "@tabler/icons-react";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import {
  DATA_ORIGINS,
  getAsset,
  updateAssetMetadata,
  type Asset,
  type AssetMetadataRequest,
} from "../api/assets";
import { ApiError } from "../api/http";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import { useOwnerAnswer } from "../hooks/useOwnerAnswer";
import { invalidateAfterAssetChange } from "../utils/assetInvalidation";
import { ASSET_DESCRIPTION_MAX, ORIGIN_NOTE_MAX } from "../utils/limits";
import { changed, draftOf, rebase, type Draft } from "../utils/metadataDraft";
import { formatDateTime } from "../utils/relativeTime";
import { isDatabaseBusy, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { AssetOwnerSelect, AssetOwnerView } from "./AssetOwner";
import ClassificationBadges from "./ClassificationBadges";
import DiscardGuard from "./DiscardGuard";
import MarkdownView from "./MarkdownView";

/**
 * What is known about an asset beyond the database's own structure: description, classifications, owner and data origin. One edit
 * mode saves them together against the revision it read; when somebody saved first, the typed values stay in the form, every
 * other field takes their version, and a look at their description is shown. Leaving with typed values that were not saved asks
 * first (`DiscardGuard`).
 */
export default function AssetMetadataCard({ asset }: { asset: Asset }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const originField = useRef<HTMLInputElement>(null);
  const [draft, setDraft] = useState<Draft | null>(null);
  const [baseline, setBaseline] = useState<Draft | null>(null);
  const [latest, setLatest] = useState<Asset | null>(null);
  const classifications = useQuery({
    queryKey: CLASSIFICATIONS_KEY,
    queryFn: listClassifications,
    enabled: draft !== null,
  });

  // Held here and not by the owner's view, which the form takes the place of. Nothing is edited while an answer is under way: it may
  // move the revision that the draft would be saved with.
  const answering = useOwnerAnswer();

  const save = useMutation({
    mutationFn: (current: Draft) => {
      const body: AssetMetadataRequest = {
        description: current.description.trim() || null,
        origin: current.origin,
        originNote: current.originNote.trim() || null,
        classificationIds: current.classificationIds.map(Number),
        revision: current.revision,
        ownerId: current.ownerId === null ? null : Number(current.ownerId),
      };
      return updateAssetMetadata(asset.id, body);
    },
    onSuccess: async () => {
      showSuccessToast(t("assets.metadata.saved"));
      setDraft(null);
      setBaseline(null);
      setLatest(null);
      await invalidateAfterAssetChange(queryClient);
    },
  });
  const reload = useMutation({
    mutationFn: () => getAsset(asset.id),
    onSuccess: async (fresh) => {
      setLatest(fresh.asset);
      const newer = draftOf(fresh.asset);
      setDraft((current) => (current && baseline ? rebase(current, baseline, newer) : current));
      setBaseline(newer);
      save.reset();
      await queryClient.invalidateQueries({ queryKey: ["assets"] });
    },
  });

  function startEdit() {
    answering.reset();
    save.reset();
    reload.reset();
    setLatest(null);
    setDraft(draftOf(asset));
    setBaseline(draftOf(asset));
  }
  function cancel() {
    setDraft(null);
    setBaseline(null);
    setLatest(null);
    save.reset();
  }
  const update = (patch: Partial<Draft>) => setDraft((current) => (current ? { ...current, ...patch } : current));
  const conflict = save.error instanceof ApiError && save.error.status === 409 && !isDatabaseBusy(save.error);

  return (
    <Paper withBorder radius="md" p="md">
      <DiscardGuard dirty={draft !== null && baseline !== null && changed(draft, baseline)} />
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={3} size="h4">
            {t("assets.metadata.title")}
          </Title>
          {draft === null && (
            <Button size="xs" variant="default" leftSection={<IconPencil size={14} />} disabled={answering.isPending} onClick={startEdit}>
              {t("common.action.edit")}
            </Button>
          )}
        </Group>

        {draft === null ? (
          <>
            <Stack gap={2}>
              <Text size="sm" fw={600}>
                {t("assets.field.description")}
              </Text>
              {asset.description ? (
                <MarkdownView>{asset.description}</MarkdownView>
              ) : (
                <Text size="sm" c="dimmed">
                  {t("assets.metadata.noDescription")}
                </Text>
              )}
              {asset.comment && (
                <Text size="sm" c="dimmed">
                  {t("assets.metadata.databaseComment", { comment: asset.comment })}
                </Text>
              )}
            </Stack>
            <Stack gap={2}>
              <Text size="sm" fw={600}>
                {t("assets.field.classifications")}
              </Text>
              {asset.classifications.length + asset.inheritedClassifications.length + asset.columnClassifications.length === 0 ? (
                <Text size="sm" c="dimmed">
                  {t("assets.metadata.noClassifications")}
                </Text>
              ) : (
                <ClassificationBadges
                  own={asset.classifications}
                  inherited={asset.inheritedClassifications}
                  fromColumns={asset.columnClassifications}
                />
              )}
            </Stack>
            <AssetOwnerView asset={asset} answering={answering} />
            <Stack gap={2}>
              <Text size="sm" fw={600}>
                {t("assets.field.origin")}
              </Text>
              {asset.origin ? (
                <Text size="sm">
                  {t(`catalog.origin.${asset.origin}`)}
                  {asset.originNote ? ` — ${asset.originNote}` : ""}
                </Text>
              ) : (
                <Text size="sm" c="dimmed">
                  {t("assets.metadata.noOrigin")}
                </Text>
              )}
            </Stack>
            {asset.annotatedAt !== null && (
              <Text size="xs" c="dimmed">
                {t("assets.metadata.annotated", {
                  name: asset.annotatedByName ?? "—",
                  when: formatDateTime(asset.annotatedAt, i18n.language),
                })}
              </Text>
            )}
          </>
        ) : (
          <form
            onSubmit={(event) => {
              event.preventDefault();
              save.mutate(draft);
            }}
          >
            <Stack gap="sm">
              <Textarea
                label={t("assets.field.description")}
                description={t("assets.metadata.markdownHint")}
                value={draft.description}
                onChange={(event) => update({ description: event.currentTarget.value })}
                autosize
                minRows={4}
                maxRows={16}
                maxLength={ASSET_DESCRIPTION_MAX}
              />
              <MultiSelect
                label={t("assets.field.classifications")}
                description={t("assets.metadata.ownOnly")}
                // Until the registry is there the asset's own classifications carry their names, never their raw ids.
                data={(classifications.data ?? asset.classifications).map((c) => ({ value: String(c.id), label: c.name }))}
                value={draft.classificationIds}
                onChange={(value) => update({ classificationIds: value })}
                disabled={classifications.data === undefined}
                rightSection={
                  classifications.isPending ? <Loader size="xs" role="status" aria-label={t("common.loading")} /> : undefined
                }
                searchable
              />
              {classifications.isError && (
                <Alert color="red" variant="light" title={t("assets.metadata.classificationsFailed")}>
                  {loadErrorMessage(classifications.error, t)}
                </Alert>
              )}
              {asset.kind !== "COLUMN" && (
                <AssetOwnerSelect asset={asset} value={draft.ownerId} onChange={(ownerId) => update({ ownerId })} />
              )}
              <Group align="flex-start" grow>
                <Select
                  ref={originField}
                  label={t("assets.field.origin")}
                  placeholder={t("assets.metadata.noOrigin")}
                  data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
                  value={draft.origin}
                  onChange={(value) => update({ origin: DATA_ORIGINS.find((o) => o === value) ?? null })}
                  clearable
                  allowDeselect={false}
                  onClear={() => originField.current?.focus()}
                  clearButtonProps={{ "aria-label": t("assets.metadata.clearOrigin"), tabIndex: 0, "aria-hidden": false }}
                />
                <Textarea
                  label={t("assets.metadata.originNote")}
                  description={t("assets.metadata.originNoteHint")}
                  value={draft.originNote}
                  onChange={(event) => update({ originNote: event.currentTarget.value })}
                  autosize
                  minRows={1}
                  maxRows={4}
                  maxLength={ORIGIN_NOTE_MAX}
                />
              </Group>

              {save.isError && (
                <Alert color="red" variant="light" title={t("assets.metadata.saveFailedTitle")}>
                  <Stack gap="xs">
                    <Text size="sm">
                      {saveErrorMessage(save.error, t, {
                        conflict: "assets.metadata.conflict",
                        notFound: "assets.metadata.gone",
                        invalid: "assets.metadata.invalid",
                        failedStatus: "common.error.saveFailedStatus",
                        failed: "common.error.saveFailedNetwork",
                      })}
                    </Text>
                    {conflict && (
                      <Group>
                        <Button size="xs" variant="default" onClick={() => reload.mutate()} loading={reload.isPending}>
                          {t("assets.metadata.reload")}
                        </Button>
                      </Group>
                    )}
                  </Stack>
                </Alert>
              )}
              {reload.isError && (
                <Alert color="red" variant="light">
                  {saveErrorMessage(reload.error, t, {
                    failedStatus: "common.error.actionFailedStatus",
                    failed: "common.error.actionFailed",
                  })}
                </Alert>
              )}
              {latest && !save.isError && (
                <Alert color="gray" variant="light" title={t("assets.metadata.reloadedTitle")}>
                  <Stack gap="xs">
                    <Text size="sm">{t("assets.metadata.reloadedBody")}</Text>
                    {(latest.description ?? "") !== draft.description && (
                      <Stack gap={2}>
                        <Text size="xs" fw={600}>
                          {t("assets.metadata.theirDescription")}
                        </Text>
                        {latest.description ? (
                          <MarkdownView>{latest.description}</MarkdownView>
                        ) : (
                          <Text size="sm" c="dimmed">
                            {t("assets.metadata.noDescription")}
                          </Text>
                        )}
                      </Stack>
                    )}
                  </Stack>
                </Alert>
              )}

              <Group justify="flex-end" gap="sm">
                <Button variant="default" onClick={cancel} disabled={save.isPending}>
                  {t("common.action.cancel")}
                </Button>
                <Button type="submit" loading={save.isPending}>
                  {t("common.action.save")}
                </Button>
              </Group>
            </Stack>
          </form>
        )}
      </Stack>
    </Paper>
  );
}
