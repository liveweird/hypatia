import { useState, type FormEvent } from "react";
import { Alert, Button, Group, Modal, Stack, Textarea, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { createOwner, updateOwner, type Owner, type OwnerRequest } from "../api/owners";
import { charCountDescription } from "../utils/charCount";
import { OWNER_CONTACT_MAX, OWNER_DESCRIPTION_MAX, OWNER_KEY_MAX, OWNER_NAME_MAX } from "../utils/limits";
import { invalidateAfterOwnerChange } from "../utils/ownerInvalidation";
import { REGISTRY_KEY_PATTERN } from "../utils/registryKey";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

/** One form for adding and editing an owner; `owner` null means add. */
export default function OwnerFormModal({ opened, onClose, owner }: { opened: boolean; onClose: () => void; owner: Owner | null }) {
  const { t } = useTranslation();
  return (
    <Modal opened={opened} onClose={onClose} title={t(owner ? "owners.form.editTitle" : "owners.form.createTitle")} centered>
      <OwnerForm owner={owner} onClose={onClose} />
    </Modal>
  );
}

function OwnerForm({ owner, onClose }: { owner: Owner | null; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [key, setKey] = useState(owner?.key ?? "");
  const [name, setName] = useState(owner?.name ?? "");
  const [contact, setContact] = useState(owner?.contact ?? "");
  const [description, setDescription] = useState(owner?.description ?? "");

  const keyValid = REGISTRY_KEY_PATTERN.test(key);
  const valid = keyValid && name.trim() !== "";

  const mutation = useMutation({
    mutationFn: async () => {
      const body: OwnerRequest = {
        key,
        name: name.trim(),
        contact: contact.trim() === "" ? null : contact.trim(),
        description: description.trim() === "" ? null : description.trim(),
      };
      if (owner) await updateOwner(owner.id, body);
      else await createOwner(body);
    },
    onSuccess: async () => {
      showSuccessToast(t(owner ? "owners.toast.saved" : "owners.toast.created"));
      onClose();
      await invalidateAfterOwnerChange(queryClient);
    },
  });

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
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          maxLength={OWNER_NAME_MAX}
          description={charCountDescription(name.length, OWNER_NAME_MAX)}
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
        {mutation.isError && (
          <Alert color="red" variant="light" title={t(owner ? "owners.form.saveFailed" : "owners.form.createFailed")}>
            {saveErrorMessage(mutation.error, t, {
              forbidden: "owners.error.permission",
              notFound: "owners.error.gone",
              conflict: "owners.error.taken",
              invalid: "owners.error.invalid",
              failedStatus: owner ? "common.error.saveFailedStatus" : "common.error.createFailedStatus",
              failed: owner ? "common.error.saveFailedNetwork" : "common.error.createFailedNetwork",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={mutation.isPending} disabled={!valid}>
            {t(owner ? "common.action.save" : "common.action.create")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
