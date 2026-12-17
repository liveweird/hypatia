import { useState } from "react";
import { Alert, Button, Group, Modal, Select, Stack, Text, TextInput, Textarea } from "@mantine/core";
import { useDebouncedValue } from "@mantine/hooks";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssets, type AssetKind } from "../api/assets";
import { TOADIE_REFERENCE_KINDS, createToadieReference, type ToadieReferenceKind } from "../api/toadie";
import { TOADIE_NOTE_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";
import { TOADIE_KIND_OPTIONS } from "../utils/toadieKinds";
import { showSuccessToast } from "../utils/toast";

const OPTION_LIMIT = 20;
/** What can say anything about Toadie: a column cannot, and so is not offered. */
const TARGET_KINDS = ["TABLE", "SCHEMA", "DATABASE"] as const satisfies ReadonlyArray<AssetKind>;

/**
 * Links an entity of Toadie, fixed by the page that opened this, to a database, schema or table picked here: the other direction
 * of the form on the asset's page. It saves through the same request; nothing is sent to Toadie.
 */
export default function ToadieLinkItModal({
  blueprint,
  identifier,
  opened,
  onClose,
}: {
  blueprint: string;
  identifier: string;
  opened: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Modal opened={opened} onClose={onClose} title={t("assets.toadie.page.linkTitle")} centered size="lg">
      {opened && <LinkItForm blueprint={blueprint} identifier={identifier} onClose={onClose} />}
    </Modal>
  );
}

function LinkItForm({ blueprint, identifier, onClose }: { blueprint: string; identifier: string; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [targetKind, setTargetKind] = useState<(typeof TARGET_KINDS)[number]>("TABLE");
  const [asset, setAsset] = useState<{ id: number; path: string } | null>(null);
  const [search, setSearch] = useState("");
  const [kind, setKind] = useState<ToadieReferenceKind>("SAME");
  const [note, setNote] = useState("");
  const [debouncedSearch] = useDebouncedValue(search.trim(), 300);

  // Picking writes the asset's path into the field. That is no search: names would be looked up by a path and nothing else offered.
  const wanted = debouncedSearch === asset?.path ? "" : debouncedSearch;
  const candidates = useQuery({
    queryKey: ["assets", "toadieTargets", targetKind, wanted],
    queryFn: () => listAssets({ page: 1, pageSize: OPTION_LIMIT, sort: "path", kind: targetKind, q: wanted || undefined }),
  });
  const options = [
    ...(asset ? [{ value: String(asset.id), label: asset.path }] : []),
    ...(candidates.data?.items ?? [])
      .filter((candidate) => candidate.id !== asset?.id)
      .map((candidate) => ({ value: String(candidate.id), label: candidate.path })),
  ];

  const save = useMutation({
    mutationFn: () => {
      if (!asset) throw new Error("no asset chosen");
      return createToadieReference(asset.id, { kind, blueprint, identifier, note: note.trim() || null });
    },
    onSuccess: async () => {
      showSuccessToast(t("assets.toadie.created"));
      onClose();
      // The page of the entity is under "assets" too, so this refreshes it and the card of the asset together.
      await queryClient.invalidateQueries({ queryKey: ["assets"] });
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
        <TextInput label={t("assets.toadie.page.entity")} value={`${blueprint} / ${identifier}`} readOnly />
        <Select
          label={t("assets.toadie.page.targetKind")}
          data={TARGET_KINDS.map((k) => ({ value: k, label: t(`catalog.kind.${k}`) }))}
          value={targetKind}
          onChange={(value) => {
            setTargetKind(TARGET_KINDS.find((k) => k === value) ?? "TABLE");
            setAsset(null);
            setSearch("");
          }}
          allowDeselect={false}
        />
        <Select
          label={t("assets.toadie.page.asset")}
          description={t("assets.toadie.page.assetHint")}
          data={options}
          value={asset ? String(asset.id) : null}
          onChange={(value) => {
            const chosen = options.find((option) => option.value === value);
            setAsset(chosen ? { id: Number(chosen.value), path: chosen.label } : null);
          }}
          searchValue={search}
          onSearchChange={setSearch}
          // The server matches on name and description, not on the path the options show.
          filter={({ options: all }) => all}
          nothingFoundMessage={candidates.isPending ? t("common.loading") : t("assets.links.noMatch")}
          searchable
          required
        />
        <Select
          label={t("assets.toadie.page.relation")}
          data={TOADIE_REFERENCE_KINDS.map((k) => ({ value: k, label: t(TOADIE_KIND_OPTIONS[k]) }))}
          value={kind}
          onChange={(value) => setKind(TOADIE_REFERENCE_KINDS.find((k) => k === value) ?? "SAME")}
          allowDeselect={false}
        />
        <Textarea
          label={t("assets.toadie.note")}
          value={note}
          onChange={(event) => setNote(event.currentTarget.value)}
          autosize
          minRows={2}
          maxRows={6}
          maxLength={TOADIE_NOTE_MAX}
        />
        {save.isError && (
          <Alert color="red" variant="light" title={t("assets.toadie.saveFailedTitle")}>
            <Text size="sm">
              {saveErrorMessage(save.error, t, {
                conflict: "assets.toadie.conflict",
                notFound: "assets.toadie.gone",
                invalid: "assets.toadie.invalid",
                failedStatus: "common.error.saveFailedStatus",
                failed: "common.error.saveFailedNetwork",
              })}
            </Text>
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={save.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={save.isPending} disabled={asset === null}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
