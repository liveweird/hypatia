import { useState } from "react";
import { Alert, Badge, Box, CloseButton, Group, MultiSelect, SegmentedControl, Select, Stack, Switch, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconTopologyStar3 } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { useSearchParams } from "react-router-dom";
import { getAsset, LINK_KINDS, type AssetKind, type LinkKind } from "../api/assets";
import { getGraph, type GraphLevel, type GraphNode, type GraphParams } from "../api/graph";
import AssetFilterPanel from "../components/AssetFilterPanel";
import EmptyState from "../components/EmptyState";
import GraphCanvas from "../components/GraphCanvas";
import GraphLegend from "../components/GraphLegend";
import GraphQueryBar from "../components/GraphQueryBar";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import { useAssetFilters } from "../hooks/useAssetFilters";
import { isBoolean, isOneOf, isStringArray, useStoredState } from "../hooks/useStoredState";
import { queryProblemDiagnostics } from "../utils/queryProblem";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "graph";
const LEVELS: ReadonlyArray<GraphLevel> = ["SCHEMA", "TABLE", "COLUMN"];
const LEVEL_LABEL: Record<GraphLevel, ParseKeys> = {
  SCHEMA: "graph.level.SCHEMA",
  TABLE: "graph.level.TABLE",
  COLUMN: "graph.level.COLUMN",
};
/** The contract's neighbourhood depth range. */
const DEPTHS = [1, 2, 3, 4, 5];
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

const isLevel = isOneOf(LEVELS);
const isLinkKinds = (value: unknown): value is LinkKind[] =>
  isStringArray(value) && value.every((kind) => (LINK_KINDS as readonly string[]).includes(kind));
const isDepth = (value: unknown): value is number => typeof value === "number" && DEPTHS.includes(value);

function parseFocusId(raw: string | null): number | undefined {
  const parsed = raw === null ? NaN : Number(raw);
  return Number.isInteger(parsed) && parsed > 0 ? parsed : undefined;
}

export default function Graph() {
  const { t, i18n } = useTranslation();
  const [searchParams, setSearchParams] = useSearchParams();
  const focusId = parseFocusId(searchParams.get("focusId"));
  const applied = searchParams.get("query") ?? "";
  const filterState = useAssetFilters(SETTINGS_KEY);
  const [storedLevel, setStoredLevel] = useStoredState<GraphLevel>(`${SETTINGS_KEY}.level`, "TABLE", isLevel);
  const [depth, setDepth] = useStoredState(`${SETTINGS_KEY}.depth`, 1, isDepth);
  const [linkKinds, setLinkKinds] = useStoredState<LinkKind[]>(`${SETTINGS_KEY}.linkKinds`, [], isLinkKinds);
  const [linkedOnly, setLinkedOnly] = useStoredState(`${SETTINGS_KEY}.linkedOnly`, false, isBoolean);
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
    ...(focusId === undefined ? filterState.filters : {}),
    level: level ?? "TABLE",
    focusId,
    depth: focusId === undefined ? undefined : depth,
    linkKind: linkKinds.length > 0 ? linkKinds : undefined,
    linkedOnly: linkedOnly || undefined,
    query: applied || undefined,
  };
  const graph = useQuery({
    queryKey: ["graph", params],
    queryFn: () => getGraph(params),
    enabled: ready,
    placeholderData: keepPreviousData,
  });

  function updateParam(name: "focusId" | "query", value: string | null) {
    setSearchParams(
      (previous) => {
        const next = new URLSearchParams(previous);
        if (value === null || value === "") next.delete(name);
        else next.set(name, value);
        return next;
      },
      { replace: true },
    );
  }
  const focusOn = (node: GraphNode) => {
    if (node.kind !== "DATABASE") setStoredLevel(node.kind);
    updateParam("focusId", String(node.id));
    setSelectedId(null);
  };
  const clearFocus = () => {
    updateParam("focusId", null);
    setSelectedId(null);
  };

  const refusedDiagnostics = queryProblemDiagnostics(graph.error);
  const refused = refusedDiagnostics.length > 0;
  const data = graph.data;
  const extraActive = (linkKinds.length > 0 ? 1 : 0) + (linkedOnly ? 1 : 0);

  return (
    <Stack gap="sm">
      <PageHeader title={t("graph.title")} description={t("graph.description")} />
      <Group gap="sm" align="center">
        <SegmentedControl
          size="xs"
          aria-label={t("graph.level.label")}
          value={level ?? storedLevel}
          onChange={(value) => setStoredLevel(LEVELS.find((l) => l === value) ?? "TABLE")}
          data={LEVELS.map((l) => ({
            value: l,
            label: t(LEVEL_LABEL[l]),
            disabled: !allowedLevels.includes(l),
          }))}
        />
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
              onChange={(value) => setDepth(DEPTHS.find((d) => String(d) === value) ?? 1)}
              allowDeselect={false}
              w={140}
            />
          </>
        )}
      </Group>
      <AssetFilterPanel
        state={filterState}
        storageKey={SETTINGS_KEY}
        extraActive={extraActive}
        onClearExtra={() => {
          setLinkKinds([]);
          setLinkedOnly(false);
        }}
      >
        <MultiSelect
          label={t("graph.linkKinds")}
          placeholder={linkKinds.length === 0 ? t("graph.allLinkKinds") : undefined}
          data={LINK_KINDS.map((kind) => ({ value: kind, label: t(`catalog.link.${kind}`) }))}
          value={linkKinds}
          onChange={(values) => setLinkKinds(LINK_KINDS.filter((kind) => values.includes(kind)))}
          clearable
          miw={200}
        />
        <Switch
          label={t("graph.onlyLinked")}
          checked={linkedOnly}
          onChange={(event) => setLinkedOnly(event.currentTarget.checked)}
        />
        {focusId !== undefined && (
          <Text size="xs" c="dimmed">
            {t("graph.filtersIgnored")}
          </Text>
        )}
      </AssetFilterPanel>
      <GraphQueryBar
        draft={draft}
        onChange={setDraft}
        applied={applied}
        onRun={() => updateParam("query", draft.trim())}
        onClear={() => {
          setDraft("");
          updateParam("query", null);
        }}
        refused={draft === applied ? refusedDiagnostics : []}
      />
      <GraphLegend />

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
            focusId={focusId}
            selectedId={selectedId}
            onSelect={setSelectedId}
            onFocus={focusOn}
            canShowTopLevel={focusId !== undefined || level !== "SCHEMA"}
            onShowTopLevel={() => {
              if (focusId !== undefined) clearFocus();
              else setStoredLevel("SCHEMA");
            }}
          />
        </Box>
      ) : null}
    </Stack>
  );
}
