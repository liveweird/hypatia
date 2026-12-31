import { Alert, Anchor, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { useSwitchedOff } from "../hooks/useSwitch";

/** Said above the keys while agent access is off: they can be prepared, and do not work yet. */
export default function AgentAccessNotice() {
  const { t } = useTranslation();
  const off = useSwitchedOff("AGENT_ACCESS");
  if (!off) return null;
  return (
    <Alert color="orange" variant="light" title={t("integration.agentAccessOff.title")}>
      <Text size="sm">{t("integration.agentAccessOff.message")}</Text>
      <Anchor component={RouterLink} to="/settings" size="sm" fw={600}>
        {t("integration.agentAccessOff.link")}
      </Anchor>
    </Alert>
  );
}
