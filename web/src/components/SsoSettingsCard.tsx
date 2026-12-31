import { Alert, Anchor, Badge, Button, Group, List, Paper, Stack, Text, Title } from "@mantine/core";
import { IconKey, IconPencil } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { isAdmin } from "../api/session";
import { SSO_SETTINGS_KEY, getSsoSettings, type SsoSettings } from "../api/sso";
import { useModalTarget } from "../hooks/useModalTarget";
import { useSsoTest } from "../hooks/useSsoTest";
import { MAIL_SETTINGS_BUTTON_ID } from "../utils/mailSettings";
import { loadErrorMessage } from "../utils/saveError";
import { admitsEveryone, inUseForbidden, issuerApartFrom, issuerHost } from "../utils/ssoSettings";
import LoadingBlock from "./LoadingBlock";
import SsoSettingsModal from "./SsoSettingsModal";
import SsoSwitch from "./SsoSwitch";
import SsoTestSignIn, { SsoTestReturn } from "./SsoTestSignIn";
import TimeAgo from "./TimeAgo";

/**
 * Single sign-on, for an administrator: whether it is on, with whom, what stands in its way, the dialog that changes it, the test
 * sign-in and the switch. Only an administrator is told the settings, so only one asks for them.
 */
export default function SsoSettingsCard() {
  const { t } = useTranslation();
  const admin = isAdmin();
  const settings = useQuery({ queryKey: SSO_SETTINGS_KEY, queryFn: getSsoSettings, enabled: admin });
  const modal = useModalTarget<SsoSettings>();
  const round = useSsoTest();
  if (!admin) return null;
  const stored = settings.data;
  const saved = stored !== undefined && stored.revision > 0;

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between" gap="sm">
          <Group gap="sm">
            <Title order={3} size="h4">
              {t("settings.sso.title")}
            </Title>
            {stored && <StateBadge settings={stored} />}
          </Group>
          {/* One button in one place, whatever its words: the keyboard comes back to it after the first save too. */}
          {stored && (
            <Button
              size="xs"
              variant="default"
              leftSection={saved ? <IconPencil size={14} /> : <IconKey size={14} />}
              onClick={() => {
                round.clear();
                modal.open(stored);
              }}
            >
              {t(saved ? "settings.sso.edit" : "settings.sso.setUp")}
            </Button>
          )}
        </Group>
        {settings.isPending && <LoadingBlock />}
        {settings.isError && (
          <Alert color="red" variant="light" title={t("settings.sso.loadFailed")}>
            {loadErrorMessage(settings.error, t)}
          </Alert>
        )}
        {stored && (
          <>
            <Warnings settings={stored} />
            <Summary settings={stored} />
          </>
        )}
        <SsoTestReturn settings={stored} round={round} />
        {stored && (
          <>
            <SsoTestSignIn settings={stored} round={round} />
            <SsoSwitch settings={stored} onAsk={round.clear} />
          </>
        )}
      </Stack>
      <SsoSettingsModal opened={modal.opened} settings={modal.target} onClose={modal.close} />
    </Paper>
  );
}

function StateBadge({ settings }: { settings: SsoSettings }) {
  const { t } = useTranslation();
  let badge = { color: "gray", label: t("settings.switches.off") };
  if (settings.enabled && settings.inEffect) badge = { color: "teal", label: t("settings.switches.on") };
  else if (settings.enabled) badge = { color: "orange", label: t("settings.sso.onNotInEffect") };
  return (
    <Badge color={badge.color} size="sm" tt="none" miw="max-content">
      {badge.label}
    </Badge>
  );
}

/** What stands in the way of signing in with what is saved, the hard things first, and whether it lets everybody in. */
function Warnings({ settings }: { settings: SsoSettings }) {
  const { t } = useTranslation();
  const { enabled, inEffect, inUse, clientSecretUnreadable, redirectUri } = settings;
  const inUseUnreadable = inUse?.unreadable === true;
  // The tested settings open and still nobody can sign in with them: they hold what this installation does not allow. An `http`
  // address is seen here while single sign-on is off too; anything else only shows as "switched on and not in effect".
  const unusable = inUse !== null && !inUseUnreadable && (inUseForbidden(settings) || (enabled && !inEffect));
  const waiting = inUse !== null && !settings.tested && !inUseUnreadable && !unusable;
  return (
    <>
      {(clientSecretUnreadable || inUseUnreadable) && (
        <Alert color="red" variant="light" title={t("settings.sso.warning.unreadableTitle")}>
          {t(clientSecretUnreadable ? "settings.sso.warning.unreadable" : "settings.sso.warning.unreadableInUse")}
        </Alert>
      )}
      {unusable && (
        <Alert color="red" variant="light" title={t("settings.sso.warning.unusableTitle")}>
          {t("settings.sso.warning.unusable")}
        </Alert>
      )}
      {waiting && (
        <Alert color="orange" variant="light" title={t("settings.sso.warning.waitingTitle")}>
          <Text size="sm">{t(enabled ? "settings.sso.warning.waitingOn" : "settings.sso.warning.waitingOff")}</Text>
          <Differences settings={settings} inUse={inUse} />
        </Alert>
      )}
      {redirectUri === null && (
        <Alert color="orange" variant="light" title={t("settings.sso.warning.noAddressTitle")}>
          <Stack gap={4} align="flex-start">
            <Text size="sm">{t("settings.sso.warning.noAddress")}</Text>
            <Anchor
              component="button"
              type="button"
              size="sm"
              fw={600}
              onClick={() => document.getElementById(MAIL_SETTINGS_BUTTON_ID)?.focus()}
            >
              {t("settings.sso.warning.toMail")}
            </Anchor>
          </Stack>
        </Alert>
      )}
      {settings.passwordAdministrators === 0 && (
        <Alert color="orange" variant="light" title={t("settings.sso.warning.noAdministratorTitle")}>
          <Stack gap={4} align="flex-start">
            <Text size="sm">{t("settings.sso.warning.noAdministrator")}</Text>
            <Anchor component={RouterLink} to="/users" size="sm" fw={600}>
              {t("settings.sso.warning.toUsers")}
            </Anchor>
          </Stack>
        </Alert>
      )}
      {admitsEveryone(settings) && (
        <Alert color="orange" variant="light" title={t("settings.sso.warning.everyoneTitle")}>
          {t("settings.sso.warning.everyone")}
        </Alert>
      )}
    </>
  );
}

/** What of the settings as entered differs from the copy in use: what a test sign-in would try, and put into use. */
function Differences({ settings, inUse }: { settings: SsoSettings; inUse: NonNullable<SsoSettings["inUse"]> }) {
  const { t } = useTranslation();
  const none = t("settings.sso.form.none");
  const { issuer, clientId, scopes, redirectUri } = settings;
  const differences: string[] = [];
  if (issuer !== inUse.issuer) {
    const value = issuer === null ? none : issuerApartFrom(issuer, inUse.issuer);
    differences.push(t("settings.sso.warning.differs.issuer", { value }));
  }
  if (clientId !== inUse.clientId) differences.push(t("settings.sso.warning.differs.clientId", { value: clientId ?? none }));
  if (scopes !== inUse.scopes) differences.push(t("settings.sso.warning.differs.scopes", { value: scopes }));
  if (redirectUri === null) differences.push(t("settings.sso.warning.differs.noAddress"));
  else if (redirectUri !== inUse.redirectUri) differences.push(t("settings.sso.warning.newAddress", { url: redirectUri }));
  // All that can be read is the same, so it is what cannot.
  if (differences.length === 0) differences.push(t("settings.sso.warning.differs.secret"));
  return (
    <>
      <Text size="sm" mt={4}>
        {t("settings.sso.warning.differs.title")}
      </Text>
      <List size="sm" style={{ overflowWrap: "anywhere" }}>
        {differences.map((difference) => (
          <List.Item key={difference}>{difference}</List.Item>
        ))}
      </List>
    </>
  );
}

/**
 * Where things stand, in words: on or off, the name on the sign-in page, whom it admits, the provider and its test, and who saved
 * last. The domains and the accounts count as soon as they are saved, unlike what the provider is asked with.
 */
function Summary({ settings }: { settings: SsoSettings }) {
  const { t } = useTranslation();
  let state = t("settings.sso.card.off");
  if (settings.enabled && settings.inEffect) state = t("settings.sso.card.on", { label: settings.label });
  else if (settings.enabled) state = t("settings.sso.card.notInEffect");
  return (
    <>
      <Line>{state}</Line>
      {settings.revision > 0 && (
        <>
          <Line>{t("settings.sso.card.label", { label: settings.label })}</Line>
          <Line>
            {settings.allowedEmailDomains.length === 0
              ? t("settings.sso.card.anyDomain")
              : t("settings.sso.card.domains", { domains: settings.allowedEmailDomains.join(", ") })}
          </Line>
          <Line>{t(settings.autoProvision ? "settings.sso.card.accountsCreated" : "settings.sso.card.accountsNotCreated")}</Line>
        </>
      )}
      <Provider settings={settings} />
      {settings.updatedAt !== null && (
        <Text size="sm" c="dimmed">
          {settings.updatedByName === null
            ? t("settings.sso.card.saved")
            : t("settings.sso.card.savedBy", { name: settings.updatedByName })}{" "}
          <TimeAgo at={settings.updatedAt} />
        </Text>
      )}
    </>
  );
}

/** The provider people sign in with, and who tested it; before any test, the one that was entered. */
function Provider({ settings }: { settings: SsoSettings }) {
  const { t } = useTranslation();
  const { inUse, issuer } = settings;
  if (inUse !== null) {
    return (
      <Line>
        {t("settings.sso.card.testedBy", { host: issuerHost(inUse.issuer), name: inUse.testedByName })}{" "}
        <TimeAgo at={inUse.testedAt} />
      </Line>
    );
  }
  return issuer === null ? null : <Line>{t("settings.sso.card.untested", { host: issuerHost(issuer) })}</Line>;
}

/** A sentence of the card: a long address or name in it wraps. */
function Line({ children }: { children: React.ReactNode }) {
  return (
    <Text size="sm" style={{ overflowWrap: "anywhere" }}>
      {children}
    </Text>
  );
}
