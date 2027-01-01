import { useState } from "react";
import { Alert, Button, Group, Modal, SegmentedControl, Stack, Text, TextInput } from "@mantine/core";
import { useMutation } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { SAVED_FILTER_LIMIT_TYPE, type FilterVisibility } from "../api/savedFilters";
import { useOpening } from "../hooks/useOpening";
import { SAVED_FILTER_NAME_MAX } from "../utils/limits";
import { saveErrorMessage } from "../utils/saveError";

type Values = { name: string; visibility: FilterVisibility };

type Props = {
  initial: Values;
  /** What the person should know about what is about to be saved. */
  hint?: string;
  save: (values: Values) => Promise<unknown>;
  onClose: () => void;
};

/** A `409` is either a name that is taken or no room for one more, told apart by the problem's type. */
function failureOf(error: unknown, t: TFunction): string {
  if (error instanceof ApiError && error.type === SAVED_FILTER_LIMIT_TYPE) return t("common.saved.limit");
  return saveErrorMessage(error, t, {
    invalid: "common.saved.invalid",
    forbidden: "common.saved.forbidden",
    notFound: "common.saved.notFound",
    conflict: "common.saved.nameTaken",
    failedStatus: "common.error.saveFailedStatus",
    failed: "common.error.saveFailedNetwork",
  });
}

/**
 * Names and shares saved filters: saving what is on screen as new ones, or renaming and re-sharing the viewer's own. The modal
 * stays open and shows a failure inline. Whoever opens it says where the keyboard goes after: what opened it is a menu item, which
 * is gone by then.
 */
export default function SavedFilterModal({ opened, title, ...form }: Props & { opened: boolean; title: string }) {
  const opening = useOpening(opened);
  return (
    <Modal opened={opened} onClose={form.onClose} title={title} centered returnFocus={false}>
      <SavedFilterForm key={opening} {...form} />
    </Modal>
  );
}

function SavedFilterForm({ initial, hint, save, onClose }: Props) {
  const { t } = useTranslation();
  const [name, setName] = useState(initial.name);
  const [visibility, setVisibility] = useState<FilterVisibility>(initial.visibility);
  const mutation = useMutation({ mutationFn: () => save({ name: name.trim(), visibility }) });

  return (
    <form
      onSubmit={(event) => {
        event.preventDefault();
        // Given with the call, so that it does not run once this form is gone: closed and opened anew, the dialog is another's.
        mutation.mutate(undefined, { onSuccess: onClose });
      }}
    >
      <Stack gap="md">
        <TextInput
          label={t("common.saved.name")}
          value={name}
          onChange={(event) => setName(event.currentTarget.value)}
          maxLength={SAVED_FILTER_NAME_MAX}
          required
          data-autofocus
        />
        <Stack gap={4}>
          <Text size="sm" fw={500} id="saved-filter-visibility">
            {t("common.saved.visibility")}
          </Text>
          <SegmentedControl
            aria-labelledby="saved-filter-visibility"
            value={visibility}
            onChange={(value) => setVisibility(value === "PUBLIC" ? "PUBLIC" : "PRIVATE")}
            data={[
              { value: "PRIVATE", label: t("common.saved.PRIVATE") },
              { value: "PUBLIC", label: t("common.saved.PUBLIC") },
            ]}
          />
          <Text size="xs" c="dimmed">
            {t(visibility === "PUBLIC" ? "common.saved.PUBLICHint" : "common.saved.PRIVATEHint")}
          </Text>
        </Stack>
        {hint && (
          <Text size="xs" c="dimmed">
            {hint}
          </Text>
        )}
        {mutation.isError && (
          <Alert color="red" variant="light" title={t("common.saved.saveFailed")}>
            {failureOf(mutation.error, t)}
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
