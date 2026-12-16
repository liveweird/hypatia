import { useState } from "react";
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
  type DataOrigin,
} from "../api/assets";
import { ApiError } from "../api/http";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import { useBeforeUnloadGuard } from "../hooks/useBeforeUnloadGuard";
import { formatDateTime } from "../utils/relativeTime";
import { loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import ClassificationBadges from "./ClassificationBadges";
import MarkdownView from "./MarkdownView";

const DESCRIPTION_MAX = 10000;
const NOTE_MAX = 2000;

type Draft = {
  /** The revision the draft was started from: what the save claims to have read. */
  revision: number;
  description: string;
  classificationIds: string[];
  origin: DataOrigin | null;
  originNote: string;
};

function draftOf(asset: Asset): Draft {
  return {
    revision: asset.revision,
    description: asset.description ?? "",
    classificationIds: asset.classifications.map((c) => String(c.id)),
    origin: asset.origin,
    originNote: asset.originNote ?? "",
  };
}

/** Whether the typed values differ from the ones the edit started from (the revision is not typed). */
function changed(draft: Draft, baseline: Draft): boolean {
  return (
    draft.description !== baseline.description ||
    draft.origin !== baseline.origin ||
    draft.originNote !== baseline.originNote ||
    draft.classificationIds.length !== baseline.classificationIds.length ||
    draft.classificationIds.some((id, index) => id !== baseline.classificationIds[index])
  );
}

/**
 * What is known about an asset beyond the database's own structure: description, classifications and data origin. One edit
 * mode saves them together against the revision it read; when somebody saved first, the typed values stay in the form and
 * only the revision (and a look at their version) is refreshed. Typed values that were not saved are guarded against a
 * reload or a closed tab (`useBeforeUnloadGuard`); the plain `BrowserRouter` offers no way to hold an in-app navigation.
 */
export default function AssetMetadataCard({ asset }: { asset: Asset }) {
  const { t, i18n } = useTranslation();
  const queryClient = useQueryClient();
  const [draft, setDraft] = useState<Draft | null>(null);
  const [baseline, setBaseline] = useState<Draft | null>(null);
  const [latest, setLatest] = useState<Asset | null>(null);
  const classifications = useQuery({
    queryKey: CLASSIFICATIONS_KEY,
    queryFn: listClassifications,
    enabled: draft !== null,
  });

  useBeforeUnloadGuard(draft !== null && baseline !== null && changed(draft, baseline));

  const save = useMutation({
    mutationFn: (current: Draft) => {
      const body: AssetMetadataRequest = {
        description: current.description.trim() || null,
        origin: current.origin,
        originNote: current.originNote.trim() || null,
        classificationIds: current.classificationIds.map(Number),
        revision: current.revision,
      };
      return updateAssetMetadata(asset.id, body);
    },
    onSuccess: async () => {
      showSuccessToast(t("assets.metadata.saved"));
      setDraft(null);
      setBaseline(null);
      setLatest(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });
  const reload = useMutation({
    mutationFn: () => getAsset(asset.id),
    onSuccess: async (fresh) => {
      setLatest(fresh.asset);
      setDraft((current) => (current ? { ...current, revision: fresh.asset.revision } : current));
      save.reset();
      await queryClient.invalidateQueries({ queryKey: ["assets"] });
    },
  });

  function startEdit() {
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
  const conflict = save.error instanceof ApiError && save.error.status === 409;

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between">
          <Title order={3} size="h4">
            {t("assets.metadata.title")}
          </Title>
          {draft === null && (
            <Button size="xs" variant="default" leftSection={<IconPencil size={14} />} onClick={startEdit}>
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
                maxLength={DESCRIPTION_MAX}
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
              <Group align="flex-start" grow>
                <Select
                  label={t("assets.field.origin")}
                  placeholder={t("assets.metadata.noOrigin")}
                  data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
                  value={draft.origin}
                  onChange={(value) => update({ origin: DATA_ORIGINS.find((o) => o === value) ?? null })}
                  clearable
                />
                <Textarea
                  label={t("assets.metadata.originNote")}
                  description={t("assets.metadata.originNoteHint")}
                  value={draft.originNote}
                  onChange={(event) => update({ originNote: event.currentTarget.value })}
                  autosize
                  minRows={1}
                  maxRows={4}
                  maxLength={NOTE_MAX}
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
