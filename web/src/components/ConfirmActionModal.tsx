import type { ReactNode } from "react";
import { Alert, Button, Group, Modal, Stack, Text, type MantineColor } from "@mantine/core";

/**
 * The shared confirm-before-acting modal (used by the feature-flags bulk
 * actions): a message plus a neutral cancel and a confirm button whose `loading` blocks
 * cancel/close while the action runs. Labels arrive already translated — they differ per
 * flow. A failed action puts its `error` (already translated) in the dialog, which stays
 * open for another try. Row-deletion flows paired with useDeleteConfirm keep using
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
  confirmColor?: MantineColor;
  error?: { title: string; message: string } | null;
}) {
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
        <Text>{message}</Text>
        {error && (
          <Alert color="red" variant="light" title={error.title}>
            {error.message}
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={loading}>
            {cancelLabel}
          </Button>
          <Button color={confirmColor} onClick={onConfirm} loading={loading}>
            {confirmLabel}
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
