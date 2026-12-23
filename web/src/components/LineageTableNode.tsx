import { memo, useContext, useId, type CSSProperties, type MouseEvent, type ReactNode } from "react";
import { VisuallyHidden } from "@mantine/core";
import { IconAlertTriangle, IconFocus2, IconTag, type Icon } from "@tabler/icons-react";
import { Handle, type NodeProps } from "@xyflow/react";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { LineageActionsContext } from "../utils/lineageActions";
import { MARK_STROKE, markStroke } from "../utils/lineageColours";
import {
  LINEAGE_HEADER_HEIGHT,
  LINEAGE_NODE_WIDTH,
  LINEAGE_ROW_HEIGHT,
  placeOf,
  type LineageFlowNode,
  type LineageNodeData,
  type LineageSide,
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

const HIDDEN_SIDES = {
  upstream: { at: "left", more: "lineage.node.moreSources", show: "lineage.node.showSources", hide: "lineage.node.hideSources" },
  downstream: { at: "right", more: "lineage.node.moreResults", show: "lineage.node.showResults", hide: "lineage.node.hideResults" },
} as const;

/**
 * How many of a table's sources or results are not on screen: a short mark at that edge of the header. Where that side can be
 * opened it is a button that shows them, and one that was opened has a minus that hides them again.
 */
function HiddenMark({
  table,
  count,
  side,
  press,
  onPress,
}: {
  /** The name of the table, which the words of the button say: a canvas has many of them. */
  table: string;
  count: number;
  side: LineageSide;
  press: "show" | "hide" | null;
  onPress: () => void;
}) {
  const { t } = useTranslation();
  if (count === 0 && press !== "hide") return null;
  const keys = HIDDEN_SIDES[side];
  const text = press === "hide" ? "−" : `+${count}`;
  const style: CSSProperties = { position: "absolute", fontSize: 11, fontWeight: 600, color: MUTED, lineHeight: 1 };
  if (press === null) {
    const label = t(keys.more, { count });
    return (
      <span title={label} style={{ ...style, [keys.at]: 4, top: 4 }}>
        <span aria-hidden="true">{text}</span>
        <VisuallyHidden>{label}</VisuallyHidden>
      </span>
    );
  }
  const words = press === "hide" ? t(keys.hide, { name: table }) : t(keys.show, { count, name: table });
  return (
    // Not a tab stop, as the rows are not: the keyboard opens a side from the panel of the table.
    <button
      type="button"
      tabIndex={-1}
      title={words}
      onClick={(event) => {
        event.stopPropagation();
        onPress();
      }}
      style={{
        ...style,
        [keys.at]: 0,
        // Below the band of an owner's colour.
        top: 6,
        minWidth: 24,
        height: 24,
        padding: 0,
        cursor: "pointer",
        fontFamily: "inherit",
        background: "var(--mantine-color-body)",
        border: "1px solid var(--mantine-color-default-border)",
        borderRadius: "var(--mantine-radius-sm)",
      }}
    >
      <span aria-hidden="true">{text}</span>
      <VisuallyHidden>{words}</VisuallyHidden>
    </button>
  );
}

/** A tag or a triangle, with a number where it stands for several columns. The words for it are beside it, hidden. */
function Mark({ icon: Shape, color, title, count }: { icon: Icon; color: string; title: string; count?: number }) {
  return (
    <span aria-hidden="true" title={title} style={{ display: "inline-flex", alignItems: "center", gap: 2, flexShrink: 0, color, fontWeight: 600 }}>
      <Shape size={12} />
      {count}
    </span>
  );
}

const TAG = { icon: IconTag, color: MARK_STROKE };
/** Orange is the app's soft finding. */
const WARNING = { icon: IconAlertTriangle, color: markStroke("orange") };

/** The sign at the end of the row of a column, and what it means. */
function RowMark({ mark, name }: { mark: "carries" | "check"; name: string }) {
  const { t } = useTranslation();
  const words = t(mark === "check" ? "lineage.node.check" : "lineage.node.carries", { name });
  return (
    <>
      <Mark {...(mark === "check" ? WARNING : TAG)} title={words} />{" "}
      <VisuallyHidden component="span">{words}</VisuallyHidden>
    </>
  );
}

/** What the header of a box says of the classification drawn: each sign with its words. */
function headerMarks(marked: NonNullable<LineageNodeData["marked"]>, t: TFunction) {
  const { name, carries, carrying, checks } = marked;
  const marks: { sign: typeof TAG; words: string; count?: number }[] = [];
  if (carries) marks.push({ sign: TAG, words: t("lineage.node.carries", { name }) });
  else if (carrying > 0) marks.push({ sign: TAG, words: t("lineage.node.carriesColumns", { name, count: carrying }), count: carrying });
  if (checks > 0) marks.push({ sign: WARNING, words: t("lineage.node.checks", { count: checks }), count: checks });
  return marks;
}

/** The mark of a whole box: a result to check says more than what it carries. */
function boxMark(marked: LineageNodeData["marked"]): "check" | "carries" | undefined {
  if (!marked) return undefined;
  if (marked.checks > 0) return "check";
  return marked.carries || marked.carrying > 0 ? "carries" : undefined;
}

function RowButton({
  children,
  onClick,
  style,
  ...props
}: {
  children: ReactNode;
  onClick: () => void;
  style: CSSProperties;
  title?: string;
  "aria-pressed"?: boolean;
  "data-path"?: string;
  "data-mark"?: string;
}) {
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
  const { table, path, selected, focused, owner, marked } = data;
  // Coloured by owner, the owner is written on the box: never colour alone.
  const place = owner ? t("lineage.node.ownerPlace", { owner: owner.name ?? t("assets.owner.none"), place: placeOf(table) }) : placeOf(table);
  const offPath = path === "off";
  const marks = marked ? headerMarks(marked, t) : [];
  return (
    <div
      data-table={table.name}
      data-path={path}
      data-owner={owner ? (owner.key ?? "") : undefined}
      data-mark={boxMark(marked)}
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
            // The band takes no room, as the path's accent takes none; rounded with the box it lies on.
            ...(owner?.stroke
              ? { boxShadow: `inset 0 4px 0 ${owner.stroke}`, borderRadius: "var(--mantine-radius-md) var(--mantine-radius-md) 0 0" }
              : {}),
          }}
        >
          <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0 }}>
            <AssetIcon kind="TABLE" tableType={table.tableType} style={{ flexShrink: 0 }} />
            <span style={{ ...truncate, flex: 1, fontSize: "var(--mantine-font-size-sm)", fontWeight: focused || path === "on" ? 700 : 600 }} title={table.name}>
              {table.name}
            </span>
            {focused && <IconFocus2 size={14} aria-hidden="true" style={{ flexShrink: 0 }} />}
          </span>{" "}
          <span style={{ display: "flex", alignItems: "center", gap: 6, minWidth: 0, fontSize: "var(--mantine-font-size-xs)" }}>
            <span style={{ ...truncate, flex: 1, color: MUTED }} title={place}>
              {place}
            </span>
            {marks.map(({ sign, words, count }) => (
              <Mark key={words} {...sign} title={words} count={count} />
            ))}
          </span>{" "}
          {/* The header is named by what it shows, followed by this. */}
          <VisuallyHidden component="span">
            {[t("lineage.node.counts", { sources: table.derivedFrom, results: table.feeds }), ...marks.map(({ words }) => `${words}.`)].join(" ")}
          </VisuallyHidden>
        </div>
        {focused && (
          <VisuallyHidden id={focusId}>{t("graph.node.focused")}</VisuallyHidden>
        )}
        <HiddenMark
          table={table.name}
          count={data.hiddenSources}
          side="upstream"
          press={data.openSources}
          onPress={() => actions.onToggleSide(table.id, "upstream")}
        />
        <HiddenMark
          table={table.name}
          count={data.hiddenResults}
          side="downstream"
          press={data.openResults}
          onPress={() => actions.onToggleSide(table.id, "downstream")}
        />
      </div>
      {data.rows.map(({ column, lit, picked, mark }) => (
        <RowButton
          key={column.id}
          onClick={() => actions.onPickColumn(column.id)}
          aria-pressed={picked}
          data-path={lit ? "on" : path === "none" ? "none" : "off"}
          data-mark={mark ?? undefined}
          title={column.dataType ? `${column.name}: ${column.dataType}` : column.name}
          style={{ ...pathStyle(path, lit), ...(picked ? { background: "var(--mantine-primary-color-light)" } : {}) }}
        >
          <span style={{ ...truncate, flex: 1 }}>{column.name}</span>{" "}
          <span style={{ ...truncate, maxWidth: "45%", color: MUTED, fontWeight: 400 }}>{column.dataType}</span>{" "}
          {mark && marked && <RowMark mark={mark} name={marked.name} />}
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
