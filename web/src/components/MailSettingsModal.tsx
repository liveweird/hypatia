import { useEffect, useId, useRef, useState, type FormEvent, type RefObject } from "react";
import { Alert, Button, Group, Modal, NumberInput, PasswordInput, Radio, Stack, Text, TextInput } from "@mantine/core";
import { IconSend } from "@tabler/icons-react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { LOGIN_OPTIONS_KEY } from "../api/auth";
import { ApiError, isTimeoutError } from "../api/http";
import {
  MAIL_SETTINGS_CHANGED,
  MAIL_SETTINGS_KEY,
  MailTooSoonError,
  getMailSettings,
  saveMailSettings,
  testMailSettings,
  type MailEncryption,
  type MailProblem,
  type MailSettings,
  type MailTest,
  type MailTransport,
} from "../api/mail";
import { SSO_SETTINGS_KEY } from "../api/sso";
import { focusIsLost, useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useOpening } from "../hooks/useOpening";
import {
  MAIL_FROM_MAX,
  MAIL_HOST_MAX,
  MAIL_PASSWORD_MAX,
  MAIL_PORT_MAX,
  MAIL_PUBLIC_URL_MAX,
  MAIL_USERNAME_MAX,
} from "../utils/limits";
import {
  TESTED_FIELDS,
  USUAL_PORTS,
  doubtOf,
  draftOf,
  judgeMail,
  mailRequest,
  mailTestRequest,
  rebaseMail,
  refusedMailField,
  saidAtField,
  serverName,
  type MailDoubt,
  type MailDraft,
  type RefusedMailField,
} from "../utils/mailSettings";
import { isDatabaseBusy, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const TRANSPORT_LABELS: Record<MailTransport, ParseKeys> = {
  OFF: "settings.mail.form.transportOff",
  SMTP: "settings.mail.form.transportSmtp",
  LOG: "settings.mail.form.transportLog",
};

const ENCRYPTION_LABELS: Record<MailEncryption, ParseKeys> = {
  NONE: "settings.mail.form.encryptionNone",
  STARTTLS: "settings.mail.form.encryptionStartTls",
  TLS: "settings.mail.form.encryptionTls",
};

const PROBLEM_LABELS: Record<MailProblem, ParseKeys> = {
  HOST_NOT_ALLOWED: "settings.mail.problem.HOST_NOT_ALLOWED",
  UNREACHABLE: "settings.mail.problem.UNREACHABLE",
  TIMEOUT: "settings.mail.problem.TIMEOUT",
  TLS_FAILED: "settings.mail.problem.TLS_FAILED",
  SIGN_IN_REFUSED: "settings.mail.problem.SIGN_IN_REFUSED",
  SENDER_REFUSED: "settings.mail.problem.SENDER_REFUSED",
  RECIPIENT_REFUSED: "settings.mail.problem.RECIPIENT_REFUSED",
  MESSAGE_REFUSED: "settings.mail.problem.MESSAGE_REFUSED",
  NOT_CONFIRMED: "settings.mail.problem.NOT_CONFIRMED",
  INTERNAL_FAILURE: "settings.mail.problem.INTERNAL_FAILURE",
};

/**
 * The dialog that sets how mail leaves. Kept mounted and toggled by `opened`; `useOpening` starts the form anew each time,
 * so that nothing typed, the password above all, outlives it.
 */
export default function MailSettingsModal({
  opened,
  settings,
  onClose,
}: {
  opened: boolean;
  settings: MailSettings | null;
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
      title={t("settings.mail.form.title")}
      centered
      size="lg"
    >
      {settings && <SettingsForm key={opening} loaded={settings} onSaving={setSaving} onClose={onClose} />}
    </Modal>
  );
}

const isChanged = (error: unknown) => error instanceof ApiError && error.type === MAIL_SETTINGS_CHANGED;

/** What a change of these fields says again about what the server refused. */
function answersRefusal(field: RefusedMailField, edited: ReadonlyArray<keyof MailDraft>): boolean {
  const about: ReadonlyArray<string> =
    field === "passwordRequired"
      ? ["host", "port", "encryption", "username", "password"]
      : field === "encryption"
        ? ["encryption", "username"]
        : [field];
  return edited.some((name) => about.includes(name));
}

/** A test that gave no result, in words. A `429` is about a test that is running or too many in a minute, and says how long to wait. */
function testErrorMessage(error: unknown, t: TFunction): string {
  if (error instanceof MailTooSoonError) return t("settings.mail.form.testTooSoon", { count: error.retryAfterSeconds });
  // The server ends a test before that; where its answer is lost all the same, nobody knows whether the mail went.
  if (isTimeoutError(error)) return t("settings.mail.form.testNoAnswer");
  return saveErrorMessage(error, t, {
    forbidden: "settings.mail.form.permission",
    tooManyRequests: "settings.mail.form.testRunning",
    invalid: "settings.mail.form.invalid",
    failedStatus: "common.error.actionFailedStatus",
    failed: "common.error.actionFailed",
  });
}

/**
 * A question put over the buttons takes the keyboard to its way back; once it is gone and took the keyboard with it, that
 * goes to the button that asked.
 */
function useQuestionFocus(asking: boolean, back: RefObject<HTMLButtonElement | null>, asker: RefObject<HTMLButtonElement | null>) {
  const asked = useRef(false);
  useEffect(() => {
    if (asking) back.current?.focus();
    else if (asked.current && focusIsLost()) asker.current?.focus();
    asked.current = asking;
  }, [asking, back, asker]);
}

function SettingsForm({
  loaded,
  onSaving,
  onClose,
}: {
  loaded: MailSettings;
  onSaving: (saving: boolean) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [stored, setStored] = useState(loaded);
  const [draft, setDraft] = useState<MailDraft>(() => draftOf(loaded));
  const [refused, setRefused] = useState<RefusedMailField | null>(null);
  const [reloaded, setReloaded] = useState<{ passwordCleared: boolean } | null>(null);
  const [confirming, setConfirming] = useState(false);
  const form = useRef<HTMLFormElement>(null);
  const saveButton = useRef<HTMLButtonElement>(null);
  const loadButton = useRef<HTMLButtonElement>(null);
  const backButton = useRef<HTMLButtonElement>(null);
  const testNote = useId();
  const judged = judgeMail(draft, stored);
  const smtp = draft.transport === "SMTP";

  // Neither mutation is given the password as a variable, and neither is kept once the form is gone.
  const test = useMutation({
    mutationFn: () => testMailSettings(mailTestRequest(draft)),
    gcTime: 0,
  });
  const save = useMutation({
    mutationFn: () => saveMailSettings(mailRequest(draft, stored)),
    gcTime: 0,
    onMutate: () => {
      onSaving(true);
      setRefused(null);
    },
    onSuccess: async (saved) => {
      // Not once everything below is read again: the dialog may be open anew by then.
      onSaving(false);
      showSuccessToast(t("settings.mail.form.saved"));
      // An answer that is under way was given before the save: it must not take the settings back.
      await queryClient.cancelQueries({ queryKey: MAIL_SETTINGS_KEY });
      queryClient.setQueryData(MAIL_SETTINGS_KEY, saved);
      onClose();
      // The redirect address of single sign-on is made from the public address, on the same page.
      void queryClient.invalidateQueries({ queryKey: SSO_SETTINGS_KEY });
      // Whether mail is sent at all is part of the public options.
      await queryClient.invalidateQueries({ queryKey: LOGIN_OPTIONS_KEY });
    },
    onError: (error) => {
      onSaving(false);
      setRefused(refusedMailField(error));
    },
  });
  const reload = useMutation({
    mutationFn: () => queryClient.fetchQuery({ queryKey: MAIL_SETTINGS_KEY, queryFn: getMailSettings, staleTime: 0 }),
    onSuccess: (fresh) => {
      const rebased = rebaseMail(draft, stored, fresh);
      setStored(fresh);
      setDraft(rebased.draft);
      setReloaded({ passwordCleared: rebased.passwordCleared });
      setRefused(null);
      setConfirming(false);
      save.reset();
      test.reset();
    },
  });

  const conflict = isChanged(save.error);
  // Only a test of the fields as they are now is left in `test`: a change of one takes it away.
  const doubt = doubtOf(draft, stored, test.data?.ok === true);
  const asking = confirming && doubt !== null;
  // A test's refusal goes with the test, so with what was tried.
  const shownRefusal = refused ?? refusedMailField(test.error);

  useFocusAfterFailure(save.isError && !conflict, () => saveButton.current);
  useQuestionFocus(asking, backButton, saveButton);
  useEffect(() => {
    if (conflict) loadButton.current?.focus();
  }, [conflict]);
  useEffect(() => {
    if (reloaded) form.current?.querySelector<HTMLInputElement>("input[type=radio]:checked")?.focus();
  }, [reloaded]);

  function update(patch: Partial<MailDraft>) {
    const edited = (Object.keys(patch) as Array<keyof MailDraft>).filter((field) => patch[field] !== draft[field]);
    if (edited.length === 0) return;
    setDraft((current) => ({ ...current, ...patch }));
    setConfirming(false);
    if (edited.some((field) => TESTED_FIELDS.includes(field))) test.reset();
    setRefused((field) => (field !== null && answersRefusal(field, edited) ? null : field));
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (!judged.valid || save.isPending) return;
    if (doubt === null) save.mutate();
    else setConfirming(true);
  }

  return (
    <form ref={form} onSubmit={submit} noValidate>
      <Stack gap="md">
        {conflict && (
          <Alert color="orange" variant="light" title={t("settings.mail.form.changedTitle")}>
            <Stack gap="xs" align="flex-start">
              <Text size="sm">{t("settings.mail.form.changed")}</Text>
              <Button ref={loadButton} size="xs" variant="default" loading={reload.isPending} onClick={() => reload.mutate()}>
                {t("settings.mail.form.load")}
              </Button>
              {reload.isError && <Text size="sm">{loadErrorMessage(reload.error, t)}</Text>}
            </Stack>
          </Alert>
        )}
        {reloaded && <Reloaded stored={stored} passwordCleared={reloaded.passwordCleared} />}
        {stored.passwordUnreadable && (
          <Alert color="red" variant="light" title={t("settings.mail.unreadableTitle")}>
            {t("settings.mail.unreadable")}
          </Alert>
        )}
        <TransportField value={draft.transport} logAllowed={stored.logAllowed} onChange={(transport) => update({ transport })} />
        {smtp && <ServerFields draft={draft} stored={stored} judged={judged} refused={shownRefusal} onChange={update} />}
        <TextInput
          label={t("settings.mail.form.publicUrl")}
          description={t(stored.logAllowed ? "settings.mail.form.publicUrlHintHttp" : "settings.mail.form.publicUrlHint")}
          value={draft.publicUrl}
          onChange={(event) => update({ publicUrl: event.currentTarget.value })}
          maxLength={MAIL_PUBLIC_URL_MAX}
          autoComplete="off"
          spellCheck={false}
          error={
            refused === "publicUrl" &&
            t(stored.logAllowed ? "settings.mail.refused.publicUrlHttp" : "settings.mail.refused.publicUrl")
          }
        />
        {smtp && (
          <Text id={testNote} size="sm" c="dimmed">
            {t("settings.mail.form.testNote")}
          </Text>
        )}
        {smtp && <TestOutcome running={test.isPending} result={test.data} />}
        {smtp && test.isError && !saidAtField(refusedMailField(test.error), draft.transport) && (
          <Alert color="red" variant="light" title={t("settings.mail.form.testError")}>
            {testErrorMessage(test.error, t)}
          </Alert>
        )}
        {save.isError && !conflict && !saidAtField(refusedMailField(save.error), draft.transport) && (
          <SaveFailed error={save.error} />
        )}
        {asking && (
          <Confirmation
            doubt={doubt}
            codeByMail={stored.codeByMail}
            backRef={backButton}
            onBack={() => setConfirming(false)}
            onConfirm={() => {
              setConfirming(false);
              save.mutate();
            }}
          />
        )}
        <Group justify="space-between" gap="sm">
          {/* Not `disabled` while busy: the browser would take the keyboard from the button. */}
          {smtp ? (
            <Button
              variant="default"
              leftSection={<IconSend size={16} />}
              aria-describedby={testNote}
              disabled={!judged.canTest}
              aria-disabled={test.isPending || undefined}
              data-disabled={test.isPending || undefined}
              onClick={() => {
                setConfirming(false);
                if (!test.isPending) test.mutate();
              }}
            >
              {t("settings.mail.form.test")}
            </Button>
          ) : (
            <span />
          )}
          {!asking && (
            <Group gap="sm">
              <Button variant="default" onClick={onClose} disabled={save.isPending}>
                {t("common.action.cancel")}
              </Button>
              <Button ref={saveButton} type="submit" loading={save.isPending} disabled={!judged.valid}>
                {t("common.action.save")}
              </Button>
            </Group>
          )}
        </Group>
      </Stack>
    </form>
  );
}

function TransportField({
  value,
  logAllowed,
  onChange,
}: {
  value: MailTransport;
  logAllowed: boolean;
  onChange: (transport: MailTransport) => void;
}) {
  const { t } = useTranslation();
  const choices: ReadonlyArray<readonly [MailTransport, ParseKeys | null]> = [
    ["OFF", "settings.mail.form.transportOffHint"],
    ["SMTP", null],
    ...(logAllowed ? ([["LOG", "settings.mail.form.transportLogHint"]] as const) : []),
  ];
  return (
    <Radio.Group label={t("settings.mail.form.transport")} value={value} onChange={(chosen) => onChange(chosen as MailTransport)}>
      <Stack gap="xs" mt={4}>
        {choices.map(([transport, hint]) => (
          <Radio
            key={transport}
            value={transport}
            label={t(TRANSPORT_LABELS[transport])}
            description={hint ? t(hint) : undefined}
            data-autofocus={transport === value || undefined}
          />
        ))}
      </Stack>
    </Radio.Group>
  );
}

type Judged = ReturnType<typeof judgeMail>;

/** What the field of the password says under it: whether one has to be typed, and why. */
function passwordDescription(stored: MailSettings, judged: Judged): ParseKeys {
  if (!judged.signsIn) return "settings.mail.form.passwordNone";
  if (!stored.hasPassword) return "settings.mail.form.passwordNew";
  if (stored.passwordUnreadable) return "settings.mail.form.passwordUnreadable";
  return judged.sameServer ? "settings.mail.form.passwordKeep" : "settings.mail.form.passwordForNewServer";
}

function ServerFields({
  draft,
  stored,
  judged,
  refused,
  onChange,
}: {
  draft: MailDraft;
  stored: MailSettings;
  judged: Judged;
  refused: RefusedMailField | null;
  onChange: (patch: Partial<MailDraft>) => void;
}) {
  const { t } = useTranslation();
  const passwordError =
    refused === "password"
      ? t("settings.mail.refused.password", { max: MAIL_PASSWORD_MAX })
      : refused === "passwordRequired" && t("settings.mail.refused.passwordRequired");
  return (
    <>
      <TextInput
        label={t("settings.mail.form.host")}
        description={t("settings.mail.form.hostHint")}
        value={draft.host}
        onChange={(event) => onChange({ host: event.currentTarget.value })}
        maxLength={MAIL_HOST_MAX}
        autoComplete="off"
        spellCheck={false}
        required
        error={refused === "host" && t("settings.mail.refused.host")}
      />
      <NumberInput
        label={t("settings.mail.form.port")}
        value={draft.port}
        // A port typed by hand stays; an emptied field is offered one again.
        onChange={(port) => onChange({ port, portByHand: port !== "" })}
        min={1}
        max={MAIL_PORT_MAX}
        // What was typed stays as typed: the field says what is wrong with it.
        clampBehavior="none"
        allowDecimal={false}
        allowNegative={false}
        hideControls
        required
        error={
          judged.portProblem
            ? t("settings.mail.form.portRange", { max: MAIL_PORT_MAX })
            : refused === "port" && t("settings.mail.refused.port", { max: MAIL_PORT_MAX })
        }
      />
      <EncryptionField draft={draft} inTheClear={judged.inTheClear} refused={refused === "encryption"} onChange={onChange} />
      {draft.encryption === "NONE" && (
        <Alert color="orange" variant="light" title={t("settings.mail.form.clearTitle")}>
          {t("settings.mail.form.clear")}
        </Alert>
      )}
      <TextInput
        label={t("settings.mail.form.username")}
        description={t("settings.mail.form.usernameHint")}
        value={draft.username}
        onChange={(event) => onChange({ username: event.currentTarget.value })}
        maxLength={MAIL_USERNAME_MAX}
        autoComplete="off"
        spellCheck={false}
        error={refused === "username" && t("settings.mail.refused.username", { max: MAIL_USERNAME_MAX })}
      />
      <PasswordInput
        label={t("settings.mail.form.password")}
        description={t(passwordDescription(stored, judged))}
        value={draft.password}
        onChange={(event) => onChange({ password: event.currentTarget.value })}
        maxLength={MAIL_PASSWORD_MAX}
        // Not "off", which a browser overrides for a password field with the person's own password.
        autoComplete="new-password"
        spellCheck={false}
        disabled={!judged.signsIn}
        required={judged.passwordRequired}
        error={passwordError}
      />
      <TextInput
        label={t("settings.mail.form.from")}
        description={t("settings.mail.form.fromHint")}
        value={draft.from}
        onChange={(event) => onChange({ from: event.currentTarget.value })}
        maxLength={MAIL_FROM_MAX}
        autoComplete="off"
        spellCheck={false}
        required
        error={refused === "from" && t("settings.mail.refused.from")}
      />
    </>
  );
}

/** Choosing one offers its usual port, unless a port was typed by hand. */
function EncryptionField({
  draft,
  inTheClear,
  refused,
  onChange,
}: {
  draft: MailDraft;
  inTheClear: boolean;
  refused: boolean;
  onChange: (patch: Partial<MailDraft>) => void;
}) {
  const { t } = useTranslation();
  function choose(encryption: MailEncryption) {
    onChange({ encryption, ...(draft.portByHand ? {} : { port: USUAL_PORTS[encryption] }) });
  }
  return (
    <Radio.Group
      label={t("settings.mail.form.encryption")}
      value={draft.encryption}
      onChange={(chosen) => choose(chosen as MailEncryption)}
      required
      error={inTheClear ? t("settings.mail.form.clearSignIn") : refused && t("settings.mail.refused.encryption")}
    >
      <Group gap="lg" mt={4}>
        {(Object.keys(ENCRYPTION_LABELS) as MailEncryption[]).map((encryption) => (
          <Radio key={encryption} value={encryption} label={t(ENCRYPTION_LABELS[encryption])} />
        ))}
      </Group>
    </Radio.Group>
  );
}

/** What the test came to, in words and said politely; the region is there before it has anything to say. */
function TestOutcome({ running, result }: { running: boolean; result: MailTest | undefined }) {
  const { t } = useTranslation();
  return (
    <div role="status">
      {running && <Text size="sm">{t("settings.mail.form.testing")}</Text>}
      {result && (
        <Alert
          color={result.ok ? "teal" : "red"}
          variant="light"
          role="note"
          title={t(result.ok ? "settings.mail.form.testOk" : "settings.mail.form.testFailed")}
        >
          {result.ok ? t("settings.mail.form.testOkBody") : t(PROBLEM_LABELS[result.problem ?? "INTERNAL_FAILURE"])}
        </Alert>
      )}
    </div>
  );
}

/**
 * The question before a save that could keep people out: it switches mail off, or keeps a server that was not tested. It says
 * how many sign in with a mailed code, and never stands in the way.
 */
function Confirmation({
  doubt,
  codeByMail,
  backRef,
  onBack,
  onConfirm,
}: {
  doubt: NonNullable<MailDoubt>;
  codeByMail: MailSettings["codeByMail"];
  backRef: RefObject<HTMLButtonElement | null>;
  onBack: () => void;
  onConfirm: () => void;
}) {
  const { t } = useTranslation();
  const off = doubt === "off";
  const { people, administrators } = codeByMail;
  return (
    <Alert
      color="orange"
      variant="light"
      role="alertdialog"
      title={t(off ? "settings.mail.confirm.offTitle" : "settings.mail.confirm.untestedTitle")}
    >
      <Stack gap="xs">
        <Text size="sm">{t(off ? "settings.mail.confirm.off" : "settings.mail.confirm.untested")}</Text>
        {people > 0 && (
          <Text size="sm">
            {t(off ? "settings.mail.confirm.offPeople" : "settings.mail.confirm.untestedPeople", { count: people })}{" "}
            {t("settings.mail.confirm.administrators", { count: administrators })}
          </Text>
        )}
        <Group justify="flex-end" gap="sm">
          <Button ref={backRef} size="xs" variant="default" onClick={onBack}>
            {t("settings.mail.confirm.back")}
          </Button>
          <Button size="xs" color="red" onClick={onConfirm}>
            {t(off ? "settings.mail.confirm.switchOff" : "settings.mail.confirm.saveAnyway")}
          </Button>
        </Group>
      </Stack>
    </Alert>
  );
}

function SaveFailed({ error }: { error: unknown }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("settings.mail.form.saveFailed")}>
      {/* A save waits for another save, not for an import: it has words of its own. */}
      {isDatabaseBusy(error)
        ? t("settings.mail.form.busy")
        : saveErrorMessage(error, t, {
            forbidden: "settings.mail.form.permission",
            invalid: "settings.mail.form.invalid",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
    </Alert>
  );
}

/** The newer values, as somebody else saved them, beside the form that kept what was typed. */
function Reloaded({ stored, passwordCleared }: { stored: MailSettings; passwordCleared: boolean }) {
  const { t } = useTranslation();
  const none = t("settings.mail.form.none");
  const saved: ReadonlyArray<readonly [ParseKeys, string]> = [
    ["settings.mail.form.transport", t(TRANSPORT_LABELS[stored.transport])],
    ["settings.mail.form.host", stored.host === null ? none : serverName(stored.host, stored.port)],
    ["settings.mail.form.encryption", stored.encryption === null ? none : t(ENCRYPTION_LABELS[stored.encryption])],
    ["settings.mail.form.username", stored.username ?? none],
    ["settings.mail.form.from", stored.from ?? none],
    ["settings.mail.form.publicUrl", stored.publicUrl ?? none],
  ];
  return (
    <Alert color="gray" variant="light" title={t("settings.mail.form.reloadedTitle")}>
      <Stack gap={4}>
        <Text size="sm">{t("settings.mail.form.reloaded")}</Text>
        {passwordCleared && <Text size="sm">{t("settings.mail.form.passwordCleared")}</Text>}
        {saved.map(([label, value]) => (
          <Text key={label} size="sm" style={{ overflowWrap: "anywhere" }}>
            {t(label)}: {value}
          </Text>
        ))}
      </Stack>
    </Alert>
  );
}
