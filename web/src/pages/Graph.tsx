import { useMemo, useState } from "react";
import { Alert, Badge, Box, CloseButton, Group, SegmentedControl, Select, Stack, Switch, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconTopologyStar3 } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { useNavigate } from "react-router-dom";
import { getAsset, type AssetKind, type AssetFilters } from "../api/assets";
import {
  GRAPH_DEPTHS,
  GRAPH_LEVELS,
  getGraph,
  type GraphLevel,
  type GraphNode,
  type GraphParams,
  type SuggestedGraphLine,
} from "../api/graph";
import AssetFilterPanel from "../components/AssetFilterPanel";
import EmptyState from "../components/EmptyState";
import GraphArrangementReset from "../components/GraphArrangementReset";
import GraphCanvas from "../components/GraphCanvas";
import GraphLegend from "../components/GraphLegend";
import GraphLinkKinds from "../components/GraphLinkKinds";
import GraphOnlyLinked from "../components/GraphOnlyLinked";
import GraphQueryBar from "../components/GraphQueryBar";
import GraphSuggestedLinks from "../components/GraphSuggestedLinks";
import GraphSuggestedOverlay from "../components/GraphSuggestedOverlay";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import { useGraphPositions } from "../hooks/useGraphPositions";
import { useSuggestedGraphLinks } from "../hooks/useSuggestedGraphLinks";
import { useViewFilters } from "../hooks/useViewFilters";
import { GRAPH_FIELDS, withoutOrphanSchema } from "../utils/filterFields";
import { arrangementLevel, isArrangeable } from "../utils/graphArrangement";
import { queryProblemDiagnostics } from "../utils/queryProblem";
import { loadErrorMessage } from "../utils/saveError";
import { suggestedLinksLink } from "../utils/viewLinks";

const SETTINGS_KEY = "graph";
const LEVELS = GRAPH_LEVELS;
const LEVEL_LABEL: Record<GraphLevel, ParseKeys> = {
  SCHEMA: "graph.level.SCHEMA",
  TABLE: "graph.level.TABLE",
  COLUMN: "graph.level.COLUMN",
};
const DEPTHS = GRAPH_DEPTHS;
/**
 * On a level above its own an asset stands for what contains it, below for what it contains. The columns of a whole schema are
 * too many to draw.
 */
const FOCUS_LEVELS: Record<AssetKind, ReadonlyArray<GraphLevel>> = {
  DATABASE: ["SCHEMA", "TABLE"],
  SCHEMA: ["SCHEMA", "TABLE"],
  TABLE: LEVELS,
  COLUMN: LEVELS,
};
const UNFOCUSED_LEVELS: ReadonlyArray<GraphLevel> = ["SCHEMA", "TABLE"];

export default function Graph() {
  const { t, i18n } = useTranslation();
  // The filters, the level, the depth, the focus and the query are all in the address, and the first four are remembered. The
  // focus and the query are not filters: a link that has only them still opens with the person's own filters.
  const filterState = useViewFilters(SETTINGS_KEY, GRAPH_FIELDS, withoutOrphanSchema);
  const { applied: view, set } = filterState;
  const focusId = view.focusId ?? undefined;
  const applied = view.query;
  const storedLevel: GraphLevel = view.level;
  const depth = view.depth;
  const linkKinds = view.linkKinds;
  const linkedOnly = view.linkedOnly;
  const showSuggested = view.suggestedLinks;
  const navigate = useNavigate();
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const [draft, setDraft] = useState(applied);
  const [seenApplied, setSeenApplied] = useState(applied);
  // The address is the source of truth for the applied query: a link that changes it replaces the draft.
  if (seenApplied !== applied) {
    setSeenApplied(applied);
    setDraft(applied);
  }

  // The focus' own kind decides which levels fit it, so the graph waits for it.
  const focusAsset = useQuery({
    queryKey: ["assets", "detail", focusId],
    queryFn: () => getAsset(focusId ?? 0),
    enabled: focusId !== undefined,
  });
  const focusKind = focusAsset.data?.asset.kind;
  const allowedLevels = focusId === undefined ? UNFOCUSED_LEVELS : focusKind ? FOCUS_LEVELS[focusKind] : [];
  const level = allowedLevels.includes(storedLevel) ? storedLevel : allowedLevels[0];
  const ready = level !== undefined && (focusId === undefined || focusAsset.isSuccess);

  const params: GraphParams = {
    // A focus ignores the filters server-side; leaving them out keeps the request honest.
    ...(focusId === undefined ? filterState.params<AssetFilters>("asset") : {}),
    ...filterState.params<GraphParams>("own"),
    level: level ?? "TABLE",
    focusId,
    depth: focusId === undefined ? undefined : depth,
  };
  const graph = useQuery({
    queryKey: ["graph", params],
    queryFn: () => getGraph(params),
    enabled: ready,
    placeholderData: keepPreviousData,
  });

  // What the person arranged, at the level shown; a picture around one asset reads none.
  const arrangeable = isArrangeable(focusId);
  const arrangement = useGraphPositions(arrangementLevel(focusId, level));
  const suggested = useSuggestedGraphLinks(graph, showSuggested);
  // Lines that are no longer known to be so are not drawn: while the last answer is an error there are none, even if an earlier one
  // had some.
  // A kind that is hidden is hidden with what was suggested of it: a removal would be a band under no line.
  const knownLines = suggested.isError ? undefined : suggested.data?.lines;
  const suggestedLines = useMemo(
    () => (linkKinds.length === 0 ? knownLines : knownLines?.filter((line) => linkKinds.includes(line.kind))),
    [knownLines, linkKinds],
  );
  const openSuggested = (line: SuggestedGraphLine) => void navigate(suggestedLinksLink(line));

  const focusOn = (node: GraphNode) => {
    set({ focusId: node.id, ...(node.kind !== "DATABASE" ? { level: node.kind } : {}) });
    setSelectedId(null);
  };
  const clearFocus = () => {
    set({ focusId: null });
    setSelectedId(null);
  };

  const refusedDiagnostics = queryProblemDiagnostics(graph.error);
  const refused = refusedDiagnostics.length > 0;
  const data = graph.data;

  return (
    <Stack gap="sm">
      <PageHeader title={t("graph.title")} description={t("graph.description")} />
      <Group gap="sm" align="center">
        <SegmentedControl
          size="xs"
          aria-label={t("graph.level.label")}
          value={level ?? storedLevel}
          onChange={(value) => set({ level: LEVELS.find((l) => l === value) ?? "TABLE" })}
          data={LEVELS.map((l) => ({
            value: l,
            label: t(LEVEL_LABEL[l]),
            disabled: !allowedLevels.includes(l),
          }))}
        />
        <GraphLinkKinds value={linkKinds} onChange={(kinds) => set({ linkKinds: kinds })} />
        <GraphOnlyLinked value={linkedOnly} focused={focusId !== undefined} onChange={(value) => set({ linkedOnly: value })} />
        {focusId !== undefined && (
          <>
            <Badge
              size="lg"
              variant="light"
              color="gray"
              tt="none"
              rightSection={<CloseButton size="xs" aria-label={t("graph.focus.clear")} onClick={clearFocus} />}
            >
              {t("graph.focus.chip", { name: focusAsset.data?.asset.name ?? focusId })}
            </Badge>
            <Select
              size="xs"
              aria-label={t("graph.focus.depth")}
              data={DEPTHS.map((d) => ({ value: String(d), label: t("graph.focus.depthOption", { depth: d }) }))}
              value={String(depth)}
              onChange={(value) => set({ depth: DEPTHS.find((d) => String(d) === value) ?? 1 })}
              allowDeselect={false}
              w={140}
            />
          </>
        )}
        <Switch
          size="sm"
          label={t("graph.suggested.switch")}
          checked={showSuggested}
          onChange={(event) => set({ suggestedLinks: event.currentTarget.checked })}
        />
      </Group>
      <AssetFilterPanel state={filterState} storageKey={SETTINGS_KEY} savedView="GRAPH">
        {focusId !== undefined && (
          <Text size="xs" c="dimmed">
            {t("graph.filtersIgnored")}
          </Text>
        )}
      </AssetFilterPanel>
      <GraphQueryBar
        beside={
          arrangeable && (
            <GraphArrangementReset graph={graph.isPlaceholderData || graph.isError ? undefined : data} arrangement={arrangement} />
          )
        }
        draft={draft}
        onChange={setDraft}
        applied={applied}
        onRun={() => set({ query: draft.trim() })}
        onClear={() => {
          setDraft("");
          set({ query: "" });
        }}
        refused={draft === applied ? refusedDiagnostics : []}
      />
      <GraphLegend />
      {!arrangeable && (
        <Text size="xs" c="dimmed">
          {t("graph.arrange.focused")}
        </Text>
      )}

      {focusAsset.isError && (
        <Alert color="red" variant="light" title={t("graph.focus.loadFailed")}>
          {loadErrorMessage(focusAsset.error, t)}
        </Alert>
      )}
      {graph.isError && refused && (
        <Alert color="red" variant="light" title={t("graph.query.refusedTitle")}>
          {t("graph.query.refused")}
        </Alert>
      )}
      {graph.isError && !refused && (
        <Alert color="red" variant="light" title={t("graph.loadFailed")}>
          {loadErrorMessage(graph.error, t)}
        </Alert>
      )}
      {data?.truncated && (
        <Alert color="orange" variant="light" title={t("graph.truncatedTitle")}>
          {t("graph.truncated", {
            shown: data.nodes.length.toLocaleString(i18n.language),
            total: data.total.toLocaleString(i18n.language),
          })}
        </Alert>
      )}

      {graph.isLoading || (focusId !== undefined && focusAsset.isLoading) ? (
        <LoadingBlock />
      ) : data && data.nodes.length === 0 ? (
        <EmptyState icon={IconTopologyStar3} label={t("graph.empty")} />
      ) : data && !graph.isError ? (
        // The previous graph stays up while the next one loads: it is dimmed and announced as busy.
        <Box pos="relative" aria-busy={graph.isPlaceholderData} style={{ opacity: graph.isPlaceholderData ? 0.5 : 1 }}>
          {graph.isPlaceholderData && (
            <Box pos="absolute" top={8} left={0} right={0} style={{ zIndex: 5, pointerEvents: "none" }}>
              <LoadingBlock py={0} size="xs" />
            </Box>
          )}
          <GraphCanvas
            graph={data}
            picture={JSON.stringify(params)}
            stale={graph.isPlaceholderData}
            arrangeable={arrangeable}
            arrangement={arrangement}
            focusId={focusId}
            selectedId={selectedId}
            onSelect={setSelectedId}
            onFocus={focusOn}
            canShowTopLevel={focusId !== undefined || level !== "SCHEMA"}
            onShowTopLevel={() => {
              if (focusId !== undefined) clearFocus();
              else set({ level: "SCHEMA" });
            }}
            suggestedLines={showSuggested ? suggestedLines : undefined}
            onOpenSuggested={openSuggested}
          />
          {showSuggested && (
            <GraphSuggestedOverlay
              status={suggested.isError ? "failed" : suggested.isLoading ? "loading" : null}
              truncated={suggested.data?.truncated === true}
              onRetry={() => void suggested.refetch()}
            />
          )}
        </Box>
      ) : null}
      {showSuggested && data && suggestedLines && !graph.isPlaceholderData && <GraphSuggestedLinks graph={data} lines={suggestedLines} />}
    </Stack>
  );
}
