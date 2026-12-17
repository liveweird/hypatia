import { useState } from "react";
import { Alert, Button, Group, Modal, Select, Stack, Text, TextInput, Textarea } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import { ApiError } from "../api/http";
import { TOADIE_REFERENCE_KINDS, createToadieReference, type ToadieReferenceKind } from "../api/toadie";
import { TOADIE_BLUEPRINT_MAX, TOADIE_IDENTIFIER_MAX, TOADIE_NOTE_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { parseToadieLink, type ToadieLinkProblem } from "../utils/toadieLinks";

const KIND_LABELS: Record<ToadieReferenceKind, ParseKeys> = {
  SAME: "assets.toadie.kindOption.SAME",
  USED_BY: "assets.toadie.kindOption.USED_BY",
};
const PROBLEM_LABELS: Record<ToadieLinkProblem, ParseKeys> = {
  address: "assets.toadie.linkProblem.address",
  site: "assets.toadie.linkProblem.site",
  entity: "assets.toadie.linkProblem.entity",
};

/**
 * Says that a database, schema or table is the same as an entity of Toadie, or is used by one. The entity is a blueprint and an
 * identifier, typed or taken out of the address of its page that is pasted (in the browser: nothing is sent to Toadie, which Hypatia
 * never calls). Nothing is suggested for the blueprint, because Hypatia does not know Toadie's.
 */
export default function ToadieReferenceFormModal({
  asset,
  address,
  opened,
  onClose,
}: {
  asset: Asset;
  address: string;
  opened: boolean;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Modal opened={opened} onClose={onClose} title={t("assets.toadie.addTitle")} centered size="lg">
      {opened && <ReferenceForm asset={asset} address={address} onClose={onClose} />}
    </Modal>
  );
}

function ReferenceForm({ asset, address, onClose }: { asset: Asset; address: string; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [kind, setKind] = useState<ToadieReferenceKind>("SAME");
  const [link, setLink] = useState("");
  const [problem, setProblem] = useState<ToadieLinkProblem | null>(null);
  const [blueprint, setBlueprint] = useState("");
  const [identifier, setIdentifier] = useState("");
  const [note, setNote] = useState("");

  function pasted(text: string) {
    setLink(text);
    if (text.trim() === "") {
      setProblem(null);
      return;
    }
    const parsed = parseToadieLink(text, address);
    if (parsed.ok) {
      setProblem(null);
      setBlueprint(parsed.blueprint);
      setIdentifier(parsed.identifier);
    } else {
      setProblem(parsed.problem);
    }
  }

  const save = useMutation({
    mutationFn: () =>
      createToadieReference(asset.id, {
        kind,
        blueprint: blueprint.trim(),
        identifier: identifier.trim(),
        note: note.trim() || null,
      }),
    onSuccess: async () => {
      showSuccessToast(t("assets.toadie.created"));
      onClose();
      await queryClient.invalidateQueries({ queryKey: ["assets"] });
    },
    // A 400 or 404 may mean the asset changed under the form (an import found it gone): the page shows what is true now.
    onError: async (error) => {
      if (error instanceof ApiError && (error.status === 400 || error.status === 404)) {
        await queryClient.invalidateQueries({ queryKey: ["assets"] });
      }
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
        <Select
          label={t("assets.toadie.kind")}
          data={TOADIE_REFERENCE_KINDS.map((k) => ({ value: k, label: t(KIND_LABELS[k]) }))}
          value={kind}
          onChange={(value) => setKind(TOADIE_REFERENCE_KINDS.find((k) => k === value) ?? "SAME")}
          allowDeselect={false}
        />
        <TextInput
          label={t("assets.toadie.link")}
          description={t("assets.toadie.linkHint")}
          value={link}
          onChange={(event) => pasted(event.currentTarget.value)}
          error={problem ? t(PROBLEM_LABELS[problem], { address }) : undefined}
        />
        <Group grow align="flex-start">
          <TextInput
            label={t("assets.toadie.blueprint")}
            placeholder={t("assets.toadie.blueprintPlaceholder")}
            value={blueprint}
            onChange={(event) => setBlueprint(event.currentTarget.value)}
            maxLength={TOADIE_BLUEPRINT_MAX}
            required
          />
          <TextInput
            label={t("assets.toadie.identifier")}
            placeholder={t("assets.toadie.identifierPlaceholder")}
            value={identifier}
            onChange={(event) => setIdentifier(event.currentTarget.value)}
            maxLength={TOADIE_IDENTIFIER_MAX}
            required
          />
        </Group>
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
          <Button
            type="submit"
            loading={save.isPending}
            disabled={problem !== null || blueprint.trim() === "" || identifier.trim() === ""}
          >
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
