import { useState } from "react";
import { Alert, Button, Group, Modal, SegmentedControl, Stack, Text, TextInput } from "@mantine/core";
import { useMutation } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import type { QueryVisibility, SavedQueryRequest } from "../api/queries";
import { useOpening } from "../hooks/useOpening";
import { SAVED_QUERY_NAME_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";

/**
 * Names and shares a saved query: creating one from the editor's text, or renaming and re-sharing one
 * the viewer owns. `save` performs the request; the modal stays open and shows the failure inline.
 * The modal itself stays mounted (so closing returns the focus to the button that opened it); `useOpening` starts
 * its form from the initial values each time.
 */
export default function SavedQueryModal({
  opened,
  title,
  initial,
  save,
  onClose,
}: {
  opened: boolean;
  title: string;
  initial: { name: string; visibility: QueryVisibility };
  save: (values: Pick<SavedQueryRequest, "name" | "visibility">) => Promise<unknown>;
  onClose: () => void;
}) {
  const opening = useOpening(opened);
  return (
    <Modal opened={opened} onClose={onClose} title={title} centered>
      <SavedQueryForm key={opening} initial={initial} save={save} onClose={onClose} />
    </Modal>
  );
}

function SavedQueryForm({
  initial,
  save,
  onClose,
}: {
  initial: { name: string; visibility: QueryVisibility };
  save: (values: Pick<SavedQueryRequest, "name" | "visibility">) => Promise<unknown>;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const [name, setName] = useState(initial.name);
  const [visibility, setVisibility] = useState<QueryVisibility>(initial.visibility);
  const mutation = useMutation({
    mutationFn: () => save({ name: name.trim(), visibility }),
    onSuccess: onClose,
  });

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        mutation.mutate();
      }}
    >
      <Stack gap="md">
        <TextInput
          label={t("queries.saved.name")}
          value={name}
          onChange={(event) => setName(event.currentTarget.value)}
          maxLength={SAVED_QUERY_NAME_MAX}
          required
          data-autofocus
        />
        <Stack gap={4}>
          <Text size="sm" fw={500} id="saved-query-visibility">
            {t("queries.saved.visibility")}
          </Text>
          <SegmentedControl
            aria-labelledby="saved-query-visibility"
            value={visibility}
            onChange={(value) => setVisibility(value === "PUBLIC" ? "PUBLIC" : "PRIVATE")}
            data={[
              { value: "PRIVATE", label: t("queries.saved.PRIVATE") },
              { value: "PUBLIC", label: t("queries.saved.PUBLIC") },
            ]}
          />
          <Text size="xs" c="dimmed">
            {t(visibility === "PUBLIC" ? "queries.saved.PUBLICHint" : "queries.saved.PRIVATEHint")}
          </Text>
        </Stack>
        {mutation.isError && (
          <Alert color="red" variant="light" title={t("queries.saved.saveFailed")}>
            {saveErrorMessage(mutation.error, t, {
              invalid: "queries.saved.invalid",
              forbidden: "queries.saved.forbidden",
              notFound: "queries.saved.notFound",
              conflict: "queries.saved.nameTaken",
              failedStatus: "common.error.saveFailedStatus",
              failed: "common.error.saveFailedNetwork",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={mutation.isPending} disabled={name.trim() === ""}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
