import dagre from "@dagrejs/dagre";

/**
 * Pure graph layout: the dagre left-to-right layout over plain node ids and cluster keys,
 * with the canvas size constants and dagre options the graph pages share. Nothing here knows
 * a node's payload — a page maps its own nodes into a [LayoutRequest].
 */

// Fixed footprint for layout; a custom node component caps itself to the same box.
export const GRAPH_NODE_WIDTH = 200;
export const GRAPH_NODE_HEIGHT = 64;

function clusterKeysOf(clusters: Iterable<string | undefined>): string[] {
  return [...new Set([...clusters].filter((cluster): cluster is string => cluster !== undefined))]
    .sort((a, b) => a.localeCompare(b));
}

/** The manual-mode position overlay: dragged positions by node id. */
export type GraphPositions = Record<string, { x: number; y: number }>;

/** The dagre knobs the pages choose (see [layoutOptions]); both default to dagre's own. */
export interface LayoutOptions {
  ranker?: "network-simplex" | "tight-tree";
  disableOptimalOrderHeuristic?: boolean;
}

/**
 * The drawn-node count above which a canvas stops laying out on its own and asks first (a
 * large-graph gate). Measured with dagre 3.1.1: 300 nodes lay out in well under a second,
 * 1,000 nodes / 3,435 edges take minutes on the default ranker — past this size the layout is
 * both slow and unreadable.
 */
export const LARGE_GRAPH_NODES = 300;

/**
 * The canvases' minimum zoom (React Flow's own default is 0.5, which `fitView` silently
 * clamps to). A CONSTANT 0.05, not a per-graph fit scale: a gated top-level view needs
 * 0.07-0.14 to fit in one view (measured on 1,000 nodes), a computed floor would make the
 * zoom-out limit and the Controls' disabled state move with every filter change, and the floor
 * cannot rescue "Show everything" anyway (a 1,000-node layout is about 75,000 px tall, so it
 * would need 0.009 and fit to a sliver). It applies to every canvas, graphs at or under the
 * gate included.
 */
export const GRAPH_MIN_ZOOM = 0.05;

/**
 * Whether a canvas drawing [drawnNodes] nodes is VIRTUALIZED: React Flow then mounts only the
 * nodes and edges in view (`onlyRenderVisibleElements`). The same 300-node limit the gate uses, so
 * only a graph that needed "Show everything" ever is, and every smaller canvas keeps mounting all
 * of its nodes. Deliberately NOT paired with declared node sizes or `fitView` options — React
 * Flow then measures only what is mounted and fits to the visible subset.
 */
export function isVirtualized(drawnNodes: number): boolean {
  return drawnNodes > LARGE_GRAPH_NODES;
}

/**
 * The dagre options for a canvas drawing [drawnNodes] nodes. The ranker is ALWAYS `tight-tree`:
 * the default network simplex is insertion-order sensitive, and a 1,000-node graph took
 * 32 s in one input order but 270-503 s in another, while `tight-tree` took 3.9-6.5 s on
 * both. (`longest-path` is never an option: it throws on the
 * compound graph clustering builds.) The optimal-order crossing heuristic is dropped only when
 * the user chose "Show everything" above the large-graph gate — trading edge crossings for a
 * layout that finishes.
 */
export function layoutOptions(drawnNodes: number, showAll: boolean): LayoutOptions {
  return { ranker: "tight-tree", disableOptimalOrderHeuristic: showAll && drawnNodes > LARGE_GRAPH_NODES };
}

/**
 * Everything the dagre call needs, as plain structured-clone-able data — it crosses the
 * `postMessage` boundary to the layout worker (`graphLayoutWorker.ts`), so it carries node ids
 * and cluster keys only, never the page's node payloads.
 */
export interface LayoutRequest {
  /** A node without a size of its own has the graph's fixed one ([GRAPH_NODE_WIDTH] by [GRAPH_NODE_HEIGHT]). */
  nodes: { id: string; cluster?: string; width?: number; height?: number }[];
  edges: { sourceId: string; targetId: string }[];
  clusters?: { key: string; parent?: string }[];
  options?: LayoutOptions;
}

/**
 * The dagre left-to-right layout alone: [LayoutRequest] → each node's TOP-LEFT position by id.
 * Pure and synchronous — the worker and the no-Worker fallback both run exactly this.
 *
 * With two or more cluster keys on the canvas — or one key plus ungrouped nodes — the layout
 * runs as a COMPOUND dagre graph, one cluster per key, so members come out clumped instead of
 * scattered through the ranks (which is what makes drawing a frame around them worthwhile). A
 * single cluster containing every node groups nothing and keeps the non-compound path.
 *
 * Two dagre details are load-bearing. The graph must be built `{ compound: true }` (`setParent`
 * throws otherwise), and each cluster needs an explicit `setNode(id, {})`: `setParent` does
 * auto-create the node, but with the default `undefined` label, and dagre's `updateInputGraph`
 * skips label-less nodes. Never set `rankdir` on a cluster — that switches dagre onto its
 * `recursiveClusterLayout` path, which is a different and far less exercised algorithm.
 */
export function layoutPositions(request: LayoutRequest): GraphPositions {
  const keys = clusterKeysOf([
    ...request.nodes.map((n) => n.cluster),
    ...(request.clusters?.flatMap((cluster) => [cluster.key, cluster.parent]) ?? []),
  ]);
  // One named group plus ungrouped nodes still conveys a real grouping. One group containing
  // the whole canvas does not, and keeps the original non-compound layout cost.
  const grouped = keys.length > 1 || (keys.length === 1 && request.nodes.some((n) => n.cluster === undefined));
  const g = new dagre.graphlib.Graph({ compound: grouped });
  // Clustering needs room for a frame's chrome between neighbouring clusters: dagre's
  // cluster gap comes out at nodesep + 40, and a frame costs about 16 px below plus 36 px above,
  // so 36 leaves the boxes visibly apart without stretching the within-cluster spacing much
  // (24 would leave them touching).
  g.setGraph({
    rankdir: "LR",
    nodesep: grouped ? 36 : 24,
    ranksep: 90,
    // dagre reads the ranker from the GRAPH label (not from layout()'s options).
    ...(request.options?.ranker ? { ranker: request.options.ranker } : {}),
  });
  g.setDefaultEdgeLabel(() => ({}));
  // Cluster ids are dagre-only nodes. Allocate them against the concrete request ids instead
  // of prefixing a user-controlled group key: node ids and group keys
  // can contain any punctuation, so no textual prefix is inherently collision-proof.
  const clusterNodeIds = new Map<string, string>();
  if (grouped) {
    const occupied = new Set(request.nodes.map((node) => node.id));
    let sequence = 0;
    for (const key of keys) {
      let id: string;
      do id = `__hypatia_layout_cluster_${sequence++}`; while (occupied.has(id));
      occupied.add(id);
      clusterNodeIds.set(key, id);
      g.setNode(id, {});
    }
    for (const cluster of request.clusters ?? []) {
      const clusterId = clusterNodeIds.get(cluster.key);
      const parentId = cluster.parent && clusterNodeIds.get(cluster.parent);
      if (clusterId && parentId) g.setParent(clusterId, parentId);
    }
  }
  for (const n of request.nodes) {
    g.setNode(n.id, { width: n.width ?? GRAPH_NODE_WIDTH, height: n.height ?? GRAPH_NODE_HEIGHT });
    if (grouped && n.cluster !== undefined) {
      const parentId = clusterNodeIds.get(n.cluster);
      if (parentId) g.setParent(n.id, parentId);
    }
  }
  for (const e of request.edges) g.setEdge(e.sourceId, e.targetId);
  dagre.layout(g, request.options?.disableOptimalOrderHeuristic ? { disableOptimalOrderHeuristic: true } : undefined);

  const positions: GraphPositions = {};
  for (const n of request.nodes) {
    const pos = g.node(n.id);
    positions[n.id] = { x: pos.x - (n.width ?? GRAPH_NODE_WIDTH) / 2, y: pos.y - (n.height ?? GRAPH_NODE_HEIGHT) / 2 };
  }
  return positions;
}
