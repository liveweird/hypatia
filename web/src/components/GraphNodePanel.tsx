import { ActionIcon, Button, CloseButton, Group, Paper, Stack, Text } from "@mantine/core";
import { IconArrowDown, IconArrowLeft, IconArrowRight, IconArrowUp, IconFocus2 } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { GraphNode } from "../api/graph";
import { assetPlace } from "../utils/assetPlace";
import AssetIcon from "./AssetIcon";
import ClassificationBadges from "./ClassificationBadges";

/** How far one press of a "Move" button takes a box, in pixels of the picture. */
const MOVE_STEP = 40;
const MOVES = [
  { label: "graph.arrange.moveLeft", dx: -1, dy: 0, Icon: IconArrowLeft },
  { label: "graph.arrange.moveRight", dx: 1, dy: 0, Icon: IconArrowRight },
  { label: "graph.arrange.moveUp", dx: 0, dy: -1, Icon: IconArrowUp },
  { label: "graph.arrange.moveDown", dx: 0, dy: 1, Icon: IconArrowDown },
] as const;

/** Arranging without a drag: for a pointer that cannot hold and move, and for a finger, which pans. */
function MoveButtons({ onMove }: { onMove: (dx: number, dy: number) => void }) {
  const { t } = useTranslation();
  return (
    <Group gap={4} role="group" aria-label={t("graph.arrange.move")}>
      <Text size="xs" c="dimmed" mr={4}>
        {t("graph.arrange.move")}
      </Text>
      {MOVES.map(({ label, dx, dy, Icon }) => (
        <ActionIcon key={label} variant="default" aria-label={t(label)} title={t(label)} onClick={() => onMove(dx * MOVE_STEP, dy * MOVE_STEP)}>
          <Icon size={16} />
        </ActionIcon>
      ))}
    </Group>
  );
}

/** The details of the clicked node, floating over the canvas, with the two things to do next: focus on it or open it. */
export default function GraphNodePanel({
  node,
  isFocus,
  onFocus,
  onClose,
  onMove,
}: {
  node: GraphNode;
  isFocus: boolean;
  onFocus: () => void;
  onClose: () => void;
  /** Moves the box; none where boxes cannot be arranged. */
  onMove?: (dx: number, dy: number) => void;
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
      style={{ marginLeft: "auto", marginTop: 4, width: 280, pointerEvents: "auto" }}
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
        {onMove && <MoveButtons onMove={onMove} />}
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
