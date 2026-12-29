import { useState, type FormEvent } from "react";
import { Alert, Button, Group, Modal, Stack, Textarea, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { createOwner, updateOwner, type Owner, type OwnerRequest } from "../api/owners";
import { TOADIE_ENTITIES_KEY } from "../api/toadie";
import { useOwners } from "../hooks/useOwners";
import { charCountDescription } from "../utils/charCount";
import { OWNER_CONTACT_MAX, OWNER_DESCRIPTION_MAX, OWNER_KEY_MAX, OWNER_NAME_MAX } from "../utils/limits";
import { invalidateAfterOwnerChange } from "../utils/ownerInvalidation";
import { applyTeamChoice, teamErrorMessage, type TeamChoice, type TeamFailure } from "../utils/ownerTeam";
import { REGISTRY_KEY_PATTERN } from "../utils/registryKey";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import OwnerTeamField from "./OwnerTeamField";

/**
 * One form for adding and editing an owner; `owner` null means add. Saving is one request for the owner and, where something was
 * chosen for its team of Toadie, a second one for the tie. Where only the second fails the form stays and says both.
 */
export default function OwnerFormModal({
  opened,
  opening,
  onClose,
  owner,
}: {
  opened: boolean;
  /** `useModalTarget`'s: a form opened again before it has faded out must not remember the owner it just added. */
  opening: number;
  onClose: () => void;
  owner: Owner | null;
}) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  return (
    <Modal
      opened={opened}
      // A form that is closed while it saves would take the word that its tie failed with it.
      onClose={() => {
        if (!saving) onClose();
      }}
      title={t(owner ? "owners.form.editTitle" : "owners.form.createTitle")}
      centered
    >
      <OwnerForm key={opening} owner={owner} onSaving={setSaving} onClose={onClose} />
    </Modal>
  );
}

function OwnerForm({ owner, onSaving, onClose }: { owner: Owner | null; onSaving: (saving: boolean) => void; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [key, setKey] = useState(owner?.key ?? "");
  const [name, setName] = useState(owner?.name ?? "");
  const [contact, setContact] = useState(owner?.contact ?? "");
  const [description, setDescription] = useState(owner?.description ?? "");

  const [choice, setChoice] = useState<TeamChoice>(undefined);
  // An owner that this form added and could not tie: saving again changes it and adds no other.
  const [addedId, setAddedId] = useState<number>();
  const id = owner?.id ?? addedId;

  // The list says what the owner is now: its tie, and the name that came with it.
  const owners = useOwners().data ?? [];
  const stored = owners.find((candidate) => candidate.id === id) ?? owner;
  const team = stored?.toadieTeam ?? null;
  // While it is tied the server keeps the name it has.
  const sentName = stored && team ? stored.name : name.trim();

  const keyValid = REGISTRY_KEY_PATTERN.test(key);
  const valid = keyValid && sentName !== "";

  const mutation = useMutation({
    mutationFn: async () => {
      const body: OwnerRequest = {
        key,
        name: sentName,
        contact: contact.trim() === "" ? null : contact.trim(),
        description: description.trim() === "" ? null : description.trim(),
      };
      let savedId = id;
      if (savedId === undefined) {
        savedId = (await createOwner(body)).id;
        setAddedId(savedId);
      } else {
        await updateOwner(savedId, body);
      }
      return applyTeamChoice(savedId, choice, team !== null);
    },
    onMutate: () => onSaving(true),
    onError: () => onSaving(false),
    onSuccess: async (failure) => {
      if (!failure) {
        // Not once the lists are read again: the form may be open anew by then.
        onSaving(false);
        showSuccessToast(t(owner ? "owners.toast.saved" : "owners.toast.created"));
        onClose();
      } else {
        // A team that was refused may be gone from the copy: the picker searches it again.
        void queryClient.invalidateQueries({ queryKey: TOADIE_ENTITIES_KEY });
      }
      await invalidateAfterOwnerChange(queryClient);
      // The failure is on screen from here, so the form may close again.
      if (failure) onSaving(false);
    },
  });

  function teamFailureTitle({ step }: TeamFailure): string {
    if (step === "untie") return t("owners.form.savedNotUntied");
    return t(owner ? "owners.form.savedNotTied" : "owners.form.addedNotTied");
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (valid && !mutation.isPending) mutation.mutate();
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md">
        <TextInput
          label={t("owners.form.key")}
          description={t("owners.form.keyHint")}
          value={key}
          onChange={(e) => setKey(e.currentTarget.value)}
          maxLength={OWNER_KEY_MAX}
          error={key !== "" && !keyValid ? t("owners.form.keyInvalid") : undefined}
          required
          data-autofocus
        />
        <TextInput
          label={t("common.field.name")}
          value={team ? sentName : name}
          onChange={(e) => setName(e.currentTarget.value)}
          maxLength={OWNER_NAME_MAX}
          readOnly={team !== null}
          description={team ? t("owners.team.nameLocked") : charCountDescription(name.length, OWNER_NAME_MAX)}
          required
        />
        <TextInput
          label={t("owners.form.contact")}
          value={contact}
          onChange={(e) => setContact(e.currentTarget.value)}
          maxLength={OWNER_CONTACT_MAX}
          description={
            <>
              {t("owners.form.contactHint")} {charCountDescription(contact.length, OWNER_CONTACT_MAX)}
            </>
          }
        />
        <Textarea
          label={t("owners.form.description")}
          value={description}
          onChange={(e) => setDescription(e.currentTarget.value)}
          maxLength={OWNER_DESCRIPTION_MAX}
          description={charCountDescription(description.length, OWNER_DESCRIPTION_MAX)}
          autosize
          minRows={2}
          maxRows={6}
        />
        <OwnerTeamField team={team} choice={choice} onChoose={setChoice} />
        {mutation.data && (
          <Alert color="red" variant="light" title={teamFailureTitle(mutation.data)}>
            {teamErrorMessage(mutation.data, owners, t)}
          </Alert>
        )}
        {mutation.isError && (
          <Alert color="red" variant="light" title={t(id === undefined ? "owners.form.createFailed" : "owners.form.saveFailed")}>
            {saveErrorMessage(mutation.error, t, {
              forbidden: "owners.error.permission",
              notFound: "owners.error.gone",
              conflict: "owners.error.taken",
              invalid: "owners.error.invalid",
              failedStatus: id === undefined ? "common.error.createFailedStatus" : "common.error.saveFailedStatus",
              failed: id === undefined ? "common.error.createFailedNetwork" : "common.error.saveFailedNetwork",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={mutation.isPending} disabled={!valid}>
            {t(id === undefined ? "common.action.create" : "common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
