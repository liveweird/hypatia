import { useState } from "react";
import { Button, List, Stack, Text } from "@mantine/core";
import { IconCertificate } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { TrustedCertificate } from "../api/databases";
import CertificateFacts from "./CertificateFacts";

/**
 * The chain the server presented in a connection test, the server's own certificate first, for an administrator to compare with what
 * the server's owner says it is. Nothing here was checked unless the test succeeded with a checked certificate, and the page says so.
 * "Trust this certificate" does not save anything: it opens the connection's form with the certificate added, which asks for the
 * password again, as any change of whom to trust does.
 *
 * `withheld`: no button, and the page says why. "default": the connection checks the certificate and trusts nobody of its own, and
 * the test succeeded, so the server's certificate was vouched for by what the installation trusts by default; pinning that one would
 * break at its renewal. "passed": the connection checks the certificate and the test failed for another reason (the account, say),
 * after the certificate was accepted; nothing is wrong with it, and pinning it would only invite the same break. `leftOut`: the server presented more than is shown.
 */
export default function PresentedCertificates({
  certificates,
  leftOut,
  withheld,
  trusted,
  onTrust,
}: {
  certificates: TrustedCertificate[];
  leftOut: boolean;
  withheld: "default" | "passed" | null;
  /** The fingerprints the connection trusts already. */
  trusted: ReadonlySet<string>;
  onTrust: (certificate: TrustedCertificate) => void;
}) {
  const { t } = useTranslation();
  // The moment the test answered: a page left open does not turn a certificate red by itself.
  const [now] = useState(() => Date.now());
  if (certificates.length === 0 && !leftOut) return null;
  return (
    <Stack gap={4} mt="xs" data-presented-certificates>
      <Text size="sm" fw={500}>
        {t("databases.test.presented")}
      </Text>
      {certificates.length > 0 && (
        <Text size="xs" c="dimmed">
          {t(
            withheld === "default"
              ? "databases.test.presentedNoteChecked"
              : withheld === "passed"
                ? "databases.test.presentedNotePassed"
                : "databases.test.presentedNote",
          )}
        </Text>
      )}
      {leftOut && (
        <Text size="xs" c="dimmed" data-presented-left-out>
          {t(certificates.length === 0 ? "databases.test.leftOutAll" : "databases.test.leftOutSome")}
        </Text>
      )}
      <List listStyleType="none" spacing="xs" aria-label={t("databases.test.presented")}>
        {certificates.map((certificate, index) => (
          // A server may present the same certificate twice: the position tells them apart.
          <List.Item key={`${index}-${certificate.sha256}`}>
            <Stack gap={4} align="flex-start">
              <CertificateFacts certificate={certificate} now={now} showIssuer />
              {trusted.has(certificate.sha256) ? (
                <Text size="xs" c="dimmed">
                  {t("databases.test.alreadyTrusted")}
                </Text>
              ) : withheld ? null : (
                <Button
                  size="compact-xs"
                  variant="default"
                  leftSection={<IconCertificate size={14} />}
                  aria-label={t("databases.test.trustAria", { subject: certificate.subject })}
                  onClick={() => onTrust(certificate)}
                >
                  {t("databases.test.trust")}
                </Button>
              )}
            </Stack>
          </List.Item>
        ))}
      </List>
    </Stack>
  );
}
