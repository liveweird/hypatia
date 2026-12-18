import { Badge, Group, Stack, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { TrustedCertificate } from "../api/databases";
import { expiryOf, type Expiry } from "../utils/certificateExpiry";
import { formatDateTime } from "../utils/relativeTime";

const EXPIRY_COLORS: Record<Expiry, string | undefined> = { expired: "red.8", soon: "orange.8", valid: undefined };

/**
 * What a certificate is and how long it vouches, so that it is renewed in time or compared with what was expected: used for the ones a
 * connection trusts and for the ones a server presented. The words say that it ran out, the colour only helps.
 */
export default function CertificateFacts({
  certificate,
  now,
  showIssuer = false,
}: {
  certificate: TrustedCertificate;
  now: number;
  showIssuer?: boolean;
}) {
  const { t, i18n } = useTranslation();
  const date = (epoch: number) => formatDateTime(epoch, i18n.language);
  const expiry = expiryOf(certificate, now);
  const validity =
    certificate.notAfter < now
      ? t("databases.page.certificateExpired", { date: date(certificate.notAfter) })
      : certificate.notBefore > now
        ? t("databases.page.certificateNotYetValid", { date: date(certificate.notBefore) })
        : expiry === "soon"
          ? t("databases.page.certificateExpiresSoon", { date: date(certificate.notAfter) })
          : t("databases.page.certificateValidUntil", { date: date(certificate.notAfter) });
  return (
    <Stack gap={2}>
      <Group gap={6} wrap="wrap">
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {certificate.subject}
        </Text>
        {certificate.authority && (
          <Badge size="sm" variant="outline" color="gray" tt="none">
            {t("databases.page.certificateAuthority")}
          </Badge>
        )}
        {certificate.selfSigned && showIssuer && (
          <Badge size="sm" variant="outline" color="gray" tt="none">
            {t("databases.test.selfSigned")}
          </Badge>
        )}
      </Group>
      {showIssuer && !certificate.selfSigned && (
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {t("databases.test.issuer", { issuer: certificate.issuer })}
        </Text>
      )}
      <Text size="xs" c={EXPIRY_COLORS[expiry]} data-expiry={expiry}>
        {validity}
      </Text>
      {certificate.names.length > 0 && (
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {t("databases.page.certificateNames", { names: certificate.names.join(", ") })}
        </Text>
      )}
      <Text size="xs" c="dimmed" ff="monospace" style={{ overflowWrap: "anywhere" }}>
        {t("databases.page.certificateFingerprint", { fingerprint: certificate.sha256 })}
      </Text>
    </Stack>
  );
}
