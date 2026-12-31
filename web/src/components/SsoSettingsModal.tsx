import { useEffect, useId, useRef, useState, type FormEvent } from "react";
import {
  Alert,
  Button,
  Code,
  CopyButton,
  Group,
  Modal,
  PasswordInput,
  Stack,
  Switch,
  Text,
  Textarea,
  TextInput,
} from "@mantine/core";
import { IconCopy } from "@tabler/icons-react";
import { useMutation, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { LOGIN_OPTIONS_KEY } from "../api/auth";
import { ApiError } from "../api/http";
import {
  SSO_SETTINGS_CHANGED,
  SSO_SETTINGS_KEY,
  getSsoSettings,
  saveSsoSettings,
  type SsoSettings,
} from "../api/sso";
import { useFocusAfterFailure } from "../hooks/useFocusAfterRemoval";
import { useOpening } from "../hooks/useOpening";
import {
  SSO_CLIENT_ID_MAX,
  SSO_CLIENT_SECRET_MAX,
  SSO_EMAIL_DOMAINS_MAX,
  SSO_ISSUER_MAX,
  SSO_LABEL_MAX,
  SSO_SCOPES_MAX,
} from "../utils/limits";
import { isDatabaseBusy, loadErrorMessage, saveErrorMessage } from "../utils/saveError";
import {
  draftOf,
  judgeSso,
  rebaseSso,
  refusedSsoField,
  ssoRequest,
  type RefusedSsoField,
  type SsoDraft,
} from "../utils/ssoSettings";
import { showSuccessToast } from "../utils/toast";

/**
 * The dialog that sets single sign-on. Kept mounted and toggled by `opened`; `useOpening` starts the form anew each time, so that
 * nothing typed, the client secret above all, outlives it.
 */
export default function SsoSettingsModal({
  opened,
  settings,
  onClose,
}: {
  opened: boolean;
  settings: SsoSettings | null;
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
      title={t("settings.sso.form.title")}
      centered
      size="lg"
    >
      {settings && <SettingsForm key={opening} loaded={settings} onSaving={setSaving} onClose={onClose} />}
    </Modal>
  );
}

const isChanged = (error: unknown) => error instanceof ApiError && error.type === SSO_SETTINGS_CHANGED;

/** The field of the form that each refusal is said at. */
const REFUSED_AT: Record<RefusedSsoField, keyof SsoDraft> = {
  label: "label",
  issuer: "issuer",
  clientId: "clientId",
  clientSecret: "clientSecret",
  clientSecretRequired: "clientSecret",
  scopes: "scopes",
  allowedEmailDomains: "domains",
};

function SettingsForm({
  loaded,
  onSaving,
  onClose,
}: {
  loaded: SsoSettings;
  onSaving: (saving: boolean) => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [stored, setStored] = useState(loaded);
  const [draft, setDraft] = useState<SsoDraft>(() => draftOf(loaded));
  const [refused, setRefused] = useState<RefusedSsoField | null>(null);
  const [reloaded, setReloaded] = useState<{ secretCleared: boolean } | null>(null);
  const saveButton = useRef<HTMLButtonElement>(null);
  const loadButton = useRef<HTMLButtonElement>(null);
  const firstField = useRef<HTMLInputElement>(null);
  const judged = judgeSso(draft, stored);

  // The mutation is not given the secret as a variable, and is not kept once the form is gone.
  const save = useMutation({
    mutationFn: () => saveSsoSettings(ssoRequest(draft, stored)),
    gcTime: 0,
    onMutate: () => {
      onSaving(true);
      setRefused(null);
    },
    onSuccess: async (saved) => {
      // Not once everything below is read again: the dialog may be open anew by then.
      onSaving(false);
      showSuccessToast(t("settings.sso.form.saved"));
      // An answer that is under way was given before the save: it must not take the settings back.
      await queryClient.cancelQueries({ queryKey: SSO_SETTINGS_KEY });
      queryClient.setQueryData(SSO_SETTINGS_KEY, saved);
      onClose();
      // The name on the button of the sign-in page is part of the public options.
      await queryClient.invalidateQueries({ queryKey: LOGIN_OPTIONS_KEY });
    },
    onError: (error) => {
      onSaving(false);
      setRefused(refusedSsoField(error));
    },
  });
  const reload = useMutation({
    mutationFn: () => queryClient.fetchQuery({ queryKey: SSO_SETTINGS_KEY, queryFn: getSsoSettings, staleTime: 0 }),
    onSuccess: (fresh) => {
      const rebased = rebaseSso(draft, stored, fresh);
      setStored(fresh);
      setDraft(rebased.draft);
      setReloaded({ secretCleared: rebased.secretCleared });
      setRefused(null);
      save.reset();
    },
  });

  const conflict = isChanged(save.error);
  useFocusAfterFailure(save.isError && !conflict, () => saveButton.current);
  useEffect(() => {
    if (conflict) loadButton.current?.focus();
  }, [conflict]);
  useEffect(() => {
    if (reloaded) firstField.current?.focus();
  }, [reloaded]);

  function update(patch: Partial<SsoDraft>) {
    setDraft((current) => ({ ...current, ...patch }));
    setRefused((field) => (field !== null && REFUSED_AT[field] in patch ? null : field));
  }

  function submit(event: FormEvent) {
    event.preventDefault();
    if (judged.valid && !save.isPending) save.mutate();
  }

  return (
    <form onSubmit={submit} noValidate>
      <Stack gap="md">
        {conflict && (
          <Alert color="orange" variant="light" title={t("settings.sso.form.changedTitle")}>
            <Stack gap="xs" align="flex-start">
              <Text size="sm">{t("settings.sso.form.changed")}</Text>
              <Button ref={loadButton} size="xs" variant="default" loading={reload.isPending} onClick={() => reload.mutate()}>
                {t("settings.sso.form.load")}
              </Button>
              {reload.isError && <Text size="sm">{loadErrorMessage(reload.error, t)}</Text>}
            </Stack>
          </Alert>
        )}
        {reloaded && <Reloaded stored={stored} secretCleared={reloaded.secretCleared} />}
        {stored.clientSecretUnreadable && (
          <Alert color="red" variant="light" title={t("settings.sso.warning.unreadableTitle")}>
            {t("settings.sso.warning.unreadable")}
          </Alert>
        )}
        <ProviderFields draft={draft} stored={stored} judged={judged} refused={refused} firstField={firstField} onChange={update} />
        <AdmissionFields draft={draft} judged={judged} refused={refused} onChange={update} />
        <Addresses stored={stored} />
        <Text size="sm" c="dimmed">
          {t("settings.sso.form.testNote")}
        </Text>
        {save.isError && !conflict && refusedSsoField(save.error) === null && <SaveFailed error={save.error} />}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={save.isPending}>
            {t("common.action.cancel")}
          </Button>
          <Button ref={saveButton} type="submit" loading={save.isPending} disabled={!judged.valid}>
            {t("common.action.save")}
          </Button>
        </Group>
      </Stack>
    </form>
  );
}

type Judged = ReturnType<typeof judgeSso>;

/** What the field of the secret says under it: whether one has to be typed, and why. */
function secretDescription(stored: SsoSettings, judged: Judged): ParseKeys {
  if (!judged.takesSecret) return "settings.sso.form.secretNone";
  if (!stored.hasClientSecret) return "settings.sso.form.secretNew";
  if (!judged.sameClient) return "settings.sso.form.secretAgain";
  return stored.clientSecretUnreadable ? "settings.sso.form.secretUnreadable" : "settings.sso.form.secretKeep";
}

/**
 * How many accounts another issuer may keep out: said as soon as the one typed is not the one in use. The count is of links to
 * any issuer, so it does not say how many of them.
 */
function strandedBy(issuer: string, stored: SsoSettings): { count: number } | null {
  const typed = issuer.trim();
  if (typed === "" || typed === stored.inUse?.issuer || stored.linkedAccounts === 0) return null;
  return { count: stored.linkedAccounts };
}

/** The name on the sign-in page, and what a test sign-in is run with. */
function ProviderFields({
  draft,
  stored,
  judged,
  refused,
  firstField,
  onChange,
}: {
  draft: SsoDraft;
  stored: SsoSettings;
  judged: Judged;
  refused: RefusedSsoField | null;
  firstField: React.RefObject<HTMLInputElement | null>;
  onChange: (patch: Partial<SsoDraft>) => void;
}) {
  const { t } = useTranslation();
  const stranded = strandedBy(draft.issuer, stored);
  const secretError =
    refused === "clientSecret"
      ? t("settings.sso.refused.clientSecret", { max: SSO_CLIENT_SECRET_MAX })
      : refused === "clientSecretRequired" && t("settings.sso.refused.clientSecretRequired");
  return (
    <>
      <TextInput
        ref={firstField}
        label={t("settings.sso.form.label")}
        description={t("settings.sso.form.labelHint")}
        value={draft.label}
        onChange={(event) => onChange({ label: event.currentTarget.value })}
        maxLength={SSO_LABEL_MAX}
        autoComplete="off"
        data-autofocus
        error={refused === "label" && t("settings.sso.refused.label", { max: SSO_LABEL_MAX })}
      />
      {/* One child of the form's stack: the region, empty most of the time, takes no space of its own. */}
      <div>
        <TextInput
          label={t("settings.sso.form.issuer")}
          description={t(stored.httpAllowed ? "settings.sso.form.issuerHintHttp" : "settings.sso.form.issuerHint")}
          value={draft.issuer}
          onChange={(event) => onChange({ issuer: event.currentTarget.value })}
          maxLength={SSO_ISSUER_MAX}
          autoComplete="off"
          spellCheck={false}
          error={refused === "issuer" && t(stored.httpAllowed ? "settings.sso.refused.issuerHttp" : "settings.sso.refused.issuer")}
        />
        {/* There before it has anything to say, so that the warning is announced as the issuer is typed. */}
        <div role="status">
          {stranded && (
            <Alert mt="md" color="orange" variant="light" role="note" title={t("settings.sso.form.linkedTitle")}>
              {t("settings.sso.form.linked", stranded)}
            </Alert>
          )}
        </div>
      </div>
      <TextInput
        label={t("settings.sso.form.clientId")}
        value={draft.clientId}
        onChange={(event) => onChange({ clientId: event.currentTarget.value })}
        maxLength={SSO_CLIENT_ID_MAX}
        autoComplete="off"
        spellCheck={false}
        error={refused === "clientId" && t("settings.sso.refused.clientId", { max: SSO_CLIENT_ID_MAX })}
      />
      <PasswordInput
        label={t("settings.sso.form.secret")}
        description={t(secretDescription(stored, judged))}
        value={draft.clientSecret}
        onChange={(event) => onChange({ clientSecret: event.currentTarget.value })}
        maxLength={SSO_CLIENT_SECRET_MAX}
        // Not "off", which a browser overrides for a password field with the person's own password.
        autoComplete="new-password"
        spellCheck={false}
        disabled={!judged.takesSecret}
        required={judged.secretRequired}
        error={secretError}
      />
      <TextInput
        label={t("settings.sso.form.scopes")}
        description={t("settings.sso.form.scopesHint")}
        value={draft.scopes}
        onChange={(event) => onChange({ scopes: event.currentTarget.value })}
        maxLength={SSO_SCOPES_MAX}
        autoComplete="off"
        spellCheck={false}
        error={
          judged.scopesProblem
            ? t("settings.sso.form.scopesInvalid")
            : refused === "scopes" && t("settings.sso.refused.scopes")
        }
      />
    </>
  );
}

/** Who gets in, which counts at the save. */
function AdmissionFields({
  draft,
  judged,
  refused,
  onChange,
}: {
  draft: SsoDraft;
  judged: Judged;
  refused: RefusedSsoField | null;
  onChange: (patch: Partial<SsoDraft>) => void;
}) {
  const { t } = useTranslation();
  const hint = useId();
  const problem = judged.domainsProblem;
  let domainsError: string | false = refused === "allowedEmailDomains" && t("settings.sso.refused.domains");
  if (problem?.kind === "tooMany") domainsError = t("settings.sso.form.domainsTooMany", { max: SSO_EMAIL_DOMAINS_MAX });
  if (problem?.kind === "invalid") domainsError = t("settings.sso.form.domainInvalid", { domain: problem.domain });
  return (
    <>
      <Textarea
        label={t("settings.sso.form.domains")}
        description={t("settings.sso.form.domainsHint")}
        value={draft.domains}
        onChange={(event) => onChange({ domains: event.currentTarget.value })}
        autosize
        minRows={2}
        maxRows={6}
        spellCheck={false}
        error={domainsError}
      />
      <Stack gap={4}>
        {/* Not the switch's own `description`, which would become part of its name. */}
        <Switch
          label={t("settings.sso.form.autoProvision")}
          aria-describedby={hint}
          checked={draft.autoProvision}
          onChange={(event) => onChange({ autoProvision: event.currentTarget.checked })}
        />
        <Text id={hint} size="sm" c="dimmed">
          {t("settings.sso.form.autoProvisionHint")}
        </Text>
      </Stack>
    </>
  );
}

/** The two addresses to register at the provider, which the server makes from the public address. */
function Addresses({ stored }: { stored: SsoSettings }) {
  const { t } = useTranslation();
  const { redirectUri, postLogoutRedirectUri } = stored;
  if (redirectUri === null || postLogoutRedirectUri === null) {
    return (
      <Alert color="orange" variant="light" title={t("settings.sso.warning.noAddressTitle")}>
        {t("settings.sso.form.noAddress")}
      </Alert>
    );
  }
  return (
    <Stack gap="xs">
      <Text size="sm" fw={500}>
        {t("settings.sso.form.register")}
      </Text>
      <Address label={t("settings.sso.form.redirect")} copyLabel={t("settings.sso.form.copyRedirect")} value={redirectUri} />
      <Address label={t("settings.sso.form.signOut")} copyLabel={t("settings.sso.form.copySignOut")} value={postLogoutRedirectUri} />
    </Stack>
  );
}

function Address({ label, copyLabel, value }: { label: string; copyLabel: string; value: string }) {
  const { t } = useTranslation();
  return (
    <Group gap="xs">
      <Text size="sm">{label}</Text>
      <Code style={{ overflowWrap: "anywhere" }}>{value}</Code>
      <CopyButton value={value}>
        {({ copied, copy }) => (
          <Button
            size="compact-xs"
            variant="default"
            leftSection={<IconCopy size={14} />}
            // The name starts with the visible word, and says which of the two.
            aria-label={copied ? undefined : copyLabel}
            onClick={copy}
          >
            {t(copied ? "settings.sso.form.copied" : "settings.sso.form.copy")}
          </Button>
        )}
      </CopyButton>
    </Group>
  );
}

function SaveFailed({ error }: { error: unknown }) {
  const { t } = useTranslation();
  return (
    <Alert color="red" variant="light" title={t("settings.sso.form.saveFailed")}>
      {/* A save waits for another save, not for an import: it has words of its own. */}
      {isDatabaseBusy(error)
        ? t("settings.sso.form.busy")
        : saveErrorMessage(error, t, {
            forbidden: "settings.sso.form.permission",
            invalid: "settings.sso.form.invalid",
            failedStatus: "common.error.saveFailedStatus",
            failed: "common.error.saveFailedNetwork",
          })}
    </Alert>
  );
}

/** The newer values, as somebody else saved them, beside the form that kept what was typed. */
function Reloaded({ stored, secretCleared }: { stored: SsoSettings; secretCleared: boolean }) {
  const { t } = useTranslation();
  const none = t("settings.sso.form.none");
  const domains = stored.allowedEmailDomains;
  const saved: ReadonlyArray<readonly [ParseKeys, string]> = [
    ["settings.sso.form.label", stored.label],
    ["settings.sso.form.issuer", stored.issuer ?? none],
    ["settings.sso.form.clientId", stored.clientId ?? none],
    ["settings.sso.form.scopes", stored.scopes],
    ["settings.sso.form.domains", domains.length === 0 ? t("settings.sso.form.anyDomain") : domains.join(", ")],
    ["settings.sso.form.autoProvision", t(stored.autoProvision ? "settings.switches.on" : "settings.switches.off")],
  ];
  return (
    <Alert color="gray" variant="light" title={t("settings.sso.form.reloadedTitle")}>
      <Stack gap={4}>
        <Text size="sm">{t("settings.sso.form.reloaded")}</Text>
        {secretCleared && <Text size="sm">{t("settings.sso.form.secretCleared")}</Text>}
        {saved.map(([label, value]) => (
          <Text key={label} size="sm" style={{ overflowWrap: "anywhere" }}>
            {t(label)}: {value}
          </Text>
        ))}
      </Stack>
    </Alert>
  );
}
