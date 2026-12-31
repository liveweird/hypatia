import { Anchor, Button, Code, CopyButton, Group, Text } from "@mantine/core";
import { IconCopy } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { countActiveIntegrationClients } from "../api/integrationClients";
import SwitchCard from "./SwitchCard";

/** The switch of agent access (MCP), with the address that agents use and the way to their keys. */
export default function AgentAccessCard() {
  const { t } = useTranslation();
  // Where this page came from: the server that serves the app serves the endpoint too.
  const address = `${window.location.origin}/integration/mcp`;
  return (
    <SwitchCard
      name="AGENT_ACCESS"
      title={t("settings.switches.agentAccess.title")}
      description={t("settings.switches.agentAccess.description")}
      switchLabel={t("settings.switches.agentAccess.switch")}
      turnedOn={t("settings.switches.agentAccess.turnedOn")}
      turnedOff={t("settings.switches.agentAccess.turnedOff")}
      confirmOff={{
        title: t("settings.switches.agentAccess.confirm.title"),
        message: <WhatStops />,
        confirmLabel: t("settings.switches.agentAccess.confirm.action"),
        failedTitle: t("settings.switches.agentAccess.confirm.failed"),
      }}
    >
      <Group gap="xs">
        <Text size="sm">{t("settings.switches.agentAccess.address")}</Text>
        <Code style={{ overflowWrap: "anywhere" }}>{address}</Code>
        <CopyButton value={address}>
          {({ copied, copy }) => (
            <Button size="compact-xs" variant="default" leftSection={<IconCopy size={14} />} onClick={copy}>
              {t(copied ? "settings.switches.agentAccess.copied" : "settings.switches.agentAccess.copy")}
            </Button>
          )}
        </CopyButton>
      </Group>
      <Anchor component={RouterLink} to="/integration-clients" size="sm" fw={600} style={{ alignSelf: "flex-start" }}>
        {t("settings.switches.agentAccess.clients")}
      </Anchor>
    </SwitchCard>
  );
}

/**
 * What turning it off does, with how many keys stop working, counted each time the dialog opens. Until the count is there, and when
 * it cannot be had, it says every active key and no number.
 */
function WhatStops() {
  const { t } = useTranslation();
  const active = useQuery({ queryKey: ["integrationClients", "active"], queryFn: countActiveIntegrationClients, gcTime: 0 });
  const stops =
    active.data === undefined || active.isError
      ? t("settings.switches.agentAccess.confirm.stopsAll")
      : t("settings.switches.agentAccess.confirm.stops", { count: active.data });
  return (
    <>
      {stops} {t("settings.switches.agentAccess.confirm.kept")}
    </>
  );
}
