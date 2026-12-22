import { memo, useContext, useId, type CSSProperties, type MouseEvent, type ReactNode } from "react";
import { VisuallyHidden } from "@mantine/core";
import { IconFocus2 } from "@tabler/icons-react";
import { Handle, type NodeProps } from "@xyflow/react";
import { useTranslation } from "react-i18next";
import { LineageActionsContext } from "../utils/lineageActions";
import {
  LINEAGE_HEADER_HEIGHT,
  LINEAGE_NODE_WIDTH,
  LINEAGE_ROW_HEIGHT,
  placeOf,
  type LineageFlowNode,
  type LineageNodeData,
} from "../utils/lineageGraph";
import AssetIcon from "./AssetIcon";

/** Quieter than the text and still 4.5:1 on the box in both schemes, which Mantine's `dimmed` is not. */
const MUTED = "light-dark(var(--mantine-color-gray-7), var(--mantine-color-dark-1))";
const ACCENT = "inset 3px 0 0 var(--mantine-primary-color-filled)";

const truncate: CSSProperties = { overflow: "hidden", textOverflow: "ellipsis", whiteSpace: "nowrap", minWidth: 0 };

const rowStyle: CSSProperties = {
  display: "flex",
  alignItems: "center",
  gap: 8,
  width: "100%",
  height: LINEAGE_ROW_HEIGHT,
  boxSizing: "border-box",
  padding: "0 10px",
  border: "none",
  borderTop: "1px solid var(--mantine-color-default-border)",
  background: "transparent",
  font: "inherit",
  fontSize: "var(--mantine-font-size-xs)",
  color: "var(--mantine-color-text)",
  textAlign: "left",
};

/** Path first by weight and by the accent bar; off the path by the quieter text. Never by colour alone, never by opacity of text. */
function pathStyle(path: LineageNodeData["path"], lit: boolean): CSSProperties {
  if (lit) return { fontWeight: 700, boxShadow: ACCENT };
  return path === "none" ? {} : { color: MUTED };
}

/** How many of a table's sources or results are not on screen: a short mark at that edge of the header. */
function HiddenMark({ count, side, label }: { count: number; side: "left" | "right"; label: string }) {
  if (count === 0) return null;
  return (
    <span
      title={label}
      style={{ position: "absolute", [side]: 4, top: 4, fontSize: 11, fontWeight: 600, color: MUTED, lineHeight: 1 }}
    >
      <span aria-hidden="true">+{count}</span>
      <VisuallyHidden>{label}</VisuallyHidden>
    </span>
  );
}

function RowButton({
  children,
  onClick,
  style,
  ...props
}: { children: ReactNode; onClick: () => void; style: CSSProperties; title?: string; "aria-pressed"?: boolean; "data-path"?: string }) {
  const click = (event: MouseEvent) => {
    event.stopPropagation();
    onClick();
  };
  return (
    // Not a tab stop: a table may have hundreds, and the panel of the table offers each column to the keyboard.
    <button type="button" tabIndex={-1} onClick={click} style={{ ...rowStyle, cursor: "pointer", ...style }} {...props}>
      {children}
    </button>
  );
}

/**
 * A table of the lineage canvas: a header that opens its details, and a row for each column that takes part in a flow. Lines end at
 * the rows, so every height here is one of the constants the handles are placed by (`utils/lineageGraph.ts`).
 */
function LineageTableNode({ data }: NodeProps<LineageFlowNode>) {
  const { t } = useTranslation();
  const actions = useContext(LineageActionsContext);
  const focusId = useId();
  const { table, path, selected, focused } = data;
  const place = placeOf(table);
  const offPath = path === "off";
  return (
    <div
      data-table={table.name}
      data-path={path}
      style={{
        width: LINEAGE_NODE_WIDTH,
        height: data.height,
        borderRadius: "var(--mantine-radius-md)",
        background: "var(--mantine-color-body)",
        // An outline takes no room, so the rows stay where the handles are.
        outline: selected
          ? "2px solid var(--mantine-primary-color-filled)"
          : `1px solid ${offPath ? "var(--mantine-color-default-border)" : "light-dark(var(--mantine-color-gray-5), var(--mantine-color-dark-2))"}`,
        outlineOffset: selected ? -2 : -1,
        color: offPath ? MUTED : "var(--mantine-color-text)",
      }}
    >
      {data.handles.map((handle) => (
        <Handle
          key={handle.id}
          id={handle.id}
          type={handle.type}
          position={handle.position}
          isConnectable={false}
          style={{ top: handle.y + handle.height / 2, opacity: 0 }}
        />
      ))}
      <div style={{ position: "relative", height: LINEAGE_HEADER_HEIGHT }}>
        <div
          role="button"
          tabIndex={0}
          aria-pressed={selected}
          aria-describedby={focused ? focusId : undefined}
          onClick={() => actions.onSelectTable(table.id)}
          onKeyDown={(event) => {
            if (event.key === "Enter" || event.key === " ") {
              event.preventDefault();
              event.currentTarget.click();
            }
          }}
          style={{
            height: "100%",
            boxSizing: "border-box",
            padding: "8px 24px",
            cursor: "pointer",
            display: "flex",
            flexDirection: "column",
            justifyContent: "center",
            gap: 2,
          }}
        >
          <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0 }}>
            <AssetIcon kind="TABLE" tableType={table.tableType} style={{ flexShrink: 0 }} />
            <span style={{ ...truncate, flex: 1, fontSize: "var(--mantine-font-size-sm)", fontWeight: focused || path === "on" ? 700 : 600 }} title={table.name}>
              {table.name}
            </span>
            {focused && <IconFocus2 size={14} aria-hidden="true" style={{ flexShrink: 0 }} />}
          </span>{" "}
          <span style={{ ...truncate, fontSize: "var(--mantine-font-size-xs)", color: MUTED }} title={place}>
            {place}
          </span>{" "}
          {/* The header is named by what it shows, followed by this. */}
          <VisuallyHidden component="span">{t("lineage.node.counts", { sources: table.derivedFrom, results: table.feeds })}</VisuallyHidden>
        </div>
        {focused && (
          <VisuallyHidden id={focusId}>{t("graph.node.focused")}</VisuallyHidden>
        )}
        <HiddenMark count={data.hiddenSources} side="left" label={t("lineage.node.moreSources", { count: data.hiddenSources })} />
        <HiddenMark count={data.hiddenResults} side="right" label={t("lineage.node.moreResults", { count: data.hiddenResults })} />
      </div>
      {data.rows.map(({ column, lit, picked }) => (
        <RowButton
          key={column.id}
          onClick={() => actions.onPickColumn(column.id)}
          aria-pressed={picked}
          data-path={lit ? "on" : path === "none" ? "none" : "off"}
          title={column.dataType ? `${column.name}: ${column.dataType}` : column.name}
          style={{ ...pathStyle(path, lit), ...(picked ? { background: "var(--mantine-primary-color-light)" } : {}) }}
        >
          <span style={{ ...truncate, flex: 1 }}>{column.name}</span>{" "}
          <span style={{ ...truncate, maxWidth: "45%", color: MUTED, fontWeight: 400 }}>{column.dataType}</span>
        </RowButton>
      ))}
      {data.toggle && (
        <RowButton
          onClick={() => actions.onToggleRows(table.id)}
          data-path={data.restLit ? "on" : undefined}
          style={pathStyle(path, data.restLit)}
        >
          {data.toggle === "more"
            ? t("lineage.node.moreColumns", { count: data.hiddenColumns })
            : t("lineage.node.fewerColumns")}
        </RowButton>
      )}
      {data.columnCount !== null && (
        <div data-path={data.restLit ? "on" : undefined} style={{ ...rowStyle, ...pathStyle(path, data.restLit) }}>
          {t("lineage.node.columnCount", { count: data.columnCount })}
        </div>
      )}
    </div>
  );
}

export default memo(LineageTableNode);
