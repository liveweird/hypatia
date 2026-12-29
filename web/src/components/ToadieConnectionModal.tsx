import { useEffect, useId, useRef, useState, type FormEvent, type RefObject } from "react";
import { Alert, Button, Group, Modal, NumberInput, PasswordInput, Stack, Switch, Text, TextInput } from "@mantine/core";
import { IconPlugConnected } from "@tabler/icons-react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import {
  TOADIE_CONNECTION_CHANGED,
  TOADIE_CONNECTION_KEY,
  TOADIE_ENTITIES_KEY,
  TOADIE_KEY,
  ToadieTooSoonError,
  getToadieConnection,
  saveToadieConnection,
  testToadieConnection,
  type ToadieConnection,
  type ToadieConnectionTest,
} from "../api/toadie";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useOpening } from "../hooks/useOpening";
import { TOADIE_ADDRESS_MAX, TOADIE_API_KEY_MAX, TOADIE_REFRESH_MAX_SECONDS } from "../utils/limits";
import { isDatabaseBusy, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import {
  connectionRequest,
  connectionTestRequest,
  draftOf,
  judgeConnection,
  rebaseConnection,
  refusedField,
  type ConnectionDraft,
  type RefusedField,
} from "../utils/toadieConnection";
import { TOADIE_PROBLEM_LABELS } from "../utils/toadieProblems";
import { showSuccessToast } from "../utils/toast";
import ToadieRelationsField from "./ToadieRelationsField";

/**
 * The dialog that sets the connection to Toadie. Kept mounted and toggled by `opened`; `useOpening` starts the form anew
 * each time, so that nothing typed, the key above all, outlives it.
 */
export default function ToadieConnectionModal({
  opened,
  connection,
  onClose,
}: {
  opened: boolean;
  connection: ToadieConnection | null;
  onClose: () => void;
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
      title={t("assets.toadie.connection.title")}
      centered
      size="lg"
    >
      {connection && <ConnectionForm key={opening} loaded={connection} onSaving={setSaving} onClose={onClose} />}
    </Modal>
  );
}

const isChanged = (error: unknown) => error instanceof ApiError && error.type === TOADIE_CONNECTION_CHANGED;

/** A test that was not made, in words. A `429` is about a test that is running or too many in a minute, and may say how long to wait. */
function testError(error: unknown, t: TFunction): string {
  if (error instanceof ToadieTooSoonError) return t("assets.toadie.connection.testTooSoon", { count: error.retryAfterSeconds });
  return saveErrorMessage(error, t, {
    forbidden: "assets.toadie.connection.permission",
    tooManyRequests: "assets.toadie.connection.testRunning",
    failedStatus: "common.error.actionFailedStatus",
    failed: "common.error.actionFailed",
  });
}

/** What is read again after a save: the state of reading and the address of links, and whatever shows what is read from Toadie. */
const CHANGED_BY_A_SAVE = [TOADIE_KEY, ["assets"], TOADIE_ENTITIES_KEY] as const;

function ConnectionForm({
  loaded,
  onSaving,
  onClose,
}: {
  loaded: ToadieConnection;
  onSaving: (saving: boolean) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [stored, setStored] = useState(loaded);
  const [draft, setDraft] = useState<ConnectionDraft>(() => draftOf(loaded));
  const [refused, setRefused] = useState<RefusedField | null>(null);
  const [reloaded, setReloaded] = useState<{ keyCleared: boolean } | null>(null);
  const address = useRef<HTMLInputElement>(null);
  const saveButton = useRef<HTMLButtonElement>(null);
  const loadButton = useRef<HTMLButtonElement>(null);
  const judged = judgeConnection(draft, stored);

  // Neither mutation is given the key as a variable, and neither is kept once the form is gone.
  const test = useMutation({
    mutationFn: () => testToadieConnection(connectionTestRequest(draft)),
    gcTime: 0,
  });
  const save = useMutation({
    mutationFn: () => saveToadieConnection(connectionRequest(draft, stored)),
    gcTime: 0,
    onMutate: () => {
      onSaving(true);
      setRefused(null);
    },
    onSuccess: async (saved) => {
      // Not once everything below is read again: the dialog may be open anew by then.
      onSaving(false);
      showSuccessToast(t("assets.toadie.connection.saved"));
      // An answer that is under way was given before the save: it must not take the connection back.
      await queryClient.cancelQueries({ queryKey: TOADIE_CONNECTION_KEY });
      queryClient.setQueryData(TOADIE_CONNECTION_KEY, saved);
      onClose();
      await Promise.all(CHANGED_BY_A_SAVE.map((queryKey) => queryClient.invalidateQueries({ queryKey })));
    },
    onError: (error) => {
      onSaving(false);
      setRefused(refusedField(error));
    },
  });
  const reload = useMutation({
    mutationFn: () => queryClient.fetchQuery({ queryKey: TOADIE_CONNECTION_KEY, queryFn: getToadieConnection, staleTime: 0 }),
    onSuccess: (fresh) => {
      const rebased = rebaseConnection(draft, stored, fresh);
      setStored(fresh);
      setDraft(rebased.draft);
      setReloaded({ keyCleared: rebased.keyCleared });
      setRefused(null);
      save.reset();
      test.reset();
    },
  });

  const conflict = isChanged(save.error);
  // A test's refusal goes with the test, so with what was tried.
  const shownRefusal = refused ?? refusedField(test.error);
  useFocusAfterFailure(save.isError && !conflict, () => saveButton.current);
  useEffect(() => {
    if (conflict) loadButton.current?.focus();
  }, [conflict]);
  useEffect(() => {
    if (reloaded) address.current?.focus();
  }, [reloaded]);

  function update(patch: Partial<ConnectionDraft>) {
    setDraft((current) => ({ ...current, ...patch }));
    const edited = Object.keys(patch);
    // An outcome belongs to the address and the key that were tried.
    if (edited.includes("baseUrl") || edited.includes("apiKey")) test.reset();
    // What the server refused is about the value as it was; a key it asked for may be answered by either of the two.
    setRefused((field) => {
      if (field === null) return null;
      if (field === "apiKeyRequired") return edited.includes("baseUrl") || edited.includes("apiKey") ? null : field;
      return edited.includes(field) ? null : field;
    });
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (judged.valid && !save.isPending) save.mutate();
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md">
        {conflict && (
          <Alert color="orange" variant="light" title={t("assets.toadie.connection.changedTitle")}>
            <Stack gap="xs" align="flex-start">
              <Text size="sm">{t("assets.toadie.connection.changed")}</Text>
              <Button ref={loadButton} size="xs" variant="default" loading={reload.isPending} onClick={() => reload.mutate()}>
                {t("assets.toadie.connection.load")}
              </Button>
              {reload.isError && <Text size="sm">{loadErrorMessage(reload.error, t)}</Text>}
            </Stack>
          </Alert>
        )}
        {reloaded && <Reloaded stored={stored} keyCleared={reloaded.keyCleared} />}
        {stored.apiKeyUnreadable && (
          <Alert color="red" variant="light" title={t("assets.toadie.connection.keyUnreadableTitle")}>
            {t("assets.toadie.connection.keyUnreadableForm")}
          </Alert>
        )}
        <AddressFields draft={draft} httpAllowed={stored.httpAllowed} refused={shownRefusal} inputRef={address} onChange={update} />
        <KeyField draft={draft} stored={stored} judged={judged} refused={shownRefusal} onChange={(apiKey) => update({ apiKey })} />
        <NumberInput
          label={t("assets.toadie.connection.refresh")}
          description={t("assets.toadie.connection.refreshHint", { min: stored.minRefreshSeconds, max: TOADIE_REFRESH_MAX_SECONDS })}
          value={draft.refreshSeconds}
          onChange={(refreshSeconds) => update({ refreshSeconds })}
          min={stored.minRefreshSeconds}
          max={TOADIE_REFRESH_MAX_SECONDS}
          // What was typed stays as typed: the field says what is wrong with it.
          clampBehavior="none"
          allowDecimal={false}
          allowNegative={false}
          error={
            (!judged.secondsValid || refused === "refreshSeconds") &&
            t("assets.toadie.connection.refreshRange", { min: stored.minRefreshSeconds, max: TOADIE_REFRESH_MAX_SECONDS })
          }
        />
        <ReadSwitch judged={judged} onChange={(enabled) => update({ enabled })} />
        <ToadieRelationsField
          value={draft.usageRelations}
          problem={judged.relationsProblem}
          refused={refused === "usageRelations"}
          onChange={(usageRelations) => update({ usageRelations })}
        />
        <TestOutcome result={test.data} />
        {test.isError && !refusedField(test.error) && (
          <Alert color="red" variant="light" title={t("assets.toadie.connection.testError")}>
            {testError(test.error, t)}
          </Alert>
        )}
        {save.isError && !conflict && !refusedField(save.error) && <SaveFailed error={save.error} />}
        <Group justify="space-between" gap="sm">
          {/* Not `disabled` while busy: the browser would take the keyboard from the button. */}
          <Button
            variant="default"
            leftSection={<IconPlugConnected size={16} />}
            disabled={!judged.canRead}
            aria-disabled={test.isPending || undefined}
            data-disabled={test.isPending || undefined}
            onClick={() => {
              if (!test.isPending) test.mutate();
            }}
          >
            {t("assets.toadie.connection.test")}
          </Button>
          <Group gap="sm">
            <Button variant="default" onClick={onClose} disabled={save.isPending}>
              {t("common.action.cancel")}
            </Button>
            <Button ref={saveButton} type="submit" loading={save.isPending} disabled={!judged.valid}>
              {t("common.action.save")}
            </Button>
          </Group>
        </Group>
      </Stack>
    </form>
  );
}

/** Whether Toadie is read. Its name is its label alone: what is said under it describes it. */
function ReadSwitch({ judged, onChange }: { judged: Judged; onChange: (enabled: boolean) => void }) {
  const { t } = useTranslation();
  const name = useId();
  return (
    <Switch
      label={<span id={name}>{t("assets.toadie.connection.read")}</span>}
      aria-labelledby={name}
      description={judged.canRead ? undefined : t("assets.toadie.connection.readNeeds")}
      error={judged.readingWithoutAddress ? t("assets.toadie.connection.readNoAddress") : undefined}
      checked={judged.reading}
      disabled={!judged.reading && !judged.canRead}
      onChange={(event) => onChange(event.currentTarget.checked)}
    />
  );
}

function AddressFields({
  draft,
  httpAllowed,
  refused,
  inputRef,
  onChange,
}: {
  draft: ConnectionDraft;
  httpAllowed: boolean;
  refused: RefusedField | null;
  inputRef: RefObject<HTMLInputElement | null>;
  onChange: (patch: Partial<ConnectionDraft>) => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      <TextInput
        ref={inputRef}
        label={t("assets.toadie.connection.server")}
        description={t(httpAllowed ? "assets.toadie.connection.serverHintHttp" : "assets.toadie.connection.serverHint")}
        value={draft.baseUrl}
        onChange={(event) => onChange({ baseUrl: event.currentTarget.value })}
        maxLength={TOADIE_ADDRESS_MAX}
        autoComplete="off"
        spellCheck={false}
        error={refused === "baseUrl" && t("assets.toadie.connection.refused.baseUrl")}
        data-autofocus
      />
      <TextInput
        label={t("assets.toadie.connection.browser")}
        description={t("assets.toadie.connection.browserHint")}
        value={draft.browserUrl}
        onChange={(event) => onChange({ browserUrl: event.currentTarget.value })}
        maxLength={TOADIE_ADDRESS_MAX}
        autoComplete="off"
        spellCheck={false}
        error={refused === "browserUrl" && t("assets.toadie.connection.refused.browserUrl")}
      />
    </>
  );
}

type Judged = ReturnType<typeof judgeConnection>;

/** What the field of the key says under it: whether one has to be typed, and why. */
function keyDescription(draft: ConnectionDraft, stored: ToadieConnection, judged: Judged): ParseKeys {
  if (judged.addressChanged) return "assets.toadie.connection.keyForNewAddress";
  if (!stored.hasApiKey) return "assets.toadie.connection.keyNew";
  if (draft.baseUrl.trim() === "") return "assets.toadie.connection.keyRemoved";
  return stored.apiKeyUnreadable ? "assets.toadie.connection.keyUnreadableField" : "assets.toadie.connection.keyKeep";
}

function keyError(judged: Judged, refused: RefusedField | null): ParseKeys | null {
  if (judged.keyWithoutAddress) return "assets.toadie.connection.keyNeedsAddress";
  if (refused === "apiKey") return "assets.toadie.connection.refused.apiKey";
  return refused === "apiKeyRequired" ? "assets.toadie.connection.refused.apiKeyRequired" : null;
}

function KeyField({
  draft,
  stored,
  judged,
  refused,
  onChange,
}: {
  draft: ConnectionDraft;
  stored: ToadieConnection;
  judged: Judged;
  refused: RefusedField | null;
  onChange: (apiKey: string) => void;
}) {
  const { t } = useTranslation();
  const error = keyError(judged, refused);
  return (
    <PasswordInput
      label={t("assets.toadie.connection.apiKey")}
      description={t(keyDescription(draft, stored, judged))}
      value={draft.apiKey}
      onChange={(event) => onChange(event.currentTarget.value)}
      maxLength={TOADIE_API_KEY_MAX}
      // Not "off", which a browser overrides for a password field with the person's own password.
      autoComplete="new-password"
      spellCheck={false}
      required={judged.keyRequired}
      error={error && t(error)}
    />
  );
}

/** What the test came to, in words and said politely; the region is there before it has anything to say. */
function TestOutcome({ result }: { result: ToadieConnectionTest | undefined }) {
  const { t } = useTranslation();
  return (
    <div role="status">
      {result && (
        <Alert
          color={result.ok ? "teal" : "red"}
          variant="light"
          role="note"
          title={t(result.ok ? "assets.toadie.connection.testOk" : "assets.toadie.connection.testFailed")}
        >
          {result.ok
            ? t("assets.toadie.connection.testOkBody")
            : t(TOADIE_PROBLEM_LABELS[result.problem ?? "INTERNAL_FAILURE"])}
        </Alert>
      )}
    </div>
  );
}

function SaveFailed({ error }: { error: unknown }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("assets.toadie.connection.saveFailed")}>
      {/* A save waits for what a reading publishes, not for an import: it has words of its own. */}
      {isDatabaseBusy(error)
        ? t("assets.toadie.connection.busy")
        : saveErrorMessage(error, t, {
            forbidden: "assets.toadie.connection.permission",
            invalid: "assets.toadie.connection.invalid",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
    </Alert>
  );
}

/** The newer values, as somebody else saved them, beside the form that kept what was typed. */
function Reloaded({ stored, keyCleared }: { stored: ToadieConnection; keyCleared: boolean }) {
  const { t } = useTranslation();
  const none = t("assets.toadie.connection.none");
  const saved: ReadonlyArray<readonly [ParseKeys, string]> = [
    ["assets.toadie.connection.server", stored.baseUrl ?? none],
    ["assets.toadie.connection.browser", stored.browserUrl ?? none],
    ["assets.toadie.connection.refresh", String(stored.refreshSeconds)],
    ["assets.toadie.connection.read", t(stored.enabled ? "assets.toadie.connection.on" : "assets.toadie.connection.offValue")],
    ["assets.toadie.connection.relations", stored.usageRelations.join(", ") || none],
  ];
  return (
    <Alert color="gray" variant="light" title={t("assets.toadie.connection.reloadedTitle")}>
      <Stack gap={4}>
        <Text size="sm">{t("assets.toadie.connection.reloaded")}</Text>
        {keyCleared && <Text size="sm">{t("assets.toadie.connection.keyCleared")}</Text>}
        {saved.map(([label, value]) => (
          <Text key={label} size="sm" style={{ overflowWrap: "anywhere" }}>
            {t(label)}: {value}
          </Text>
        ))}
      </Stack>
    </Alert>
  );
}
