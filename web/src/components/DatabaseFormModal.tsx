import { useState, type FormEvent } from "react";
import { Alert, Button, Group, Modal, NumberInput, PasswordInput, Select, Stack, Switch, TagsInput, Text, Textarea, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import {
  CONNECTABLE_ENGINES,
  DATABASE_ENGINES,
  createDatabase,
  updateDatabase,
  type Database,
  type DatabaseEngine,
  type DatabaseRequest,
  type TlsMode,
} from "../api/databases";
import { charCountDescription } from "../utils/charCount";
import {
  MAX_CERTIFICATES,
  MAX_CERTIFICATE_TEXT,
  certificateBodies,
  certificateTextProblem,
  certificatesToSend,
  trustNeedsPassword,
  type CertificateTextProblem,
} from "../utils/certificates";
import { TLS_KEYS } from "../utils/databaseVocabulary";
import { CONNECTION_FIELD_MAX, CONNECTION_PASSWORD_MAX, DATABASE_NAME_MAX } from "../utils/limits";
import { isImportRunningConflict, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";
import { useScheduleFields } from "../hooks/useScheduleFields";
import ScheduleFields from "./ScheduleFields";

const TLS_MODES: ReadonlyArray<TlsMode> = ["VERIFIED", "REQUIRED", "DISABLED"];
// ClickHouse is read over its HTTP interface, not the native protocol.
const DEFAULT_PORTS: Partial<Record<DatabaseEngine, number>> = {
  POSTGRESQL: 5432,
  CLICKHOUSE: 8123,
  MYSQL: 3306,
  MARIADB: 3306,
};

const ENGINE_NOTES: Partial<Record<DatabaseEngine, ParseKeys>> = {
  CLICKHOUSE: "databases.form.clickhouseNote",
  MYSQL: "databases.form.mysqlNote",
  MARIADB: "databases.form.mysqlNote",
};

/** One form for adding and for editing a database; `database` null means add. */
export default function DatabaseFormModal({
  opened,
  onClose,
  database,
}: {
  opened: boolean;
  onClose: () => void;
  database: Database | null;
}) {
  const { t } = useTranslation();
  return (
    <Modal
      opened={opened}
      onClose={onClose}
      title={t(database ? "databases.form.editTitle" : "databases.form.createTitle")}
      centered
      size="lg"
    >
      <DatabaseForm database={database} onClose={onClose} />
    </Modal>
  );
}

function connectionComplete(f: { host: string; databaseName: string; username: string; portNumber: number; passwordMissing: boolean }) {
  const port = f.portNumber;
  const named = f.host.trim() !== "" && f.databaseName.trim() !== "" && f.username.trim() !== "";
  return named && Number.isInteger(port) && port >= 1 && port <= 65535 && !f.passwordMissing;
}

type Account = Pick<NonNullable<Database["connection"]>, "host" | "port" | "username" | "tls" | "passwordToUnverifiedServer"> & {
  /** Whom the connection trusts: the base64 of each certificate (`certificateBodies`), none where none is kept. */
  certificates: ReadonlyArray<string>;
};

/**
 * The server keeps a stored password only for the same account over a connection at least as safe, and not while sending it to a
 * server that was not verified is being switched on, or a certificate is added or the last one taken away, so asking again is not
 * optional.
 */
function keepsPassword(stored: Account, next: Account): boolean {
  return (
    next.host === stored.host &&
    next.port === stored.port &&
    next.username === stored.username &&
    TLS_MODES.indexOf(next.tls) <= TLS_MODES.indexOf(stored.tls) &&
    (!next.passwordToUnverifiedServer || stored.passwordToUnverifiedServer) &&
    !trustNeedsPassword(
      { passwordToUnverifiedServer: stored.passwordToUnverifiedServer, bodies: stored.certificates },
      { tls: next.tls, bodies: next.certificates },
    )
  );
}

/** The stored certificates as the form's field starts out: one after the other, as the server sent them. */
function storedCertificateText(connection: Database["connection"]): string {
  return (connection?.trustedCertificates ?? []).map((certificate) => certificate.pem.trim()).join("\n");
}

/** What is wrong with the text of the certificates: what the page found in it, or what the server refused after it was sent. */
type CertificateFieldProblem = CertificateTextProblem | "refused";

const CERTIFICATE_PROBLEMS: Record<CertificateFieldProblem, ParseKeys> = {
  privateKey: "databases.form.trustedCertificatesPrivateKey",
  tooLong: "databases.form.trustedCertificatesTooLong",
  none: "databases.form.trustedCertificatesNone",
  notCertificates: "databases.form.trustedCertificatesOther",
  incomplete: "databases.form.trustedCertificatesIncomplete",
  unreadable: "databases.form.trustedCertificatesUnreadable",
  tooMany: "databases.form.trustedCertificatesTooMany",
  refused: "databases.form.trustedCertificatesUnreadable",
};

/**
 * What is sent is the certificates only, so what the page could not tell is the server's to refuse: its `400` about the text starts
 * with the field's name. Nothing else of its words is read or shown.
 */
function isCertificatesRefused(error: unknown): boolean {
  return error instanceof ApiError && error.status === 400 && (error.detail?.startsWith("trustedCertificates") ?? false);
}

/**
 * What is pasted counts where the certificate is checked, and nowhere else: there the field is not shown, what is wrong in it stops
 * nothing and nothing of it is sent. [bodies] are what the server would keep, for the rule about the password.
 */
function useTrustedCertificates(stored: Database["connection"], tls: TlsMode) {
  const [text, setText] = useState(storedCertificateText(stored));
  const [refused, setRefused] = useState(false);
  const shown = tls === "VERIFIED";
  const problem = shown ? certificateTextProblem(text) : null;
  return {
    text,
    // What the server refused is about the text as it was: the next edit is a new text.
    edit: (next: string) => {
      setText(next);
      setRefused(false);
    },
    refuse: () => setRefused(true),
    shown,
    // What the page itself finds comes first; the server's refusal stands for what it could not tell.
    problem: problem ?? (shown && refused ? ("refused" as const) : null),
    // The server's refusal does not stop another try: only what the page can see is wrong stops the save.
    blocked: problem !== null,
    // Only the blocks are sent, rebuilt: what stood around them stays on the page.
    sent: shown && problem === null ? (certificatesToSend(text) ?? undefined) : undefined,
    bodies: shown ? certificateBodies(text) : [],
  };
}

/** The certificates the connection trusts, pasted as PEM; what is wrong with them is said at the field, before anything is sent. */
function TrustedCertificatesField(props: {
  value: string;
  onChange: (text: string) => void;
  problem: CertificateFieldProblem | null;
  /** What is stored no longer reads: the field starts empty for that reason, which it says. */
  storedUnreadable: boolean;
}) {
  const { t, i18n } = useTranslation();
  return (
    <Textarea
      label={t("databases.form.trustedCertificates")}
      description={
        <>
          {t("databases.form.trustedCertificatesHint")}
          {props.storedUnreadable && (
            <Text span display="block" c="red.8" size="xs" data-unreadable="certificates">
              {t("databases.form.trustedCertificatesStoredUnreadable")}
            </Text>
          )}
        </>
      }
      value={props.value}
      onChange={(e) => props.onChange(e.currentTarget.value)}
      autosize
      minRows={3}
      maxRows={12}
      spellCheck={false}
      autoComplete="off"
      styles={{ input: { fontFamily: "var(--mantine-font-family-monospace)", fontSize: "var(--mantine-font-size-xs)" } }}
      error={
        props.problem &&
        t(CERTIFICATE_PROBLEMS[props.problem], { max: MAX_CERTIFICATES, limit: MAX_CERTIFICATE_TEXT.toLocaleString(i18n.language) })
      }
    />
  );
}

/** The server says in these words that the password has to be entered again (`PasswordNotKept`); nothing else of its text is read. */
function isPasswordRequired(error: unknown): boolean {
  return error instanceof ApiError && error.status === 400 && (error.detail?.startsWith("password is required") ?? false);
}

/**
 * Why the server asked for the password where the form could not tell. "unreadable" is the same refusal where the stored password is
 * the one that cannot be read (`PasswordNotKept.UNREADABLE_MESSAGE`): the page was loaded while it could still be, and the field then
 * says that reason and not the one for certificates.
 */
type PasswordRefusal = "unknown" | "unreadable" | null;

function passwordRefusal(error: unknown): PasswordRefusal {
  if (!isPasswordRequired(error)) return null;
  const detail = error instanceof ApiError ? (error.detail ?? "") : "";
  return detail.startsWith("password is required: the stored one can no longer be read") ? "unreadable" : "unknown";
}

interface PasswordRules {
  /** Where the administrator's word means something: the certificate is not checked, and the driver would hand the password over. */
  unverified: boolean;
  /** What the server will store: the word is of no use anywhere else, and is stored as off. */
  sendsToUnverified: boolean;
  /**
   * ClickHouse is given the password with every request, so it needs a checked certificate or the word. "warning" for a connection
   * that was made before and is left as it is (the server lets it be saved, and does not connect to it).
   */
  permissionNeeded: "error" | "warning" | null;
  /** Whether the stored password has to be entered again. */
  identityChanged: boolean;
}

function passwordRules(stored: Database["connection"], form: Account & { engine: DatabaseEngine }): PasswordRules {
  // MySQL's driver hands nothing over without TLS, so there the word is not asked for, and not kept.
  const meansNothing = form.tls === "DISABLED" && (form.engine === "MYSQL" || form.engine === "MARIADB");
  const unverified = form.tls !== "VERIFIED" && !meansNothing;
  const sendsToUnverified = unverified && form.passwordToUnverifiedServer;
  const unguarded = form.engine === "CLICKHOUSE" && unverified && !form.passwordToUnverifiedServer;
  const asStored = stored !== null && stored.tls === form.tls && !stored.passwordToUnverifiedServer;
  return {
    unverified,
    sendsToUnverified,
    permissionNeeded: unguarded ? (asStored ? "warning" : "error") : null,
    identityChanged:
      stored !== null &&
      !keepsPassword(
        { ...stored, certificates: certificateBodies(storedCertificateText(stored)) },
        { ...form, passwordToUnverifiedServer: sendsToUnverified },
      ),
  };
}

/** What the word means for each engine that has one: what its driver hands the password over for. */
const WORD_HINTS: Partial<Record<DatabaseEngine, ParseKeys>> = {
  POSTGRESQL: "databases.form.passwordToUnverifiedHint.POSTGRESQL",
  MYSQL: "databases.form.passwordToUnverifiedHint.MYSQL",
  MARIADB: "databases.form.passwordToUnverifiedHint.MARIADB",
  CLICKHOUSE: "databases.form.passwordToUnverifiedHint.CLICKHOUSE",
};

/**
 * What is stored with the connection and no longer reads. Each is said where it is entered. With the certificates it is more: the
 * field starts without them, and saying whom to trust anew needs the password, as the server will ask for it.
 */
function unreadableParts(stored: Database["connection"], tls: TlsMode, refusal: PasswordRefusal) {
  const certificates = stored?.trustedCertificatesUnreadable === true;
  return { password: stored?.passwordUnreadable === true || refusal === "unreadable", certificates, certificatesAgain: certificates && tls === "VERIFIED" };
}

/** What the password field says under it: nothing is stored yet, it has to be entered again (and why), or it is kept. */
function passwordDescriptionKey(isNew: boolean, unreadable: boolean, identityChanged: boolean, demanded: boolean): ParseKeys {
  if (isNew) return "databases.form.passwordNew";
  if (unreadable) return "databases.form.passwordUnreadable";
  if (identityChanged) return "databases.form.passwordAgain";
  return demanded ? "databases.form.passwordDemanded" : "databases.form.passwordKeep";
}

/** The administrator's word that the password may go to a server whose certificate is not checked. */
function PasswordToUnverifiedSwitch(props: {
  engine: DatabaseEngine;
  checked: boolean;
  needed: PasswordRules["permissionNeeded"];
  onChange: (checked: boolean) => void;
}) {
  const { t } = useTranslation();
  const hint = t(WORD_HINTS[props.engine] ?? "databases.form.passwordToUnverifiedHint.POSTGRESQL");
  return (
    <Switch
      label={t("databases.form.passwordToUnverified")}
      description={
        props.needed === "warning" ? (
          <>
            {hint}{" "}
            <Text span c="orange.8" size="xs">
              {t("databases.form.passwordToUnverifiedLegacy")}
            </Text>
          </>
        ) : (
          hint
        )
      }
      error={props.needed === "error" ? t("databases.form.passwordToUnverifiedNeeded") : undefined}
      checked={props.checked}
      onChange={(e) => props.onChange(e.currentTarget.checked)}
    />
  );
}

function SaveFailed({ creating, error }: { creating: boolean; error: unknown }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t(creating ? "databases.form.createFailed" : "databases.form.saveFailed")}>
      {saveErrorMessage(error, t, {
        forbidden: "databases.error.permission",
        notFound: "databases.error.gone",
        conflict: isImportRunningConflict(error) ? "databases.error.importRunning" : "databases.error.nameTaken",
        invalid: "databases.error.invalid",
        failedStatus: creating ? "common.error.createFailedStatus" : "common.error.saveFailedStatus",
        failed: creating ? "common.error.createFailedNetwork" : "common.error.saveFailedNetwork",
      })}
    </Alert>
  );
}

function DatabaseForm({ database, onClose }: { database: Database | null; onClose: () => void }) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const stored = database?.connection ?? null;
  const [name, setName] = useState(database?.name ?? "");
  const [engine, setEngine] = useState<DatabaseEngine>(database?.engine ?? "POSTGRESQL");
  const [useConnection, setUseConnection] = useState(database ? stored !== null : true);
  const [host, setHost] = useState(stored?.host ?? "");
  const [port, setPort] = useState<number | string>(stored?.port ?? DEFAULT_PORTS[database?.engine ?? "POSTGRESQL"] ?? "");
  const [databaseName, setDatabaseName] = useState(stored?.databaseName ?? "");
  const [username, setUsername] = useState(stored?.username ?? "");
  const [password, setPassword] = useState("");
  const [tls, setTls] = useState<TlsMode>(stored?.tls ?? "VERIFIED");
  const [passwordToUnverified, setPasswordToUnverified] = useState(stored?.passwordToUnverifiedServer ?? false);
  const trust = useTrustedCertificates(stored, tls);
  // The server asked for the password where the form could not tell.
  const [refusal, setRefusal] = useState<PasswordRefusal>(null);
  const [schemas, setSchemas] = useState<string[]>(stored?.schemas ?? []);
  const schedule = useScheduleFields(stored?.schedule ?? null);

  const connectable = CONNECTABLE_ENGINES.includes(engine);
  const withConnection = connectable && useConnection;
  const note = ENGINE_NOTES[engine];
  const portNumber = typeof port === "number" ? port : Number.NaN;
  const { unverified, sendsToUnverified, permissionNeeded, identityChanged } = passwordRules(stored, {
    engine,
    host: host.trim(),
    port: portNumber,
    username: username.trim(),
    tls,
    passwordToUnverifiedServer: passwordToUnverified,
    certificates: trust.bodies,
  });
  const unreadable = unreadableParts(stored, tls, refusal);
  const demanded = refusal !== null || unreadable.certificatesAgain;
  const passwordAgain = identityChanged || demanded;
  const needsPassword = withConnection && (stored === null || passwordAgain);
  const connectionValid = connectionComplete({ host, databaseName, username, portNumber, passwordMissing: needsPassword && password === "" });
  const valid =
    name.trim() !== "" &&
    (!withConnection || (connectionValid && permissionNeeded !== "error" && !trust.blocked && schedule.valid));

  const mutation = useMutation({
    mutationFn: async () => {
      const body: DatabaseRequest = {
        name: name.trim(),
        engine,
        connection: withConnection
          ? {
              host: host.trim(),
              port: portNumber,
              databaseName: databaseName.trim(),
              username: username.trim(),
              password: password === "" ? undefined : password,
              tls,
              schemas,
              schedule: schedule.body(),
              passwordToUnverifiedServer: sendsToUnverified,
              trustedCertificates: trust.sent,
            }
          : null,
      };
      if (database) await updateDatabase(database.id, body);
      else await createDatabase(body);
    },
    onError: (error) => {
      if (password === "") setRefusal((was) => passwordRefusal(error) ?? was);
      if (isCertificatesRefused(error)) trust.refuse();
    },
    onSuccess: async () => {
      showSuccessToast(t(database ? "databases.toast.saved" : "databases.toast.created"));
      onClose();
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: ["databases"] }),
        // The name is shown in the place of every asset, in the explorer and in the graph.
        queryClient.invalidateQueries({ queryKey: ["assets"] }),
        queryClient.invalidateQueries({ queryKey: ["graph"] }),
        queryClient.invalidateQueries({ queryKey: ["overview"] }),
      ]);
    },
  });

  function changeEngine(next: string | null) {
    if (!next) return;
    const previous = DEFAULT_PORTS[engine];
    const following = next as DatabaseEngine;
    setEngine(following);
    if (previous !== undefined && port === previous && DEFAULT_PORTS[following] !== undefined) {
      setPort(DEFAULT_PORTS[following]);
    }
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (valid && !mutation.isPending) mutation.mutate();
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md">
        <TextInput
          label={t("databases.form.name")}
          value={name}
          onChange={(e) => setName(e.currentTarget.value)}
          maxLength={DATABASE_NAME_MAX}
          description={charCountDescription(name.length, DATABASE_NAME_MAX)}
          required
          data-autofocus
        />
        <Select
          label={t("databases.form.engine")}
          description={database ? t("databases.form.engineLocked") : undefined}
          data={DATABASE_ENGINES.map((value) => ({ value, label: t(`catalog.engine.${value}`) }))}
          value={engine}
          onChange={changeEngine}
          allowDeselect={false}
          disabled={database !== null}
          required
        />

        {connectable ? (
          <Stack gap="sm">
            <Switch
              label={t("databases.form.useConnection")}
              description={t("databases.form.useConnectionHint")}
              checked={useConnection}
              onChange={(e) => setUseConnection(e.currentTarget.checked)}
            />
            {withConnection && (
              <>
                <Alert color="gray" variant="light">
                  {t("databases.form.readOnlyNote")}
                  {note && ` ${t(note)}`}
                </Alert>
                <Group align="flex-start" grow wrap="wrap">
                  <TextInput
                    label={t("databases.form.host")}
                    value={host}
                    onChange={(e) => setHost(e.currentTarget.value)}
                    maxLength={CONNECTION_FIELD_MAX}
                    required
                    style={{ flex: 3 }}
                  />
                  <NumberInput
                    label={t("databases.form.port")}
                    value={port}
                    onChange={setPort}
                    min={1}
                    max={65535}
                    allowDecimal={false}
                    allowNegative={false}
                    hideControls
                    required
                    style={{ flex: 1 }}
                  />
                </Group>
                <TextInput
                  label={t("databases.form.databaseName")}
                  value={databaseName}
                  onChange={(e) => setDatabaseName(e.currentTarget.value)}
                  maxLength={CONNECTION_FIELD_MAX}
                  required
                />
                <Group align="flex-start" grow wrap="wrap">
                  <TextInput
                    label={t("databases.form.username")}
                    value={username}
                    onChange={(e) => setUsername(e.currentTarget.value)}
                    maxLength={CONNECTION_FIELD_MAX}
                    autoComplete="off"
                    required
                  />
                  <PasswordInput
                    label={t("databases.form.password")}
                    description={t(passwordDescriptionKey(stored === null, unreadable.password, identityChanged, demanded))}
                    value={password}
                    onChange={(e) => setPassword(e.currentTarget.value)}
                    maxLength={CONNECTION_PASSWORD_MAX}
                    autoComplete="new-password"
                    required={needsPassword}
                  />
                </Group>
                <Select
                  label={t("databases.form.tls")}
                  data={TLS_MODES.map((value) => ({ value, label: t(TLS_KEYS[value]) }))}
                  value={tls}
                  onChange={(value) => value && setTls(value as TlsMode)}
                  allowDeselect={false}
                />
                {trust.shown && <TrustedCertificatesField
                    value={trust.text}
                    onChange={trust.edit}
                    problem={trust.problem}
                    storedUnreadable={unreadable.certificates}
                  />}
                {unverified && (
                  <PasswordToUnverifiedSwitch
                    engine={engine}
                    checked={passwordToUnverified}
                    needed={permissionNeeded}
                    onChange={setPasswordToUnverified}
                  />
                )}
                <TagsInput
                  label={t("databases.form.schemas")}
                  description={t("databases.form.schemasHint")}
                  value={schemas}
                  onChange={setSchemas}
                  maxTags={500}
                />
                <ScheduleFields fields={schedule} stored={stored?.schedule ?? null} />
              </>
            )}
          </Stack>
        ) : (
          <Text size="sm" c="dimmed">
            {t("databases.form.documentOnly", { engine: t(`catalog.engine.${engine}`) })}
          </Text>
        )}

        {mutation.isError && !isCertificatesRefused(mutation.error) && (
          <SaveFailed creating={database === null} error={mutation.error} />
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={mutation.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button type="submit" loading={mutation.isPending} disabled={!valid}>
            {t(database ? "common.action.save" : "common.action.create")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}
