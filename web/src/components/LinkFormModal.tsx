import { useState } from "react";
import { Alert, Button, Group, Modal, Select, Stack, Text, Textarea } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import {
  LINK_TRANSFORMATIONS,
  createLink,
  listAssets,
  updateLink,
  type Asset,
  type Link,
  type LinkRequest,
  type LinkTransformation,
} from "../api/assets";
import { LINK_RELATIONS, RELATION_LABELS, linkOfRelation, relationOf, startsAt, type LinkRelation } from "../utils/assetLinks";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const NOTE_MAX = 2000;
const OPTION_LIMIT = 20;

/**
 * Adds a link from an asset to another one, or, given `link`, changes how an existing one is described. Only the
 * transformation and the note of a link can change; its ends and kind are fixed once it exists.
 */
export default function LinkFormModal({
  asset,
  link,
  opened,
  onClose,
}: {
  asset: Asset;
  link: Link | null;
  opened: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={link ? t("assets.links.editTitle") : t("assets.links.addTitle")}
      centered
      size="lg"
    >
      {opened && <LinkForm asset={asset} link={link} onClose={onClose} />}
    </Modal>
  );
}

function LinkForm({ asset, link, onClose }: { asset: Asset; link: Link | null; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const editing = link !== null;
  const [relation, setRelation] = useState<LinkRelation>(
    link ? relationOf(link.kind, startsAt(link, asset)) : "references",
  );
  const [other, setOther] = useState<{ id: number; path: string } | null>(null);
  const [search, setSearch] = useState("");
  const [transformation, setTransformation] = useState<LinkTransformation | null>(link?.transformation ?? null);
  const [note, setNote] = useState(link?.note ?? "");
  const [debouncedSearch] = useDebouncedValue(search.trim(), 300);

  const { kind, outgoing } = linkOfRelation(relation);
  const lineage = kind === "DERIVED_FROM";
  const candidates = useQuery({
    queryKey: ["assets", "linkTargets", asset.kind, debouncedSearch],
    queryFn: () =>
      listAssets({ page: 1, pageSize: OPTION_LIMIT, sort: "name", kind: asset.kind, q: debouncedSearch || undefined }),
    enabled: !editing,
  });
  const options = [
    ...(other ? [{ value: String(other.id), label: other.path }] : []),
    ...(candidates.data?.items ?? [])
      .filter((candidate) => candidate.id !== asset.id && candidate.id !== other?.id)
      .map((candidate) => ({ value: String(candidate.id), label: candidate.path })),
  ];

  const save = useMutation({
    mutationFn: async () => {
      const body = { transformation: lineage ? transformation : null, note: note.trim() || null };
      if (link) {
        await updateLink(link.id, body);
        return;
      }
      if (!other) throw new Error("no other asset chosen");
      const request: LinkRequest = {
        kind,
        sourceId: outgoing ? asset.id : other.id,
        targetId: outgoing ? other.id : asset.id,
        ...body,
      };
      await createLink(request);
    },
    onSuccess: async () => {
      showSuccessToast(t(editing ? "assets.links.saved" : "assets.links.created"));
      onClose();
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        save.mutate();
      }}
    >
      <Stack gap="md">
        {editing ? (
          <Text size="sm">
            {t(RELATION_LABELS[relation])} {startsAt(link, asset) ? link.target.path : link.source.path}
          </Text>
        ) : (
          <>
            <Select
              label={t("assets.links.relation")}
              data={LINK_RELATIONS.map((r) => ({ value: r, label: t(RELATION_LABELS[r]) }))}
              value={relation}
              onChange={(value) => setRelation(LINK_RELATIONS.find((r) => r === value) ?? "references")}
              allowDeselect={false}
            />
            <Select
              label={t("assets.links.other")}
              description={t(asset.kind === "TABLE" ? "assets.links.otherTableHint" : "assets.links.otherColumnHint")}
              data={options}
              value={other ? String(other.id) : null}
              onChange={(value) => {
                const chosen = options.find((option) => option.value === value);
                setOther(chosen ? { id: Number(chosen.value), path: chosen.label } : null);
              }}
              searchValue={search}
              onSearchChange={setSearch}
              // The server matches on name and description, not on the path the options show.
              filter={({ options: all }) => all}
              nothingFoundMessage={candidates.isPending ? t("common.loading") : t("assets.links.noMatch")}
              searchable
              required
            />
          </>
        )}
        {lineage && (
          <Select
            label={t("assets.links.transformation")}
            placeholder={t("assets.links.transformationNone")}
            data={LINK_TRANSFORMATIONS.map((x) => ({ value: x, label: t(`catalog.transformation.${x}`) }))}
            value={transformation}
            onChange={(value) => setTransformation(LINK_TRANSFORMATIONS.find((x) => x === value) ?? null)}
            clearable
          />
        )}
        <Textarea
          label={t("assets.links.note")}
          value={note}
          onChange={(event) => setNote(event.currentTarget.value)}
          autosize
          minRows={2}
          maxRows={6}
          maxLength={NOTE_MAX}
        />
        {save.isError && (
          <Alert color="red" variant="light" title={t("assets.links.saveFailedTitle")}>
            {saveErrorMessage(save.error, t, {
              conflict: "assets.links.conflict",
              notFound: "assets.links.gone",
              invalid: "assets.links.invalid",
              failedStatus: "common.error.saveFailedStatus",
              failed: "common.error.saveFailedNetwork",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={save.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={save.isPending} disabled={!editing && other === null}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
