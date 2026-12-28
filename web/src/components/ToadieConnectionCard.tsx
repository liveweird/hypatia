import { Alert, Button, Group, Paper, Stack, Text, Title } from "@mantine/core";
import { IconPencil, IconPlugConnected } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { isAdmin } from "../api/session";
import { TOADIE_CONNECTION_KEY, getToadieConnection, type ToadieConnection, type ToadieReading } from "../api/toadie";
import { useModalTarget } from "../hooks/useModalTarget";
import { useToadieReading } from "../hooks/useToadieReading";
import { loadErrorMessage } from "../utils/saveError";
import LoadingBlock from "./LoadingBlock";
import ToadieConnectionModal from "./ToadieConnectionModal";
import { ReadingStatus } from "./ToadieReadingStatus";

/**
 * Hypatia reading Toadie, for an administrator: the connection, set here, and how the reading goes. It is there also while reading
 * is switched off or was never set up. Only an administrator is told the connection, so only one asks for it.
 */
export default function ToadieConnectionCard() {
  const { t } = useTranslation();
  const admin = isAdmin();
  const connection = useQuery({ queryKey: TOADIE_CONNECTION_KEY, queryFn: getToadieConnection, enabled: admin });
  const reading = useToadieReading();
  const modal = useModalTarget<ToadieConnection>();
  if (!admin) return null;
  const stored = connection.data;
  const connected = stored !== undefined && stored.baseUrl !== null;

  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Group justify="space-between" gap="sm">
          <Title order={3} size="h4">
            {t("assets.toadie.reading.title")}
          </Title>
          {/* One button in one place, whatever its words: the keyboard comes back to it after the first save too. */}
          {stored && (
            <Button
              size="xs"
              variant="default"
              leftSection={connected ? <IconPencil size={14} /> : <IconPlugConnected size={14} />}
              onClick={() => modal.open(stored)}
            >
              {t(connected ? "assets.toadie.connection.edit" : "assets.toadie.connection.connect")}
            </Button>
          )}
        </Group>
        {connection.isPending && <LoadingBlock />}
        {connection.isError && (
          <Alert color="red" variant="light" title={t("assets.toadie.connection.loadFailed")}>
            {loadErrorMessage(connection.error, t)}
          </Alert>
        )}
        {stored && <CardBody connection={stored} reading={reading} />}
      </Stack>
      <ToadieConnectionModal opened={modal.opened} opening={modal.opening} connection={modal.target} onClose={modal.close} />
    </Paper>
  );
}

function CardBody({ connection, reading }: { connection: ToadieConnection; reading: ToadieReading | undefined }) {
  const { t } = useTranslation();
  if (connection.baseUrl === null) return <Text size="sm">{t("assets.toadie.connection.intro")}</Text>;
  return (
    <>
      {connection.apiKeyUnreadable && (
        <Alert color="red" variant="light" title={t("assets.toadie.connection.keyUnreadableTitle")}>
          {t("assets.toadie.connection.keyUnreadable")}
        </Alert>
      )}
      {!connection.enabled && <Text size="sm">{t("assets.toadie.connection.off")}</Text>}
      {connection.enabled && reading?.enabled && <ReadingStatus reading={reading} />}
    </>
  );
}
