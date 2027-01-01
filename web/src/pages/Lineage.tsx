import { useEffect, useMemo, useRef, useState, type ReactNode, type RefObject } from "react";
import { ActionIcon, Alert, Badge, Box, Button, CloseButton, Flex, Group, Paper, SegmentedControl, Select, Stack, Text } from "@mantine/core";
import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { IconArrowsSplit2, IconMinus, IconPlus } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { ApiError } from "../api/http";
import { getLineage, type LineageParams } from "../api/lineage";
import EmptyState from "../components/EmptyState";
import FilterPanel from "../components/FilterPanel";
import LineageCanvas, { type LineageAnchor } from "../components/LineageCanvas";
import LineageChecks from "../components/LineageChecks";
import LineageColouring from "../components/LineageColouring";
import LineageEndpoints from "../components/LineageEndpoints";
import LineageFlowList from "../components/LineageFlowList";
import LineagePanel from "../components/LineagePanel";
import LineagePaths from "../components/LineagePaths";
import LoadingBlock from "../components/LoadingBlock";
import PageHeader from "../components/PageHeader";
import ReasonTooltip from "../components/ReasonTooltip";
import { useAskedWithFilter } from "../hooks/useAskedWithFilter";
import { useDecisionFailure, type DecisionFailures } from "../hooks/useDecisionFailure";
import { useDatabaseSchemaOptions, useDropGoneChoice } from "../hooks/useDatabaseSchemaOptions";
import { focusIsLost, useFocusAfterRemoval } from "../hooks/useFocusAfterRemoval";
import { useReturnFocus } from "../hooks/useReturnFocus";
import { useViewFilters } from "../hooks/useViewFilters";
import { LINEAGE_FIELDS, normalizeLineage } from "../utils/filterFields";
import type { LineageActions } from "../utils/lineageActions";
import { colouringOf } from "../utils/lineageColours";
import { LINEAGE_MAX_DEPTH } from "../utils/limits";
import {
  columnLabel,
  columnPath,
  hiddenAt,
  holdsSelection,
  LINEAGE_DETAIL_TABLES,
  LINEAGE_ROWS,
  openedCount,
  openingOf,
  sideHasMore,
  tableLabels,
  toLineageModel,
  withToggled,
  type ColumnPath,
  type LineageModel,
  type LineageSelection,
  type LineageSide,
  type LineageView,
  type Opened,
} from "../utils/lineageGraph";
import { loadErrorMessage } from "../utils/saveError";

const SETTINGS_KEY = "lineage";

/** The two views of the screen, with what each is called. */
const VIEWS = [
  ["picture", "lineage.view.picture"],
  ["paths", "lineage.view.paths"],
] as const;

const STEP_KEYS: Record<LineageSide, { label: ParseKeys; fewer: ParseKeys; more: ParseKeys; done: ParseKeys }> = {
  upstream: {
    label: "lineage.steps.upstream",
    fewer: "lineage.steps.upstreamFewer",
    more: "lineage.steps.upstreamMore",
    done: "lineage.steps.upstreamDone",
  },
  downstream: {
    label: "lineage.steps.downstream",
    fewer: "lineage.steps.downstreamFewer",
    more: "lineage.steps.downstreamMore",
    done: "lineage.steps.downstreamDone",
  },
};

/** One side's number of steps with a button to take one less and one more; an off button says why. */
function Steps({
  side,
  steps,
  done,
  onChange,
}: {
  side: LineageSide;
  steps: number;
  /** Nothing further is to be had on this side. */
  done: boolean;
  onChange: (steps: number) => void;
}) {
  const { t } = useTranslation();
  const keys = STEP_KEYS[side];
  const label = t(keys.label);
  const fewer = steps <= 0 ? t("lineage.steps.min") : null;
  let more: string | null = null;
  if (steps >= LINEAGE_MAX_DEPTH) more = t("lineage.steps.max", { max: LINEAGE_MAX_DEPTH });
  else if (done) more = t(keys.done);
  return (
    <Group gap={6} wrap="nowrap" role="group" aria-label={label}>
      <Text size="xs">{label}</Text>
      <ReasonTooltip reason={fewer}>
        {(off) => (
          <ActionIcon
            variant="default"
            size="sm"
            aria-label={t(keys.fewer)}
            onClick={fewer === null ? () => onChange(steps - 1) : undefined}
            {...off}
          >
            <IconMinus size={14} />
          </ActionIcon>
        )}
      </ReasonTooltip>
      <Text size="sm" fw={600} miw={18} ta="center">
        {steps}
      </Text>
      <ReasonTooltip reason={more}>
        {(off) => (
          <ActionIcon
            variant="default"
            size="sm"
            aria-label={t(keys.more)}
            onClick={more === null ? () => onChange(steps + 1) : undefined}
            {...off}
          >
            <IconPlus size={14} />
          </ActionIcon>
        )}
      </ReasonTooltip>
    </Group>
  );
}

const SIDES = ["upstream", "downstream"] as const;
const PATH_STEP_KEYS: Record<LineageSide, ParseKeys> = { upstream: "lineage.path.stepUp", downstream: "lineage.path.stepDown" };
const PATH_OPEN_KEYS = { upstream: "lineage.path.openUp", downstream: "lineage.path.openDown" } as const;

/**
 * The ways to follow a path that leaves the picture, side by side: what the table where it leaves has hidden on that side; else one
 * more step of the focus where that brings something, else a focus on the nearest of the path's tables that has more. While the
 * picture of before is still drawn, a table just opened (`asked`) offers nothing: what it says of that side is being asked for.
 */
function pathOffers(
  model: LineageModel,
  path: ColumnPath,
  steps: Record<LineageSide, number>,
  opened: Opened,
  asked: Opened | null,
) {
  const { focusId } = model.lineage;
  const opening: { side: LineageSide; tableId: number }[] = [];
  const stepping: LineageSide[] = [];
  const focusing = new Set<number>();
  for (const side of SIDES) {
    const up = side === "upstream";
    if ((up ? path.beyondUp : path.beyondDown) === 0) continue;
    const tableId = up ? path.beyondUpTable : path.beyondDownTable;
    if (tableId !== null && asked?.[side].includes(tableId)) continue;
    if (tableId !== null && openingOf(model, opened, tableId, side, hiddenAt(model, tableId)[side])?.state === "show") {
      opening.push({ side, tableId });
      continue;
    }
    if (focusId !== null && steps[side] < LINEAGE_MAX_DEPTH && sideHasMore(model, side)) {
      stepping.push(side);
      continue;
    }
    if (tableId !== null && tableId !== focusId) focusing.add(tableId);
  }
  return { opening, stepping, focusing: [...focusing] };
}

/** What can be done about each side of the chosen table. */
function openingsOf(model: LineageModel, opened: Opened, tableId: number | null) {
  if (tableId === null) return { upstream: null, downstream: null };
  const hidden = hiddenAt(model, tableId);
  return {
    upstream: openingOf(model, opened, tableId, "upstream", hidden.upstream),
    downstream: openingOf(model, opened, tableId, "downstream", hidden.downstream),
  };
}

/** What is said, and offered, while a column's path is lit. The sentence is a live region that is always there. */
function PathStatus({
  model,
  labels,
  path,
  steps,
  opened,
  asked,
  onSteps,
  onToggleSide,
  onFocusTable,
  onClear,
}: {
  model: LineageModel | null;
  labels: ReadonlyMap<number, string>;
  path: ColumnPath | null;
  steps: Record<LineageSide, number>;
  opened: Opened;
  /** The lists of the address while the picture of before is still drawn; null otherwise. */
  asked: Opened | null;
  onSteps: (side: LineageSide, steps: number) => void;
  onToggleSide: (tableId: number, side: LineageSide) => void;
  onFocusTable: (tableId: number) => void;
  onClear: () => void;
}) {
  const { t } = useTranslation();
  const offers = model && path ? pathOffers(model, path, steps, opened, asked) : null;
  return (
    <Stack gap={4}>
      <Box role="status">
        {model && path && (
          <>
            <Text size="sm">
              {t("lineage.path.lit", { name: columnLabel(model, path.columnId, labels), up: path.up, down: path.down })}
            </Text>
            {path.beyondUp > 0 && <Text size="sm">{t("lineage.path.beyondUp", { count: path.beyondUp })}</Text>}
            {path.beyondDown > 0 && <Text size="sm">{t("lineage.path.beyondDown", { count: path.beyondDown })}</Text>}
          </>
        )}
      </Box>
      {offers && (
        <Group gap="xs">
          {offers.opening.map(({ side, tableId }) => (
            <Button key={`${side}-${tableId}`} size="compact-xs" variant="default" onClick={() => onToggleSide(tableId, side)}>
              {t(PATH_OPEN_KEYS[side], { name: labels.get(tableId) })}
            </Button>
          ))}
          {offers.stepping.map((side) => (
            <Button key={side} size="compact-xs" variant="default" onClick={() => onSteps(side, steps[side] + 1)}>
              {t(PATH_STEP_KEYS[side])}
            </Button>
          ))}
          {offers.focusing.map((tableId) => (
            <Button key={tableId} size="compact-xs" variant="default" onClick={() => onFocusTable(tableId)}>
              {t("lineage.path.focusTable", { name: labels.get(tableId) })}
            </Button>
          ))}
          <Button key="clear" size="compact-xs" variant="default" onClick={onClear}>
            {t("lineage.path.clear")}
          </Button>
        </Group>
      )}
    </Stack>
  );
}

/** A decision that did not go through, where its panel is not there to say so. */
function UnshownFailure({
  failures,
  shownInPanel,
  onDismiss,
}: {
  failures: DecisionFailures;
  shownInPanel: boolean;
  onDismiss: () => void;
}) {
  const { t } = useTranslation();
  const { failure } = failures;
  if (!failure || shownInPanel) return null;
  return (
    <Alert
      color="red"
      variant="light"
      title={t("lineage.checks.failureTitle", { to: failure.to })}
      withCloseButton
      closeButtonLabel={t("common.link.dismiss")}
      onClose={onDismiss}
    >
      {failure.message}
    </Alert>
  );
}

/** What is wrong with the answer, or left out of it. */
function LineageAlerts({
  model,
  error,
  focused,
  opened,
  onClearFocus,
  onRetry,
}: {
  model: LineageModel | null;
  error: Error | null;
  focused: boolean;
  /** How many tables of the picture were opened one by one. */
  opened: number;
  onClearFocus: () => void;
  onRetry: () => void;
}) {
  const { t, i18n } = useTranslation();
  const status = error instanceof ApiError ? error.status : undefined;
  const busy = status === 429;
  const focusError = focused && (status === 404 || status === 400);
  const data = model?.lineage;
  // Under a focus the database filter does not apply and a table is in focus already: what helps there is fewer steps.
  const under = data !== undefined && data.focusId !== null;
  const count = (value: number) => value.toLocaleString(i18n.language);
  // What was opened one by one makes the picture larger too.
  const helps = (advice: string) => (under && opened > 0 ? `${advice} ${t("lineage.more.alsoHide")}` : advice);
  return (
    <>
      {busy && (
        <Alert color="orange" variant="light" title={t("lineage.loadFailed")}>
          <Stack gap="xs" align="flex-start">
            <Text size="sm">{t("lineage.busy")}</Text>
            <Button size="xs" variant="default" onClick={onRetry}>
              {t("lineage.paths.retry")}
            </Button>
          </Stack>
        </Alert>
      )}
      {error && !busy && (
        <Alert color="red" variant="light" title={t(focusError && status === 404 ? "lineage.focus.goneTitle" : "lineage.loadFailed")}>
          {focusError ? (
            <Stack gap="xs" align="flex-start">
              <Text size="sm">{t(status === 404 ? "lineage.focus.gone" : "lineage.focus.notTable")}</Text>
              <Button size="xs" variant="default" onClick={onClearFocus}>
                {t("graph.focus.clear")}
              </Button>
            </Stack>
          ) : (
            loadErrorMessage(error, t)
          )}
        </Alert>
      )}
      {data?.truncated && (
        <Alert color="orange" variant="light" title={t("lineage.truncatedTitle")}>
          {helps(
            data.total > data.tables.length
              ? t(under ? "lineage.truncatedFocus" : "lineage.truncated", { shown: count(data.tables.length), total: count(data.total) })
              : t(under ? "lineage.flowsTruncatedFocus" : "lineage.flowsTruncated"),
          )}
        </Alert>
      )}
      {data?.linksTruncated && (
        <Alert color="orange" variant="light" title={t("lineage.truncatedTitle")}>
          {helps(t(under ? "lineage.linksTruncatedFocus" : "lineage.linksTruncated"))}
        </Alert>
      )}
      {model && !model.detail && (
        <Alert color="gray" variant="light">
          {helps(t(under ? "lineage.collapsedFocus" : "lineage.collapsed", { max: LINEAGE_DETAIL_TABLES }))}
        </Alert>
      )}
    </>
  );
}

/** The side list, the canvas and the list of flows, or what stands in their place when there is nothing to draw. */
function LineageBody({
  model,
  question,
  labels,
  narrowed,
  stale,
  view,
  opened,
  anchor,
  actions,
  panel,
  onSelect,
  onFocus,
}: {
  model: LineageModel;
  /** What the answer on screen was asked with (`useAnsweredQuestion`). */
  question: object;
  labels: ReadonlyMap<number, string>;
  /** The answer on screen was asked for one database. */
  narrowed: boolean;
  /** The picture is that of the previous question. */
  stale: boolean;
  view: LineageView;
  opened: Opened;
  anchor: LineageAnchor | null;
  actions: LineageActions;
  panel: (floating: boolean) => ReactNode;
  onSelect: (selection: LineageSelection | null) => void;
  onFocus: (tableId: number) => void;
}) {
  const { t } = useTranslation();
  const data = model.lineage;
  // What is said about an empty answer is about the answer on screen, which is the previous one while the next is loading.
  const focusTable = data.focusId === null ? undefined : model.tables.get(data.focusId);
  const empty = (label: string, hint: string) => (
    <Box aria-busy={stale} style={{ opacity: stale ? 0.5 : 1 }}>
      <EmptyState icon={IconArrowsSplit2} label={label} hint={hint} />
    </Box>
  );
  if (focusTable && focusTable.derivedFrom === 0 && focusTable.feeds === 0 && data.flows.length === 0) {
    return empty(t("lineage.empty.table", { name: labels.get(focusTable.id) }), t("lineage.empty.tableHint"));
  }
  if (data.tables.length === 0) {
    return empty(
      t(narrowed ? "lineage.empty.database" : "lineage.empty.catalog"),
      t(narrowed ? "lineage.empty.databaseHint" : "lineage.empty.catalogHint"),
    );
  }
  return (
    <Stack gap="sm">
      <Flex direction={{ base: "column", md: "row" }} gap="sm" align="stretch">
        <Paper
          withBorder
          radius="md"
          p="sm"
          w={{ base: "100%", md: 280 }}
          mah={{ base: 240, md: "max(420px, 65vh)" }}
          style={{ overflowY: "auto", flexShrink: 0 }}
        >
          <LineageEndpoints model={model} onFocus={onFocus} />
        </Paper>
        {/* The previous picture stays up while the next one loads: it is dimmed and announced as busy. */}
        <Box pos="relative" aria-busy={stale} style={{ flex: 1, minWidth: 0, opacity: stale ? 0.5 : 1 }}>
          {stale && (
            <Box pos="absolute" top={8} left={0} right={0} style={{ zIndex: 5, pointerEvents: "none" }}>
              <LoadingBlock py={0} size="xs" />
            </Box>
          )}
          <LineageCanvas
            model={model}
            question={question}
            view={view}
            opened={opened}
            anchor={anchor}
            onSelect={onSelect}
            actions={actions}
            panel={panel}
          />
        </Box>
      </Flex>
      <LineageFlowList model={model} labels={labels} onSelect={(flow) => onSelect({ kind: "flow", flow })} />
      {view.colouring.marks?.classification && (
        <LineageChecks
          model={model}
          labels={labels}
          marks={view.colouring.marks}
          name={view.colouring.marks.classification.name}
          onSelect={onSelect}
        />
      )}
    </Stack>
  );
}

/**
 * Which tables show all of their columns. A picked column behind a "more" row (one an address brought, one picked in a panel, one a
 * new answer pushed there) opens its table: derived while rendering, at the moment it comes to be behind, so that "Show fewer"
 * stays as it was chosen. A column that is on screen changes no height, and a table that is open already no layout.
 */
function useExpandedRows(model: LineageModel | null, columnId: number | null) {
  const [expanded, setExpanded] = useState<ReadonlySet<number>>(() => new Set<number>());
  const [seen, setSeen] = useState<{ columnId: number | null; behind: boolean }>({ columnId: null, behind: false });
  if (model) {
    const found = columnId === null ? undefined : model.columns.get(columnId);
    const columns = found ? (model.tables.get(found.tableId)?.columns ?? []) : [];
    const behind = model.detail && columns.findIndex((column) => column.id === columnId) >= LINEAGE_ROWS;
    if (seen.columnId !== columnId || seen.behind !== behind) {
      setSeen({ columnId, behind });
      if (behind && found) {
        setExpanded((current) => (current.has(found.tableId) ? current : new Set(current).add(found.tableId)));
      }
    }
  }
  const toggleRows = (tableId: number) =>
    setExpanded((current) => {
      const next = new Set(current);
      if (!next.delete(tableId)) next.add(tableId);
      return next;
    });
  return { expanded, toggleRows };
}

/**
 * The panel's selection. It goes when the answer no longer holds it. The panel hands the focus back to the control used last: the
 * one that had it when something was chosen from outside the panel. It goes with the picture too, when the list of paths is
 * shown instead: a panel that came back with the picture would take the focus from where the person is.
 */
function useLineageSelection(model: LineageModel | null, listed: boolean, leave: DecisionFailures["leave"]) {
  const [selection, setSelection] = useState<LineageSelection | null>(null);
  const opener = useReturnFocus();
  const main = () => document.getElementById("main-content");
  const [vanished, setVanished] = useState(0);
  if (selection && listed) setSelection(null);
  if (selection && model && !holdsSelection(model, selection)) {
    setSelection(null);
    setVanished(vanished + 1);
  }
  useEffect(() => {
    // The panel left on its own, maybe with the focus in it.
    if (vanished > 0 && focusIsLost()) opener.restore(main);
    // The opener is a new object at every render; what decides is that a selection vanished.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [vanished]);
  const select = (next: LineageSelection | null) => {
    // A press on the canvas leaves the focus on the body: the control used before stays the one to return to.
    if (next !== null && !focusIsLost() && !document.activeElement?.closest("[data-lineage-panel]")) opener.remember();
    leave(selection, next);
    setSelection(next);
  };
  const close = () => {
    leave(selection, null);
    setSelection(null);
    opener.restore(main);
  };
  /** For a change of the question, after which what was chosen is no longer what is looked at. */
  const forget = () => setSelection(null);
  return { selection, select, close, forget };
}

/**
 * The question the answer on screen was asked with, one object for as long as its parameters say the same: a newer answer to it is
 * the same picture asked for again. While the picture of before is still drawn it is that one's.
 */
function useAnsweredQuestion(params: LineageParams, answered: boolean): object {
  const asked = JSON.stringify(params);
  const [key, setKey] = useState(asked);
  if (answered && key !== asked) setKey(asked);
  return useMemo(() => ({ key }), [key]);
}

const union = (a: readonly number[], b: readonly number[]) => [...new Set([...a, ...b])];

/**
 * The tables opened one by one. `opened`: the lists of the address. `marked`: what the marks of the picture say. While the picture
 * of before is still drawn that is both its own lists and the new ones: a table just opened shows its minus at once, and one just
 * hidden keeps it until the answer says how much is hidden, so that no button goes away under the person's hands meanwhile.
 * `answeredWith`: the lists of the answer on screen. `otherFocus`: the picture still drawn is around another focus, so a press on
 * it says nothing about this one.
 */
function useOpenedTables(focusId: number | undefined, upstream: number[], downstream: number[], answered: boolean) {
  const opened = useMemo<Opened>(() => ({ upstream, downstream }), [upstream, downstream]);
  // What the answer on screen was asked with.
  const [drawn, setDrawn] = useState({ focusId, opened });
  if (answered && (drawn.focusId !== focusId || drawn.opened !== opened)) setDrawn({ focusId, opened });
  const marked = useMemo<Opened>(
    () =>
      answered
        ? opened
        : { upstream: union(drawn.opened.upstream, opened.upstream), downstream: union(drawn.opened.downstream, opened.downstream) },
    [answered, opened, drawn],
  );
  return { opened, marked, answeredWith: drawn.opened, otherFocus: !answered && drawn.focusId !== focusId };
}

/**
 * An answer that fails takes the picture away, with the panel and with whatever in them had the keyboard: it goes to the controls
 * above, where the chip is that leads back. A page that never had a picture is left as it is.
 */
function useFocusOnFailure(failed: boolean, drawn: boolean, anchor: RefObject<HTMLElement | null>) {
  const pictured = useRef(false);
  useEffect(() => {
    if (failed && pictured.current && focusIsLost()) anchor.current?.focus();
    pictured.current ||= drawn && !failed;
  }, [failed, drawn, anchor]);
}

/**
 * A link that opens the other view ("Show in the picture", "Where the data ends up") goes with the view it stood in: the
 * keyboard goes above the view that opened. The view switch stays, and keeps the keyboard it has.
 */
function useFocusOnViewChange(view: string, anchor: RefObject<HTMLElement | null>) {
  const shown = useRef(view);
  useEffect(() => {
    if (shown.current === view) return;
    shown.current = view;
    if (focusIsLost()) anchor.current?.focus();
  }, [view, anchor]);
}

export default function Lineage() {
  const { t } = useTranslation();
  // The database is the filter; the focus, the steps, the opened tables and the picked column are the view's own state, all in the address.
  const filterState = useViewFilters(SETTINGS_KEY, LINEAGE_FIELDS, normalizeLineage);
  const { applied: view, set, drop } = filterState;
  const { databaseId, columnId, upstream, downstream, upstreamOfId, downstreamOfId, level, fromId, toId, toCheckOnly } = view;
  const listed = view.view === "paths";
  const focusId = view.focusId ?? undefined;
  const params: LineageParams =
    focusId === undefined
      ? { databaseId: databaseId ?? undefined }
      : {
          focusId,
          upstream,
          downstream,
          // Only where there is something, so that a picture with nothing opened is asked for as it always was.
          ...(upstreamOfId.length > 0 ? { upstreamOfId } : {}),
          ...(downstreamOfId.length > 0 ? { downstreamOfId } : {}),
        };
  const lineage = useQuery({
    // Under `graph`, so that imports, link changes and decisions refresh it.
    queryKey: ["graph", "lineage", params],
    queryFn: () => getLineage(params),
    placeholderData: keepPreviousData,
    enabled: !listed,
  });
  const data = lineage.data;
  const stale = lineage.isPlaceholderData;
  const answered = data !== undefined && !stale;
  const question = useAnsweredQuestion(params, answered);
  const { opened, marked, answeredWith, otherFocus } = useOpenedTables(focusId, upstreamOfId, downstreamOfId, answered);
  const model = useMemo(() => (data ? toLineageModel(data) : null), [data]);
  const labels = useMemo(() => (model ? tableLabels(model) : new Map<number, string>()), [model]);
  const path = useMemo(() => (model && columnId !== null ? columnPath(model, columnId) : null), [model, columnId]);
  // What the legend describes: the answer on screen, and none where it is not shown.
  const shown = lineage.isError ? null : model;
  const { colorBy, colorClassification } = view;
  const colouring = useMemo(() => colouringOf(shown, colorBy, colorClassification), [shown, colorBy, colorClassification]);

  const { databases } = useDatabaseSchemaOptions(databaseId);
  // A database that the catalog no longer has, remembered or from an address, is no filter: nobody could see or undo it.
  useDropGoneChoice(databaseId, null, () => drop({ databaseId: null }));

  const narrowed = useAskedWithFilter(params.databaseId !== undefined, stale);
  const { expanded, toggleRows } = useExpandedRows(model, columnId);
  const failures = useDecisionFailure(colouring.marks?.classification?.id ?? null);
  const { selection, select, close, forget } = useLineageSelection(model, listed, failures.leave);
  const controls = useRef<HTMLDivElement>(null);
  const keep = useFocusAfterRemoval(controls);
  // The table the view is held by, when the answer to a press on its side arrives.
  const [anchor, setAnchor] = useState<LineageAnchor | null>(null);
  useFocusOnViewChange(view.view, controls);
  useFocusOnFailure(lineage.isError, data !== undefined, controls);
  const pickColumn = (id: number) => set({ columnId: id === columnId ? null : id });
  // Another focus, or none, is another question: what was opened one by one around the old one goes with it.
  const refocus = (tableId: number | null, patch: { columnId?: null } = {}) => {
    setAnchor(null);
    set({ focusId: tableId, upstreamOfId: [], downstreamOfId: [], ...patch });
  };
  // The picked column goes too; the button of the path's own line keeps it.
  const focusOn = (tableId: number) => {
    refocus(tableId, { columnId: null });
    forget();
  };
  const clearFocus = () => {
    keep();
    refocus(null);
    forget();
  };
  const clearPath = () => {
    keep();
    set({ columnId: null });
  };
  const setSteps = (side: LineageSide, steps: number) => {
    setAnchor(null);
    set({ [side]: steps });
  };
  const toggleSide = (tableId: number, side: LineageSide) => {
    if (!model || otherFocus) return;
    const state = openingOf(model, opened, tableId, side, hiddenAt(model, tableId)[side])?.state;
    if (state !== "show" && state !== "hide") return;
    const next = withToggled(opened, model, tableId, side);
    // A press taken back before its answer came brings no new picture: what a later one brings is looked at whole.
    setAnchor(JSON.stringify(next) === JSON.stringify(answeredWith) ? null : { tableId });
    set({ upstreamOfId: next.upstream, downstreamOfId: next.downstream });
  };
  // A failed answer leaves no picture to count on: the chip stays for all the lists name, as the way back.
  let openedTables = 0;
  if (lineage.isError) openedTables = openedCount(opened);
  else if (model) openedTables = openedCount(opened, model);
  const hideOpened = () => {
    keep();
    setAnchor(null);
    set({ upstreamOfId: [], downstreamOfId: [] });
  };

  const focusTableId = data && !stale ? (data.focusId ?? undefined) : focusId;
  const focusTable = focusTableId === undefined ? undefined : model?.tables.get(focusTableId);
  const focusName = focusTable ? labels.get(focusTable.id) : focusId;
  const done = (side: LineageSide) => model !== null && !stale && !sideHasMore(model, side);
  const canStep = {
    upstream: upstream < LINEAGE_MAX_DEPTH && !done("upstream"),
    downstream: downstream < LINEAGE_MAX_DEPTH && !done("downstream"),
  };

  // The database does not narrow what is asked about one table: the focus of the picture, an end of a path.
  let ignored: ParseKeys | null = null;
  if (listed) ignored = fromId !== null || toId !== null ? "lineage.paths.filtersIgnored" : null;
  else if (focusId !== undefined) ignored = "lineage.filtersIgnored";

  let content: ReactNode = null;
  if (lineage.isLoading) content = <LoadingBlock />;
  else if (model && !lineage.isError) {
    const tableSelected = selection?.kind === "table" ? selection.tableId : null;
    content = (
      <LineageBody
        model={model}
        question={question}
        labels={labels}
        narrowed={narrowed}
        stale={stale}
        onFocus={(tableId) => {
          // The entry may not be in the lists of the answer that follows.
          keep();
          focusOn(tableId);
        }}
        onSelect={select}
        view={{ expanded, path, selection, colouring }}
        opened={marked}
        anchor={anchor}
        actions={{
          onSelectTable: (tableId) => select({ kind: "table", tableId }),
          onPickColumn: pickColumn,
          onToggleRows: toggleRows,
          onToggleSide: toggleSide,
        }}
        panel={(floating) =>
          selection && (
            <LineagePanel
              model={model}
              labels={labels}
              selection={selection}
              floating={floating}
              marks={colouring.marks}
              failures={failures}
              onSelect={select}
              onClose={close}
              actions={{
                pickedColumn: columnId,
                expanded: tableSelected !== null && expanded.has(tableSelected),
                onPickColumn: pickColumn,
                onToggleRows: () => tableSelected !== null && toggleRows(tableSelected),
                // The button that was pressed goes with the panel, so the focus is handed back as on closing.
                onFocus: () => {
                  if (tableSelected === null) return;
                  close();
                  refocus(tableSelected, { columnId: null });
                },
                opening: openingsOf(model, marked, tableSelected),
                canStep,
                onToggleSide: (side) => tableSelected !== null && toggleSide(tableSelected, side),
              }}
            />
          )
        }
      />
    );
  }

  return (
    <Stack gap="sm">
      <PageHeader title={t("lineage.title")} description={t("lineage.description")} />
      <Group>
        <SegmentedControl
          size="xs"
          aria-label={t("lineage.view.label")}
          value={view.view}
          onChange={(value) => set({ view: value === "paths" ? "paths" : "picture" })}
          data={VIEWS.map(([value, label]) => ({ value, label: t(label) }))}
        />
      </Group>
      <FilterPanel
        activeFilterCount={filterState.activeCount}
        storageKey={SETTINGS_KEY}
        link={filterState.link}
        saved={{ view: "LINEAGE", filters: filterState.saved }}
      >
        <Select
          label={t("catalog.kind.DATABASE")}
          placeholder={t("common.state.any")}
          data={(databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }))}
          value={databaseId === null ? null : String(databaseId)}
          onChange={(value) => set({ databaseId: value === null ? null : Number(value) })}
          searchable
          clearable
        />
        {ignored && (
          <Text size="xs" c="dimmed">
            {t(ignored)}
          </Text>
        )}
      </FilterPanel>
      <UnshownFailure
        failures={failures}
        // A panel of that pair says it itself.
        shownInPanel={!listed && !lineage.isError && selection?.kind === "pair" && failures.inPanelOf(selection.pair) !== null}
        onDismiss={() => {
          keep();
          failures.clear();
        }}
      />
      {listed ? (
        <LineagePaths
          databaseId={databaseId}
          level={level}
          fromId={fromId}
          toId={toId}
          toCheckOnly={toCheckOnly}
          controls={controls}
          onChange={set}
        />
      ) : (
        <>
          {/* Takes the keyboard when a button near it has taken itself away. */}
          <Group gap="md" align="center" ref={controls} tabIndex={-1}>
            {focusId !== undefined && (
              <>
                <Badge
                  size="lg"
                  variant="light"
                  color="gray"
                  tt="none"
                  rightSection={<CloseButton size="xs" aria-label={t("graph.focus.clear")} onClick={clearFocus} />}
                >
                  {t("graph.focus.chip", { name: focusName })}
                </Badge>
                <Steps side="upstream" steps={upstream} done={done("upstream")} onChange={(steps) => setSteps("upstream", steps)} />
                <Steps side="downstream" steps={downstream} done={done("downstream")} onChange={(steps) => setSteps("downstream", steps)} />
                {openedTables > 0 && (
                  <Badge
                    size="lg"
                    variant="light"
                    color="gray"
                    tt="none"
                    rightSection={<CloseButton size="xs" aria-label={t("lineage.more.clear")} onClick={hideOpened} />}
                  >
                    {t("lineage.more.chip", { count: openedTables })}
                  </Badge>
                )}
              </>
            )}
            {/* Both parameters at once, so the address always says what is shown. */}
            <LineageColouring
              model={shown}
              colouring={colouring}
              onChange={(by, key) => set({ colorBy: by, colorClassification: key })}
            />
          </Group>

          <LineageAlerts
            model={model}
            error={lineage.error}
            focused={focusId !== undefined}
            opened={openedTables}
            onClearFocus={clearFocus}
            onRetry={() => {
              keep();
              void lineage.refetch();
            }}
          />
          <PathStatus
            model={model}
            labels={labels}
            path={path}
            steps={{ upstream, downstream }}
            opened={opened}
            asked={stale ? opened : null}
            onSteps={(side, steps) => {
              keep();
              setSteps(side, steps);
            }}
            onToggleSide={(tableId, side) => {
              keep();
              toggleSide(tableId, side);
            }}
            onFocusTable={(tableId) => {
              keep();
              refocus(tableId);
            }}
            onClear={clearPath}
          />
          {columnId !== null && model && !stale && !path && (
            <Alert color="orange" variant="light" title={t("lineage.path.notShownTitle")}>
              <Stack gap="xs" align="flex-start">
                <Text size="sm">{t("lineage.path.notShown")}</Text>
                <Button size="xs" variant="default" onClick={clearPath}>
                  {t("lineage.path.clear")}
                </Button>
              </Stack>
            </Alert>
          )}
          {content}
        </>
      )}
    </Stack>
  );
}
