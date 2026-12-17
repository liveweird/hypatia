import { Button, CloseButton, Group, Paper, Stack, Text } from "@mantine/core";
import { IconFocus2 } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { GraphNode } from "../api/graph";
import { assetPlace } from "../utils/assetPlace";
import AssetIcon from "./AssetIcon";
import ClassificationBadges from "./ClassificationBadges";

/** The details of the clicked node, floating over the canvas, with the two things to do next: focus on it or open it. */
export default function GraphNodePanel({
  node,
  isFocus,
  onFocus,
  onClose,
}: {
  node: GraphNode;
  isFocus: boolean;
  onFocus: () => void;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const detail =
    node.kind === "TABLE" && node.tableType
      ? t(`catalog.tableType.${node.tableType}`)
      : (node.kind === "COLUMN" ? node.dataType : t(`catalog.kind.${node.kind}`));
  return (
    <Paper
      withBorder
      shadow="md"
      radius="md"
      p="sm"
      role="region"
      aria-label={t("graph.panel.title", { name: node.name })}
      style={{ position: "absolute", top: 12, right: 12, width: 280, zIndex: 5 }}
    >
      <Stack gap="xs">
        <Group gap={6} wrap="nowrap" justify="space-between" align="flex-start">
          <Group gap={6} wrap="nowrap" miw={0}>
            <AssetIcon kind={node.kind} tableType={node.tableType} />
            <Text fw={600} size="sm" style={{ overflowWrap: "anywhere" }}>
              {node.name}
            </Text>
          </Group>
          <CloseButton size="sm" aria-label={t("graph.panel.close")} onClick={onClose} />
        </Group>
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {[assetPlace(node), detail].filter((part) => part).join(" · ")}
        </Text>
        <Text size="xs" c={node.owner ? undefined : "dimmed"} style={{ overflowWrap: "anywhere" }}>
          {node.owner ? t("graph.panel.owner", { name: node.owner.name }) : t("assets.owner.none")}
        </Text>
        <ClassificationBadges own={node.classifications} />
        <Group gap="xs">
          <Button size="xs" leftSection={<IconFocus2 size={14} />} onClick={onFocus} disabled={isFocus}>
            {t("graph.panel.focus")}
          </Button>
          <Button size="xs" variant="default" component={RouterLink} to={`/assets/${node.id}`}>
            {t("graph.panel.open")}
          </Button>
        </Group>
      </Stack>
    </Paper>
  );
}
