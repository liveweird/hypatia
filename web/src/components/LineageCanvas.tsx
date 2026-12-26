import { useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState, type ReactNode } from "react";
import { Box, Paper, useComputedColorScheme } from "@mantine/core";
import { Background, Controls, ReactFlow, type Edge, type ReactFlowInstance } from "@xyflow/react";
import "@xyflow/react/dist/style.css";
import { useTranslation } from "react-i18next";
import { useGatedLayout } from "../hooks/useGatedLayout";
import { pictureBounds } from "../utils/catalogGraph";
import { GRAPH_MIN_ZOOM, isVirtualized } from "../utils/graphLayout";
import { LineageActionsContext, type LineageActions } from "../utils/lineageActions";
import { colouringOf, MARK_VARIABLE, markStroke } from "../utils/lineageColours";
import {
  lineageFrames,
  openedCount,
  samePicture,
  toggledBoxes,
  toLineageEdges,
  toLineageLayoutRequest,
  toLineageNodes,
  viewAfterToggle,
  type DrawnLineage,
  type LineageEdgeData,
  type LineageFlowNode,
  type LineageModel,
  type LineageSelection,
  type Opened,
  type LineageView,
} from "../utils/lineageGraph";
import GraphFrames from "./GraphFrames";
import GraphLayoutGate from "./GraphLayoutGate";
import GraphLinkEdge from "./GraphLinkEdge";
import LineageTableNode from "./LineageTableNode";

/** The page's actions, as one object for as long as the canvas lives: a new one at every render would redraw every node. */
function useStableActions(actions: LineageActions): LineageActions {
  const latest = useRef(actions);
  useLayoutEffect(() => {
    latest.current = actions;
  });
  const [stable] = useState<LineageActions>(() => ({
    onSelectTable: (tableId) => latest.current.onSelectTable(tableId),
    onPickColumn: (columnId) => latest.current.onPickColumn(columnId),
    onToggleRows: (tableId) => latest.current.onToggleRows(tableId),
    onToggleSide: (tableId, side) => latest.current.onToggleSide(tableId, side),
  }));
  return stable;
}

/** The table whose side was just opened or hidden: the view holds it where it is. A new object at every press. */
export type LineageAnchor = { tableId: number };

/** The room between the floating panel and the right edge of the canvas (`LineagePanel`). */
const PANEL_MARGIN = 12;

/**
 * How much of the canvas, from its right edge, is out of sight under the floating panel. None where that would be more than half of
 * it, as on a phone: what is left there is no view to hold anything in.
 */
function coveredBy(canvas: HTMLElement): number {
  const panel = canvas.querySelector<HTMLElement>("[data-lineage-panel]");
  const covered = panel ? panel.offsetWidth + PANEL_MARGIN : 0;
  return covered > canvas.clientWidth / 2 ? 0 : covered;
}

/** The view that keeps the pressed table where it was; null where the whole picture is to be looked at. */
function heldView(
  flow: ReactFlowInstance<LineageFlowNode>,
  canvas: HTMLElement,
  before: DrawnLineage,
  after: DrawnLineage,
  anchor: LineageAnchor,
) {
  const boxes = toggledBoxes(before, after, anchor.tableId);
  if (!boxes) return null;
  const covered = coveredBy(canvas);
  const size = { width: canvas.clientWidth - covered, height: canvas.clientHeight };
  return { ...viewAfterToggle(flow.getViewport(), size, boxes.was, boxes.now, boxes.group), covered };
}

const NODE_TYPES = { table: LineageTableNode };
const EDGE_TYPES = { link: GraphLinkEdge };

/**
 * Lays the lineage out off the main thread and draws it: the large-graph gate, the computing and failed states, then the canvas with
 * its database frames. The gate is `GraphCanvas`'s, without a coarser level to offer. The panel of what is selected floats over the
 * canvas, or stands under the gate where there is no canvas to float over.
 */
export default function LineageCanvas({
  model,
  question,
  view,
  opened,
  anchor,
  onSelect,
  actions,
  panel,
}: {
  model: LineageModel;
  /** What `model` was asked with: one object for as long as the parameters say the same, however often they are answered. */
  question: object;
  view: LineageView;
  /** The tables opened one by one, as their marks say it: at once, also while the picture of before is still drawn. */
  opened: Opened;
  anchor: LineageAnchor | null;
  onSelect: (selection: LineageSelection | null) => void;
  actions: LineageActions;
  panel: (floating: boolean) => ReactNode;
}) {
  const { t } = useTranslation();
  const colorScheme = useComputedColorScheme("light");
  const { expanded, path, selection } = view;
  const stableActions = useStableActions(actions);
  const build = useCallback(
    (showAll: boolean) => ({ request: toLineageLayoutRequest(model, expanded, showAll), model, expanded, question }),
    [model, expanded, question],
  );
  // "Show everything" is said about a question, not about one answer to it: a refetch does not ask again.
  const { drawn, gate } = useGatedLayout(question, model.tables.size, build);
  const [flow, setFlow] = useState<ReactFlowInstance<LineageFlowNode> | null>(null);

  // The colouring of the picture that is drawn, which for the time of a layout is that of the answer before.
  const { by, key } = view.colouring;
  const colouring = useMemo(() => colouringOf(drawn?.source.model ?? null, by, key), [drawn, by, key]);
  const marked = colouring.marks?.classification;
  // The sizes are those the positions were computed for; what is lit, chosen and coloured is what it is now.
  const nodes = useMemo(
    () =>
      drawn
        ? toLineageNodes(drawn.source.model, drawn.positions, { expanded: drawn.source.expanded, path, selection, colouring }, opened)
        : [],
    [drawn, path, selection, colouring, opened],
  );
  const edges = useMemo(
    () => (drawn ? toLineageEdges(drawn.source.model, drawn.positions, { expanded: drawn.source.expanded, path, selection, colouring }) : []),
    [drawn, path, selection, colouring],
  );
  const frames = useMemo(() => (drawn ? lineageFrames(drawn.source.model, drawn.positions, drawn.source.expanded) : []), [drawn]);

  // The answer to another question is a different picture: look at all of it. Showing more rows of a table is the same picture, and
  // does not move it, nor does a newer answer to the same question that puts every box where it was (a result marked from the picture).
  // The answer to a press on a side of a table keeps that table in its place (`viewAfterToggle`).
  const canvas = useRef<HTMLDivElement>(null);
  const fitted = useRef<{ flow: unknown; model: LineageModel; question: object } | null>(null);
  const laidOut = useRef<DrawnLineage | null>(null);
  const answered = useRef<LineageAnchor | null>(null);
  useEffect(() => {
    if (!flow || !drawn || frames.length === 0) return;
    const before = laidOut.current;
    const after = { ...drawn.source, positions: drawn.positions };
    laidOut.current = after;
    if (fitted.current?.flow === flow && fitted.current.model === after.model) return;
    const sameCanvas = fitted.current?.flow === flow;
    // Of the answer that was laid out, which for the time of a layout is not the one asked for.
    const sameQuestion = sameCanvas && fitted.current?.question === drawn.source.question;
    fitted.current = { flow, model: after.model, question: drawn.source.question };
    const press = anchor === answered.current ? null : anchor;
    answered.current = anchor;
    if (sameQuestion && before && samePicture(before, after)) return;
    const held = press && sameCanvas && before && canvas.current ? heldView(flow, canvas.current, before, after, press) : null;
    if (!held) void flow.fitBounds(pictureBounds(frames), { padding: "24px" });
    else if ("viewport" in held) void flow.setViewport(held.viewport);
    else void flow.fitBounds(held.bounds, { padding: { right: `${held.covered}px` } });
  }, [flow, drawn, frames, anchor]);

  const inPlaceOfCanvas = (content: ReactNode) => (
    <Box>
      {content}
      {panel(false)}
    </Box>
  );
  if (gate?.kind === "large") {
    return inPlaceOfCanvas(
      <GraphLayoutGate
        {...gate}
        nodes={model.tables.size}
        edges={model.flows.size}
        canShowTopLevel={false}
        onShowTopLevel={() => {}}
      />,
    );
  }
  if (gate?.kind === "tooLarge") {
    let text = t(model.lineage.focusId === null ? "lineage.tooLarge" : "lineage.tooLargeFocus");
    if (openedCount(opened, model) > 0) text = `${text} ${t("lineage.more.alsoHide")}`;
    return inPlaceOfCanvas(<GraphLayoutGate kind="tooLarge" text={text} />);
  }
  if (gate) return inPlaceOfCanvas(<GraphLayoutGate {...gate} />);

  return (
    <Paper
      ref={canvas}
      withBorder
      radius="md"
      // One classification is drawn at a time: its lines, arrows and icons all take this.
      style={{ position: "relative", height: "max(420px, 65vh)", ...(marked ? { [MARK_VARIABLE]: markStroke(marked.color) } : {}) }}
    >
      <LineageActionsContext.Provider value={stableActions}>
        <ReactFlow
          nodes={nodes}
          edges={edges}
          nodeTypes={NODE_TYPES}
          edgeTypes={EDGE_TYPES}
          onInit={setFlow}
          onPaneClick={() => onSelect(null)}
          onEdgeClick={(_event, edge: Edge) => {
            const line = (edge.data as LineageEdgeData | undefined)?.line;
            if (line) onSelect(line);
          }}
          forceColorMode={colorScheme}
          onlyRenderVisibleElements={isVirtualized(nodes.length)}
          // React Flow forwards unknown props to its wrapper; tests read the drawn count here.
          data-drawn-nodes={nodes.length}
          minZoom={GRAPH_MIN_ZOOM}
          nodesDraggable={false}
          nodesConnectable={false}
          nodesFocusable={false}
          edgesFocusable={false}
        >
          <GraphFrames frames={frames} />
          <Background />
          <Controls showInteractive={false} />
        </ReactFlow>
      </LineageActionsContext.Provider>
      {panel(true)}
    </Paper>
  );
}
