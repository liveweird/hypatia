import { useState } from "react";
import { Alert, Button, Code, FileInput, Group, Modal, Stack, Switch, Text, Textarea } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { importSchemaDocument, type SchemaDocumentRequest } from "../api/databases";
import { useOpening } from "../hooks/useOpening";
import { invalidateAfterImport } from "../utils/importInvalidation";
import { saveErrorMessage } from "../utils/saveError";

const EXAMPLE = `{
  "schemas": [
    {
      "name": "public",
      "tables": [
        {
          "name": "orders",
          "comment": "One row per order",
          "columns": [
            { "name": "id", "dataType": "bigint", "nullable": false },
            { "name": "customer_id", "dataType": "bigint" }
          ],
          "keys": [{ "kind": "PRIMARY_KEY", "name": "orders_pkey", "columns": ["id"] }],
          "references": [{ "columns": ["customer_id"], "targetTable": "customers", "targetColumns": ["id"] }]
        }
      ]
    }
  ]
}`;

/** The schemas of a pasted document: either `{ "schemas": [...] }` or the bare list; null when it is neither. */
function schemasOf(text: string): SchemaDocumentRequest["schemas"] | null {
  let parsed: unknown;
  try {
    parsed = JSON.parse(text);
  } catch {
    return null;
  }
  const list = Array.isArray(parsed) ? parsed : (parsed as { schemas?: unknown } | null)?.schemas;
  return Array.isArray(list) ? (list as SchemaDocumentRequest["schemas"]) : null;
}

/** Imports a schema described as JSON: pasted or read from a file; the result opens in the run drawer. */
export default function SchemaDocumentModal({
  databaseId,
  opened,
  onClose,
  onFinished,
}: {
  databaseId: number;
  opened: boolean;
  onClose: () => void;
  onFinished: (runId: number) => void;
}) {
  const { t } = useTranslation();
  const opening = useOpening(opened);
  return (
    <Modal opened={opened} onClose={onClose} title={t("databases.document.title")} centered size="lg">
      <DocumentForm key={opening} databaseId={databaseId} onClose={onClose} onFinished={onFinished} />
    </Modal>
  );
}

function DocumentForm({
  databaseId,
  onClose,
  onFinished,
}: {
  databaseId: number;
  onClose: () => void;
  onFinished: (runId: number) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [text, setText] = useState("");
  const [complete, setComplete] = useState(false);
  const [preview, setPreview] = useState(false);
  const [fileProblem, setFileProblem] = useState(false);
  const schemas = text.trim() === "" ? null : schemasOf(text);

  const mutation = useMutation({
    mutationFn: (list: NonNullable<typeof schemas>) => importSchemaDocument(databaseId, { preview, complete, schemas: list }),
    onSuccess: async (detail) => {
      onClose();
      onFinished(detail.run.id);
      await invalidateAfterImport(queryClient);
    },
    // A refused document has still left a FAILED run on the server, so the history shows it too.
    onError: () => queryClient.invalidateQueries({ queryKey: ["databases", databaseId, "runs"] }),
  });

  async function pick(file: File | null) {
    setFileProblem(false);
    if (!file) return;
    try {
      setText(await file.text());
    } catch {
      setFileProblem(true);
    }
  }

  const error = mutation.error;
  return (
    <Stack gap="md">
      <Text size="sm">{t("databases.document.intro")}</Text>
      <Stack gap={4}>
        <Text size="xs" c="dimmed">
          {t("databases.document.exampleCaption")}
        </Text>
        <Code block fz="xs" style={{ overflowX: "auto" }}>
          {EXAMPLE}
        </Code>
      </Stack>
      <FileInput
        label={t("databases.document.file")}
        placeholder={t("databases.document.filePlaceholder")}
        accept=".json,application/json"
        onChange={(file) => void pick(file)}
        clearable
      />
      {fileProblem && (
        <Alert color="red" variant="light">
          {t("databases.document.fileFailed")}
        </Alert>
      )}
      <Textarea
        label={t("databases.document.text")}
        value={text}
        onChange={(e) => setText(e.currentTarget.value)}
        autosize
        minRows={6}
        maxRows={14}
        styles={{ input: { fontFamily: "var(--mantine-font-family-monospace)", fontSize: "var(--mantine-font-size-xs)" } }}
        error={text.trim() !== "" && schemas === null ? t("databases.document.notADocument") : undefined}
      />
      <Switch
        label={t("databases.document.complete")}
        description={t("databases.document.completeHint")}
        checked={complete}
        onChange={(e) => setComplete(e.currentTarget.checked)}
      />
      <Switch
        label={t("databases.document.preview")}
        description={t("databases.document.previewHint")}
        checked={preview}
        onChange={(e) => setPreview(e.currentTarget.checked)}
      />
      {mutation.isError && (
        <Alert color="red" variant="light" title={t("databases.document.failed")}>
          {/* A 400 carries the server's own account of what is wrong with the document. */}
          {error instanceof ApiError && error.status === 400 && error.detail
            ? error.detail
            : saveErrorMessage(error, t, {
                forbidden: "databases.error.permission",
                notFound: "databases.error.gone",
                conflict: "databases.error.importRunning",
                tooManyRequests: "databases.error.importsBusy",
                invalid: "databases.document.rejected",
                failedStatus: "common.error.actionFailedStatus",
                failed: "common.error.actionFailed",
              })}
        </Alert>
      )}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
          {t("common.action.cancel")}
        </Button>
        <Button
          loading={mutation.isPending}
          disabled={schemas === null}
          onClick={() => schemas && mutation.mutate(schemas)}
        >
          {t(preview ? "databases.document.runPreview" : "databases.document.run")}
        </Button>
      </Group>
    </Stack>
  );
}
