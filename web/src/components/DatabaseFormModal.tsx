import { useState, type FormEvent } from "react";
import { Alert, Button, Group, Modal, NumberInput, PasswordInput, Select, Stack, Switch, TagsInput, Text, TextInput } from "@mantine/core";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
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
import { IMPORT_INTERVALS, TLS_KEYS, intervalLabel } from "../utils/databaseVocabulary";
import { isImportRunningConflict, saveErrorMessage } from "../utils/saveError";
import { showSuccessToast } from "../utils/toast";

const MAX_NAME = 100;
const MAX_FIELD = 255;
const MAX_PASSWORD = 1000;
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

const NEVER = "0";

type Schedule = NonNullable<NonNullable<DatabaseRequest["connection"]>["schedule"]>;
type StoredSchedule = NonNullable<Database["connection"]>["schedule"];

function mailHint(stored: StoredSchedule, t: TFunction): string {
  if (!stored) return t("databases.form.scheduleMailHint");
  return stored.setByName === null ? t("databases.form.scheduleNobody") : t("databases.form.scheduleSetBy", { name: stored.setByName });
}

/** When imports start by themselves. `stored` names who set that, for whoever changes it takes it over. */
function ScheduleFields({
  schedule,
  stored,
  onChange,
}: {
  schedule: Schedule | null;
  stored: StoredSchedule;
  onChange: (schedule: Schedule | null) => void;
}) {
  const { t } = useTranslation();
  const hours = schedule?.everyHours;
  const choices = hours === undefined || IMPORT_INTERVALS.includes(hours) ? IMPORT_INTERVALS : [...IMPORT_INTERVALS, hours];
  return (
    <>
      <Select
        label={t("databases.form.schedule")}
        description={t("databases.form.scheduleHint")}
        data={[
          { value: NEVER, label: t("databases.schedule.never") },
          ...choices.map((one) => ({ value: String(one), label: intervalLabel(one, t) })),
        ]}
        value={String(hours ?? NEVER)}
        onChange={(next) => next && onChange(next === NEVER ? null : { everyHours: Number(next), mail: schedule?.mail ?? true })}
        allowDeselect={false}
      />
      {schedule && (
        <Switch
          label={t("databases.form.scheduleMail")}
          description={mailHint(stored, t)}
          checked={schedule.mail}
          onChange={(e) => onChange({ ...schedule, mail: e.currentTarget.checked })}
        />
      )}
    </>
  );
}

type Account = Pick<NonNullable<Database["connection"]>, "host" | "port" | "username" | "tls">;

/** The server keeps a stored password only for the same account over a connection at least as safe, so asking again is not optional. */
function keepsPassword(stored: Account, next: Account): boolean {
  return (
    next.host === stored.host &&
    next.port === stored.port &&
    next.username === stored.username &&
    TLS_MODES.indexOf(next.tls) <= TLS_MODES.indexOf(stored.tls)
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
  const [schemas, setSchemas] = useState<string[]>(stored?.schemas ?? []);
  const [schedule, setSchedule] = useState<Schedule | null>(
    stored?.schedule ? { everyHours: stored.schedule.everyHours, mail: stored.schedule.mail } : null,
  );

  const connectable = CONNECTABLE_ENGINES.includes(engine);
  const withConnection = connectable && useConnection;
  const note = ENGINE_NOTES[engine];
  const portNumber = typeof port === "number" ? port : Number.NaN;
  const identityChanged =
    stored !== null && !keepsPassword(stored, { host: host.trim(), port: portNumber, username: username.trim(), tls });
  const needsPassword = withConnection && (stored === null || identityChanged);
  const connectionValid =
    host.trim() !== "" &&
    databaseName.trim() !== "" &&
    username.trim() !== "" &&
    Number.isInteger(portNumber) &&
    portNumber >= 1 &&
    portNumber <= 65535 &&
    (!needsPassword || password !== "");
  const valid = name.trim() !== "" && (!withConnection || connectionValid);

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
              schedule,
            }
          : null,
      };
      if (database) await updateDatabase(database.id, body);
      else await createDatabase(body);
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
          maxLength={MAX_NAME}
          description={charCountDescription(name.length, MAX_NAME)}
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
                    maxLength={MAX_FIELD}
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
                  maxLength={MAX_FIELD}
                  required
                />
                <Group align="flex-start" grow wrap="wrap">
                  <TextInput
                    label={t("databases.form.username")}
                    value={username}
                    onChange={(e) => setUsername(e.currentTarget.value)}
                    maxLength={MAX_FIELD}
                    autoComplete="off"
                    required
                  />
                  <PasswordInput
                    label={t("databases.form.password")}
                    description={t(
                      stored === null
                        ? "databases.form.passwordNew"
                        : identityChanged
                          ? "databases.form.passwordAgain"
                          : "databases.form.passwordKeep",
                    )}
                    value={password}
                    onChange={(e) => setPassword(e.currentTarget.value)}
                    maxLength={MAX_PASSWORD}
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
                <TagsInput
                  label={t("databases.form.schemas")}
                  description={t("databases.form.schemasHint")}
                  value={schemas}
                  onChange={setSchemas}
                  maxTags={500}
                />
                <ScheduleFields schedule={schedule} stored={stored?.schedule ?? null} onChange={setSchedule} />
              </>
            )}
          </Stack>
        ) : (
          <Text size="sm" c="dimmed">
            {t("databases.form.documentOnly", { engine: t(`catalog.engine.${engine}`) })}
          </Text>
        )}

        {mutation.isError && (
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
