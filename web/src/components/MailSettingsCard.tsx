import { Alert, Button, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { IconMail, IconPencil } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { MAIL_SETTINGS_KEY, getMailSettings, type MailEncryption, type MailSettings } from "../api/mail";
import { isAdmin } from "../api/session";
import { useModalTarget } from "../hooks/useModalTarget";
import { MAIL_SETTINGS_BUTTON_ID, serverName } from "../utils/mailSettings";
import { loadErrorMessage } from "../utils/saveError";
import LoadingBlock from "./LoadingBlock";
import MailSettingsModal from "./MailSettingsModal";
import TimeAgo from "./TimeAgo";

/**
 * How mail leaves Hypatia, in words, for an administrator, with the dialog that changes it. Only an administrator is told the
 * settings, so only one asks for them.
 */
export default function MailSettingsCard() {
  const { t } = useTranslation();
  const admin = isAdmin();
  const settings = useQuery({ queryKey: MAIL_SETTINGS_KEY, queryFn: getMailSettings, enabled: admin });
  const modal = useModalTarget<MailSettings>();
  if (!admin) return null;
  const stored = settings.data;
  const saved = stored !== undefined && stored.revision > 0;

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between" gap="sm">
          <Title order={3} size="h4">
            {t("settings.mail.title")}
          </Title>
          {/* One button in one place, whatever its words: the keyboard comes back to it after the first save too. */}
          {stored && (
            <Button
              id={MAIL_SETTINGS_BUTTON_ID}
              size="xs"
              variant="default"
              leftSection={saved ? <IconPencil size={14} /> : <IconMail size={14} />}
              onClick={() => modal.open(stored)}
            >
              {t(saved ? "settings.mail.edit" : "settings.mail.setUp")}
            </Button>
          )}
        </Group>
        {settings.isPending && <LoadingBlock />}
        {settings.isError && (
          <Alert color="red" variant="light" title={t("settings.mail.loadFailed")}>
            {loadErrorMessage(settings.error, t)}
          </Alert>
        )}
        {stored && <CardBody settings={stored} />}
      </Stack>
      <MailSettingsModal opened={modal.opened} settings={modal.target} onClose={modal.close} />
    </Paper>
  );
}

function CardBody({ settings }: { settings: MailSettings }) {
  const { t } = useTranslation();
  return (
    <>
      {settings.passwordUnreadable && (
        <Alert color="red" variant="light" title={t("settings.mail.unreadableTitle")}>
          {t("settings.mail.unreadable")}
        </Alert>
      )}
      {settings.unusable && !settings.passwordUnreadable && (
        <Alert color="red" variant="light" title={t("settings.mail.unusableTitle")}>
          {t("settings.mail.unusable")}
        </Alert>
      )}
      {settings.transport !== "OFF" && settings.publicUrl === null && (
        <Alert color="orange" variant="light" title={t("settings.mail.noPublicUrlTitle")}>
          {t("settings.mail.noPublicUrl")}
        </Alert>
      )}
      <WhereMailGoes settings={settings} />
      {settings.publicUrl !== null && <Line>{t("settings.mail.card.publicUrl", { url: settings.publicUrl })}</Line>}
      {settings.updatedAt !== null && (
        <Text size="sm" c="dimmed">
          {settings.updatedByName === null
            ? t("settings.mail.card.saved")
            : t("settings.mail.card.savedBy", { name: settings.updatedByName })}{" "}
          <TimeAgo at={settings.updatedAt} />
        </Text>
      )}
    </>
  );
}

const ENCRYPTION_IN_A_SENTENCE: Record<MailEncryption, ParseKeys> = {
  NONE: "settings.mail.encryptionIn.NONE",
  STARTTLS: "settings.mail.encryptionIn.STARTTLS",
  TLS: "settings.mail.encryptionIn.TLS",
};

function WhereMailGoes({ settings }: { settings: MailSettings }) {
  const { t } = useTranslation();
  const { transport, host, port, encryption, from, username } = settings;
  if (transport === "OFF") return <Line>{t("settings.mail.card.off")}</Line>;
  if (transport === "LOG") return <Line>{t("settings.mail.card.log")}</Line>;
  if (settings.unusable || host === null || encryption === null || from === null) {
    return <Line>{t("settings.mail.card.stopped")}</Line>;
  }
  return (
    <Line>
      {t("settings.mail.card.smtp", {
        server: serverName(host, port),
        encryption: t(ENCRYPTION_IN_A_SENTENCE[encryption]),
        from,
      })}{" "}
      {username === null ? t("settings.mail.card.notSignedIn") : t("settings.mail.card.signedIn", { username })}
    </Line>
  );
}

/** A sentence of the card: a long address or name in it wraps. */
function Line({ children }: { children: React.ReactNode }) {
  return (
    <Text size="sm" style={{ overflowWrap: "anywhere" }}>
      {children}
    </Text>
  );
}
