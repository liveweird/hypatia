import { useRef, type ReactNode } from "react";
import { Alert, Button, Group, Modal, Stack, Text, type MantineColor } from "@mantine/core";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";

/**
 * The shared confirm-before-acting modal (used by the feature-flags bulk
 * actions): a message plus a neutral cancel and a confirm button whose `loading` blocks
 * cancel/close while the action runs. Labels arrive already translated — they differ per
 * flow. A failed action puts its `error` (already translated) in the dialog, which stays
 * open for another try, unless the caller says with `confirmDisabled` that another would be
 * answered the same. Row-deletion flows paired with useDeleteConfirm keep using
 * ConfirmDeleteModal.
 */
export default function ConfirmActionModal({
  opened,
  onClose,
  title,
  message,
  cancelLabel,
  confirmLabel,
  onConfirm,
  loading = false,
  confirmDisabled = false,
  confirmColor = "red",
  error = null,
}: {
  opened: boolean;
  onClose: () => void;
  title: string;
  message: ReactNode;
  cancelLabel: string;
  confirmLabel: string;
  onConfirm: () => void;
  loading?: boolean;
  confirmDisabled?: boolean;
  confirmColor?: MantineColor;
  error?: { title: string; message: string } | null;
}) {
  const button = useRef<HTMLButtonElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  useFocusAfterFailure(error !== null, () => (confirmDisabled ? cancel.current : button.current));
  return (
    <Modal
      opened={opened}
      onClose={() => {
        if (!loading) onClose();
      }}
      title={title}
      centered
    >
      <Stack gap="md">
        <Text style={{ overflowWrap: "anywhere" }}>{message}</Text>
        {error && (
          <Alert color="red" variant="light" title={error.title}>
            {error.message}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button ref={cancel} variant="default" onClick={onClose} disabled={loading}>
            {cancelLabel}
          </Button>
          <Button ref={button} color={confirmColor} onClick={onConfirm} loading={loading} disabled={confirmDisabled}>
            {confirmLabel}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
