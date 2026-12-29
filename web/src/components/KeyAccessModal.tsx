import { useEffect, useRef, useState, type FormEvent } from "react";
import type { TFunction } from "i18next";
import { Alert, Button, Group, Modal, Stack, Text } from "@mantine/core";
import { useQueryClient, type QueryClient } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ApiError, ownsCurrentSession, sessionBoundary } from "../api/http";
import { getIntegrationClient, type IntegrationClient, setIntegrationClientAccess } from "../api/integrationClients";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useOpening } from "../hooks/useOpening";
import { accessBody, type AccessDraft, accessOf } from "../utils/keyAccess";
import { accessBusyMessage, dropDeletedDatabases } from "../utils/keyAccessErrors";
import { busyDatabases, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import KeyAccessFields from "./KeyAccessFields";

const ACCESS_CHANGED = "urn:hypatia:access-changed";

/** What a refused save leaves the dialog with. */
type Refusal = {
  message: string;
  /** What the form shows from now on, where it is not what was typed. */
  draft?: AccessDraft;
  revision?: number;
  /** Fields anywhere in the form may show something else now: the person is sent to its top. */
  fromTop?: boolean;
  /** The key is revoked or gone: nothing of it can be saved. */
  dead?: boolean;
};

type Edit = { client: IntegrationClient; draft: AccessDraft; revision: number };

/**
 * The dialog that changes what a live key may do and reach. Kept mounted and toggled by `opened`; `useOpening` starts the
 * form anew each time. `onDead` is told of a key that turns out to be revoked or gone.
 */
export default function KeyAccessModal({
  opened,
  client,
  onClose,
  onDead,
}: {
  opened: boolean;
  client: IntegrationClient | null;
  onClose: () => void;
  onDead: (clientId: number) => void;
}) {
  const { t } = useTranslation();
  const [saving, setSaving] = useState(false);
  const opening = useOpening(opened);
  return (
    <Modal
      opened={opened}
      onClose={() => {
        if (!saving) onClose();
      }}
      title={client ? t("integration.editTitle", { name: client.name }) : ""}
      styles={{ title: { overflowWrap: "anywhere", minWidth: 0 } }}
      centered
    >
      {client && (
        <KeyAccessForm
          key={`${client.id}:${opening}`}
          client={client}
          saving={saving}
          onSaving={setSaving}
          onClose={onClose}
          onDead={onDead}
        />
      )}
    </Modal>
  );
}

function KeyAccessForm({
  client,
  saving,
  onSaving,
  onClose,
  onDead,
}: {
  client: IntegrationClient;
  saving: boolean;
  onSaving: (saving: boolean) => void;
  onClose: () => void;
  onDead: (clientId: number) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [draft, setDraft] = useState(() => accessOf(client));
  const [revision, setRevision] = useState(client.accessRevision);
  const [problem, setProblem] = useState<Refusal | null>(null);
  const [dead, setDead] = useState(false);
  const save = useRef<HTMLButtonElement>(null);
  const cancel = useRef<HTMLButtonElement>(null);
  const scope = useRef<HTMLInputElement>(null);
  const notice = useRef<HTMLDivElement>(null);
  useFocusAfterFailure(problem !== null && !problem.fromTop, () => (dead ? cancel.current : save.current));
  useEffect(() => {
    if (!problem?.fromTop) return;
    // The message is above the first field: brought to the middle, the dialog is at its top. The focus must not move it again.
    notice.current?.scrollIntoView?.({ block: "center" });
    scope.current?.focus({ preventScroll: true });
  }, [problem]);
  // A form that leaves while it saves (another session) must not leave the dialog locked.
  useEffect(() => () => onSaving(false), [onSaving]);

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (saving || dead) return;
    const owner = sessionBoundary();
    onSaving(true);
    setProblem(null);
    try {
      await setIntegrationClientAccess(client.id, accessBody(draft), revision);
      if (!ownsCurrentSession(owner)) return;
      await queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
      if (!ownsCurrentSession(owner)) return;
      showSuccessToast(t("integration.toast.saved"));
      onClose();
    } catch (err) {
      if (!ownsCurrentSession(owner)) return;
      const refusal = await explain(err, { client, draft, revision }, queryClient, t);
      if (!ownsCurrentSession(owner)) return;
      setProblem(refusal);
      if (refusal.draft) setDraft(refusal.draft);
      if (refusal.revision !== undefined) setRevision(refusal.revision);
      if (refusal.dead) {
        setDead(true);
        onDead(client.id);
        void queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
      }
    } finally {
      if (ownsCurrentSession(owner)) onSaving(false);
    }
  }

  const alert = problem && (
    <Alert ref={notice} color="red" variant="light" title={t("integration.error.accessTitle")}>
      {problem.message}
    </Alert>
  );

  return (
    <form onSubmit={(event) => void submit(event)} noValidate>
      <Stack gap="md">
        {problem?.fromTop && alert}
        <KeyAccessFields
          value={draft}
          onChange={(next) => {
            setDraft(next);
            // A message by the buttons goes with the next change; one at the top stays, as taking it away would move the fields.
            setProblem((current) => (current?.fromTop ? current : null));
          }}
          disabled={saving || dead}
          scopeRef={scope}
        />
        <Text size="sm">{t("integration.access.applies")}</Text>
        <Text size="sm">{t("integration.access.waiting")}</Text>
        {!problem?.fromTop && alert}
        <Group justify="flex-end" gap="sm">
          <Button ref={cancel} variant="default" onClick={onClose} disabled={saving}>
            {t("common.action.cancel")}
          </Button>
          <Button ref={save} type="submit" loading={saving} disabled={dead}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}

/** Why the save was refused, and what has been read anew because of it. Nothing is saved by itself. */
async function explain(err: unknown, edit: Edit, cache: QueryClient, t: TFunction): Promise<Refusal> {
  // Before the other 409s: the key is as it was, and the form as typed can be saved again.
  const busy = busyDatabases(err);
  if (busy) return { message: accessBusyMessage(busy, t) };
  if (err instanceof ApiError && err.status === 409) {
    if (err.type !== ACCESS_CHANGED) return { message: t("integration.error.alreadyRevoked"), dead: true };
    return readAnew(edit, cache, t);
  }
  if (err instanceof ApiError && err.status === 404) return { message: t("integration.error.gone"), dead: true };
  if (err instanceof ApiError && err.status === 400) {
    const left = await dropDeletedDatabases(cache, edit.draft);
    return left === edit.draft
      ? { message: t("integration.error.invalidAccess") }
      : { message: t("integration.error.databaseDeleted"), draft: left };
  }
  return {
    message: saveErrorMessage(err, t, {
      forbidden: "integration.error.permission",
      failedStatus: "common.error.saveFailedStatus",
      failed: "common.error.saveFailedNetwork",
    }),
  };
}

/** The key changed meanwhile: its state now, for the form. */
async function readAnew(edit: Edit, queryClient: QueryClient, t: TFunction): Promise<Refusal> {
  // The key may have created a database, which is then on its lists: the names are read again with it.
  void queryClient.invalidateQueries({ queryKey: ["databases"] });
  void queryClient.invalidateQueries({ queryKey: ["integrationClients"] });
  try {
    const fresh = await getIntegrationClient(edit.client.id);
    const now = { draft: accessOf(fresh), revision: fresh.accessRevision };
    if (fresh.revoked) return { ...now, message: t("integration.error.alreadyRevoked"), dead: true };
    return { ...now, message: t("integration.error.accessChanged"), fromTop: true };
  } catch (err) {
    if (err instanceof ApiError && err.status === 404) return { message: t("integration.error.gone"), dead: true };
    return { message: t("integration.error.reloadFailed") };
  }
}
