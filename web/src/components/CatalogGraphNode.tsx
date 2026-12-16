import { memo } from "react";
import { Group, Text, Tooltip, VisuallyHidden } from "@mantine/core";
import { IconFocus2 } from "@tabler/icons-react";
import { Handle, Position, type NodeProps } from "@xyflow/react";
import { useTranslation } from "react-i18next";
import type { GraphNode } from "../api/graph";
import { GRAPH_NODE_HEIGHT, GRAPH_NODE_WIDTH } from "../utils/graphLayout";
import type { AssetFlowNode } from "../utils/catalogGraph";
import AssetIcon from "./AssetIcon";

const MAX_DOTS = 4;

/** One line under the name: what a schema holds, a table's type, a column's data type. */
function SecondaryLine({ node }: { node: GraphNode }) {
  const { t } = useTranslation();
  let text = "";
  if (node.kind === "SCHEMA") text = t("graph.node.tables", { count: node.childCount });
  else if (node.kind === "TABLE" && node.tableType) text = t(`catalog.tableType.${node.tableType}`);
  else if (node.kind === "COLUMN") text = node.dataType ?? "";
  return (
    <Text size="xs" c="dimmed" truncate style={{ flex: 1, minWidth: 0 }}>
      {text}
    </Text>
  );
}

/** Compact classification dots in their registry colour; the names are in the tooltip and for assistive tech. */
function ClassificationDots({ classifications }: { classifications: GraphNode["classifications"] }) {
  const { t } = useTranslation();
  if (classifications.length === 0) return null;
  const names = classifications.map((c) => c.name).join(", ");
  return (
    <Tooltip label={names} withArrow>
      <Group gap={3} wrap="nowrap" aria-label={t("graph.node.classifications", { names })} role="img">
        {classifications.slice(0, MAX_DOTS).map((c) => (
          <span
            key={c.id}
            style={{
              width: 8,
              height: 8,
              borderRadius: "50%",
              flexShrink: 0,
              background: `var(--mantine-color-${c.color}-filled)`,
            }}
          />
        ))}
        {classifications.length > MAX_DOTS && (
          <Text size="xs" c="dimmed" aria-hidden>
            +{classifications.length - MAX_DOTS}
          </Text>
        )}
      </Group>
    </Tooltip>
  );
}

/**
 * A node of the relationship graph: kind icon, name, one secondary line and the classification dots. It is
 * named by its visible text. A selected node gets a heavier border, the focused one a target mark: neither
 * relies on colour.
 */
function CatalogGraphNode({ data }: NodeProps<AssetFlowNode>) {
  const { t } = useTranslation();
  const { apiNode: node, selected, focused } = data;
  return (
    <div style={{ width: GRAPH_NODE_WIDTH, height: GRAPH_NODE_HEIGHT }}>
      <Handle type="target" position={Position.Left} />
      <div
        role="button"
        tabIndex={0}
        aria-pressed={selected}
        onKeyDown={(event) => {
          if (event.key === "Enter" || event.key === " ") {
            event.preventDefault();
            event.currentTarget.click();
          }
        }}
        style={{
          width: "100%",
          height: "100%",
          boxSizing: "border-box",
          padding: "8px 10px",
          overflow: "hidden",
          cursor: "pointer",
          borderRadius: "var(--mantine-radius-md)",
          background: "var(--mantine-color-body)",
          border: selected
            ? "2px solid var(--mantine-primary-color-filled)"
            : "1px solid var(--mantine-color-default-border)",
        }}
      >
        <Group gap={6} wrap="nowrap">
          <AssetIcon kind={node.kind} tableType={node.tableType} />
          <Text size="sm" fw={focused ? 700 : 600} truncate style={{ flex: 1, minWidth: 0 }}>
            {node.name}
          </Text>
          {focused && (
            <>
              <IconFocus2 size={14} aria-hidden />
              <VisuallyHidden>{t("graph.node.focused")}</VisuallyHidden>
            </>
          )}
        </Group>
        <Group gap={6} wrap="nowrap" mt={4}>
          <SecondaryLine node={node} />
          <ClassificationDots classifications={node.classifications} />
        </Group>
      </div>
      <Handle type="source" position={Position.Right} />
    </div>
  );
}

export default memo(CatalogGraphNode);
