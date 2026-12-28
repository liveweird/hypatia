import { useRef, useState } from "react";
import { Alert, Button, Group, Modal, Select, Stack, Text, TextInput, Textarea } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import { ApiError } from "../api/http";
import {
  TOADIE_ENTITIES_KEY,
  TOADIE_REFERENCE_KINDS,
  createToadieReference,
  searchToadieEntities,
  type ToadieReferenceKind,
} from "../api/toadie";
import { useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { TOADIE_BLUEPRINT_MAX, TOADIE_IDENTIFIER_MAX, TOADIE_NOTE_MAX, TOADIE_SEARCH_MAX } from "../utils/limits";
import { busyDatabases, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { toadieLabel } from "../utils/toadieEntity";
import { TOADIE_KIND_OPTIONS } from "../utils/toadieKinds";
import { parseToadieLink, type ToadieLinkProblem } from "../utils/toadieLinks";
import SearchPicker, { type PickedOption } from "./SearchPicker";

const PROBLEM_LABELS: Record<ToadieLinkProblem, ParseKeys> = {
  address: "assets.toadie.linkProblem.address",
  site: "assets.toadie.linkProblem.site",
  entity: "assets.toadie.linkProblem.entity",
};

/** What an option of the entity search stands for: the two keys, which the form's fields take. */
const optionValue = (blueprint: string, identifier: string) => JSON.stringify([blueprint, identifier]);

async function findEntities(term: string) {
  const found = await searchToadieEntities(term);
  const options = found.items.map((entity) => ({
    value: optionValue(entity.blueprint, entity.identifier),
    label: toadieLabel(entity),
  }));
  return { options, more: found.truncated, copyRead: found.copyRead };
}

/**
 * Says that a database, schema or table is the same as an entity of Toadie, or is used by one. The entity is a blueprint and an
 * identifier: picked from a search of the server's copy of Toadie (offered only where there is a copy), taken out of the address of
 * its page that is pasted (taken apart in the browser: pasting sends nothing to Toadie), or typed, also for an entity that the copy
 * does not have.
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
  const [picked, setPicked] = useState<PickedOption | null>(null);
  const searchBox = useRef<HTMLInputElement>(null);
  // Clearing takes the clear button off the page with the pick: the keyboard goes back to the search box.
  const keepFocus = useFocusAfterRemoval(searchBox);
  // The first entities also say whether there is a copy to search. A failed read offers the search, which says what failed; and
  // it stays offered while that is read again (`isFetched`, where `isError` would take the search away and bring it back).
  const first = useQuery({ queryKey: [...TOADIE_ENTITIES_KEY, ""], queryFn: () => findEntities("") });
  const searchable = first.isFetched && first.data?.copyRead !== false;
  // A pick stands only while the fields hold what it filled in.
  const shownPick = picked?.value === optionValue(blueprint, identifier) ? picked : null;

  function pick(option: PickedOption | null) {
    if (option === null) keepFocus();
    const [pickedBlueprint, pickedIdentifier] = option ? (JSON.parse(option.value) as [string, string]) : ["", ""];
    setPicked(option);
    setBlueprint(pickedBlueprint);
    setIdentifier(pickedIdentifier);
    // What was pasted before is not what the fields hold now.
    setLink("");
    setProblem(null);
  }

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
          data={TOADIE_REFERENCE_KINDS.map((k) => ({ value: k, label: t(TOADIE_KIND_OPTIONS[k]) }))}
          value={kind}
          onChange={(value) => setKind(TOADIE_REFERENCE_KINDS.find((k) => k === value) ?? "SAME")}
          allowDeselect={false}
        />
        {searchable && (
          <div>
            <SearchPicker
              label={t("assets.toadie.search.label")}
              description={t("assets.toadie.search.hint")}
              placeholder={t("assets.toadie.search.placeholder")}
              clearLabel={t("assets.toadie.search.clear")}
              noMatchLabel={t("assets.toadie.search.noMatch")}
              moreLabel={t("assets.toadie.search.more")}
              queryKey={TOADIE_ENTITIES_KEY}
              search={findEntities}
              picked={shownPick}
              onPick={pick}
              maxLength={TOADIE_SEARCH_MAX}
              inputRef={searchBox}
            />
          </div>
        )}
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
              {/* Busy without a database is a reading of Toadie that is being published. */}
              {busyDatabases(save.error)?.length === 0
                ? t("assets.toadie.readingBusy")
                : saveErrorMessage(save.error, t, {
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
