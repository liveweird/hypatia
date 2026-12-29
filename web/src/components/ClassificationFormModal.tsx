import { useState, type FormEvent } from "react";
import { Alert, Button, ColorSwatch, Group, Modal, NumberInput, Select, Stack, Textarea, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import {
  CLASSIFICATION_CATEGORIES,
  CLASSIFICATION_COLORS,
  createClassification,
  updateClassification,
  type Classification,
  type ClassificationCategory,
  type ClassificationColor,
  type ClassificationRequest,
} from "../api/classifications";
import { useOpening } from "../hooks/useOpening";
import { charCountDescription } from "../utils/charCount";
import { invalidateAfterClassificationChange } from "../utils/classificationInvalidation";
import { CATEGORY_KEYS } from "../utils/classificationVocabulary";
import {
  CLASSIFICATION_DESCRIPTION_MAX,
  CLASSIFICATION_KEY_MAX,
  CLASSIFICATION_NAME_MAX,
  CLASSIFICATION_POSITION_MAX,
} from "../utils/limits";
import { REGISTRY_KEY_PATTERN } from "../utils/registryKey";
import { saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const swatch = (color: string) => <ColorSwatch size={14} color={`var(--mantine-color-${color}-6)`} />;

/** One form for adding and editing a classification; `classification` null means add. */
export default function ClassificationFormModal({
  opened,
  onClose,
  classification,
  nextPosition,
}: {
  opened: boolean;
  onClose: () => void;
  classification: Classification | null;
  nextPosition: number;
}) {
  const { t } = useTranslation();
  const opening = useOpening(opened);
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={t(classification ? "classifications.form.editTitle" : "classifications.form.createTitle")}
      centered
    >
      <ClassificationForm key={opening} classification={classification} nextPosition={nextPosition} onClose={onClose} />
    </Modal>
  );
}

function ClassificationForm({
  classification,
  nextPosition,
  onClose,
}: {
  classification: Classification | null;
  nextPosition: number;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [key, setKey] = useState(classification?.key ?? "");
  const [name, setName] = useState(classification?.name ?? "");
  const [category, setCategory] = useState<ClassificationCategory>(classification?.category ?? "OTHER");
  const [description, setDescription] = useState(classification?.description ?? "");
  const [color, setColor] = useState<ClassificationColor>(classification?.color ?? "gray");
  const [position, setPosition] = useState<number | string>(classification?.position ?? nextPosition);

  const keyValid = REGISTRY_KEY_PATTERN.test(key);
  const positionValid = typeof position === "number" && position >= 0 && position <= CLASSIFICATION_POSITION_MAX;
  const valid = keyValid && name.trim() !== "" && positionValid;

  const mutation = useMutation({
    mutationFn: async () => {
      const body: ClassificationRequest = {
        key,
        name: name.trim(),
        category,
        description: description.trim() === "" ? null : description.trim(),
        color,
        position: position as number,
      };
      if (classification) await updateClassification(classification.id, body);
      else await createClassification(body);
    },
    onSuccess: async () => {
      showSuccessToast(t(classification ? "classifications.toast.saved" : "classifications.toast.created"));
      onClose();
      await invalidateAfterClassificationChange(queryClient);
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
          label={t("classifications.form.key")}
          description={t("classifications.form.keyHint")}
          value={key}
          onChange={(e) => setKey(e.currentTarget.value)}
          maxLength={CLASSIFICATION_KEY_MAX}
          error={key !== "" && !keyValid ? t("classifications.form.keyInvalid") : undefined}
          required
          data-autofocus
        />
        <TextInput
          label={t("common.field.name")}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          maxLength={CLASSIFICATION_NAME_MAX}
          description={charCountDescription(name.length, CLASSIFICATION_NAME_MAX)}
          required
        />
        <Select
          label={t("classifications.form.category")}
          data={CLASSIFICATION_CATEGORIES.map((value) => ({ value, label: t(CATEGORY_KEYS[value]) }))}
          value={category}
          onChange={(value) => value && setCategory(value as ClassificationCategory)}
          allowDeselect={false}
        />
        <Textarea
          label={t("classifications.form.description")}
          value={description}
          onChange={(e) => setDescription(e.currentTarget.value)}
          maxLength={CLASSIFICATION_DESCRIPTION_MAX}
          description={charCountDescription(description.length, CLASSIFICATION_DESCRIPTION_MAX)}
          autosize
          minRows={2}
          maxRows={6}
        />
        <Group align="flex-start" grow wrap="wrap">
          <Select
            label={t("classifications.form.color")}
            data={CLASSIFICATION_COLORS.map((value) => ({ value, label: t(`classifications.color.${value}`) }))}
            value={color}
            onChange={(value) => value && setColor(value as ClassificationColor)}
            allowDeselect={false}
            leftSection={swatch(color)}
            renderOption={({ option }) => (
              <Group gap="xs" wrap="nowrap">
                {swatch(option.value)}
                {option.label}
              </Group>
            )}
          />
          <NumberInput
            label={t("classifications.form.position")}
            description={t("classifications.form.positionHint")}
            value={position}
            onChange={setPosition}
            min={0}
            max={CLASSIFICATION_POSITION_MAX}
            allowDecimal={false}
            allowNegative={false}
          />
        </Group>
        {mutation.isError && (
          <Alert
            color="red"
            variant="light"
            title={t(classification ? "classifications.form.saveFailed" : "classifications.form.createFailed")}
          >
            {saveErrorMessage(mutation.error, t, {
              forbidden: "classifications.error.permission",
              notFound: "classifications.error.gone",
              conflict: "classifications.error.keyTaken",
              invalid: "classifications.error.invalid",
              failedStatus: classification ? "common.error.saveFailedStatus" : "common.error.createFailedStatus",
              failed: classification ? "common.error.saveFailedNetwork" : "common.error.createFailedNetwork",
            })}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={mutation.isPending} disabled={!valid}>
            {t(classification ? "common.action.save" : "common.action.create")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
