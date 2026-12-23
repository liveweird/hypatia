import { useEffect, useRef, type ReactNode } from "react";
import { Alert, Button, CloseButton, Divider, Group, Paper, Stack, Text } from "@mantine/core";
import { IconFocus2 } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { getAsset, getLink } from "../api/assets";
import { ApiError } from "../api/http";
import type { LineageLink, LineageTable } from "../api/lineage";
import {
  columnLabel,
  LINEAGE_ROWS,
  loadedColumnLinks,
  placeOf,
  type ColumnPair,
  type Flow,
  type LineageModel,
  type LineageSelection,
} from "../utils/lineageGraph";
import { pathsFromLink } from "../utils/viewLinks";
import AssetIcon from "./AssetIcon";
import ClassificationBadges from "./ClassificationBadges";
import LoadingBlock from "./LoadingBlock";
import ReasonTooltip from "./ReasonTooltip";
import TimeAgo from "./TimeAgo";

const WRAP = { overflowWrap: "anywhere" } as const;

/** What one stored link says: what happens to the data, who says so and the note. The last two are read when the line is opened. */
function LinkFacts({ link }: { link: LineageLink }) {
  const { t } = useTranslation();
  // Kept for a minute, so that going back and forth between a flow and its pairs does not ask again; a change made here refreshes it
  // through the `assets` prefix.
  const details = useQuery({ queryKey: ["assets", "link", link.id], queryFn: () => getLink(link.id), staleTime: 60_000 });
  const gone = details.error instanceof ApiError && details.error.status === 404;
  const transformation = details.data ? details.data.transformation : link.transformation;
  const provenance = details.data?.provenance ?? link.provenance;
  return (
    <Stack gap={4}>
      <Text size="xs">
        {t("assets.links.transformation")}: {transformation ? t(`catalog.transformation.${transformation}`) : t("assets.links.transformationNone")}
      </Text>
      <Text size="xs" style={WRAP}>
        {t("lineage.line.who")}: {t(`catalog.provenance.${provenance}`)}
        {details.data?.createdByName ? `, ${details.data.createdByName}` : ""}
        {details.data && (
          <>
            {", "}
            <TimeAgo at={details.data.createdAt} size="xs" />
          </>
        )}
      </Text>
      {details.isPending && <LoadingBlock py={0} size="xs" />}
      {details.data &&
        (details.data.note ? (
          <Text size="xs" style={{ whiteSpace: "pre-wrap", ...WRAP }}>
            {t("assets.links.note")}: {details.data.note}
          </Text>
        ) : (
          <Text size="xs" c="dimmed">
            {t("lineage.line.noNote")}
          </Text>
        ))}
      {gone && (
        <Text size="xs" role="status">
          {t("lineage.line.gone")}
        </Text>
      )}
      {details.isError && !gone && (
        <Alert color="red" variant="light" p="xs">
          {t("lineage.line.detailsFailed")}
        </Alert>
      )}
    </Stack>
  );
}

function Links({ links }: { links: LineageLink[] }) {
  return (
    <Stack gap="xs">
      {links.map((link, index) => (
        <Stack key={link.id} gap="xs">
          {index > 0 && <Divider />}
          <LinkFacts link={link} />
        </Stack>
      ))}
    </Stack>
  );
}

type TableActions = {
  pickedColumn: number | null;
  expanded: boolean;
  onPickColumn: (columnId: number) => void;
  onToggleRows: () => void;
  onFocus: () => void;
};

function TableDetails({ model, table, actions }: { model: LineageModel; table: LineageTable; actions: TableActions }) {
  const { t } = useTranslation();
  const detail = useQuery({ queryKey: ["assets", "detail", table.id], queryFn: () => getAsset(table.id) });
  const asset = detail.data?.asset;
  const owner = asset?.owner ?? asset?.inheritedOwner?.owner;
  const isFocus = model.lineage.focusId === table.id;
  // The list of paths leads from the picked column where that is one of this table's, else from the table.
  const picked = table.columns.find((column) => column.id === actions.pickedColumn);
  return (
    <Stack gap="xs">
      <Text size="xs" c="dimmed" style={WRAP}>
        {[placeOf(table), table.tableType ? t(`catalog.tableType.${table.tableType}`) : t("catalog.kind.TABLE")].join(" · ")}
      </Text>
      <Stack gap={0}>
        <Text size="xs">{t("lineage.panel.sources", { count: table.derivedFrom })}</Text>
        <Text size="xs">{t("lineage.panel.results", { count: table.feeds })}</Text>
      </Stack>
      {detail.isError && <Text size="xs">{t("lineage.panel.factsFailed")}</Text>}
      {detail.isPending && <LoadingBlock py={0} size="xs" />}
      {asset && (
        <>
          <Text size="xs" c={owner ? undefined : "dimmed"} style={WRAP}>
            {owner ? t("graph.panel.owner", { name: owner.name }) : t("assets.owner.none")}
          </Text>
          <ClassificationBadges own={asset.classifications} inherited={asset.inheritedClassifications} fromColumns={asset.columnClassifications} />
        </>
      )}
      {table.columns.length > 0 && (
        <Stack gap={4}>
          <Text size="xs" fw={600}>
            {t("lineage.panel.columns")}
          </Text>
          <Text size="xs" c="dimmed">
            {t("lineage.panel.columnHint")}
          </Text>
          <Group gap={4}>
            {table.columns.map((column) => {
              const picked = actions.pickedColumn === column.id;
              return (
                <Button
                  key={column.id}
                  size="compact-xs"
                  variant={picked ? "filled" : "default"}
                  aria-pressed={picked}
                  onClick={() => actions.onPickColumn(column.id)}
                  styles={{ label: { textTransform: "none" } }}
                >
                  {column.name} {column.dataType && <Text component="span" size="xs" ml={6} inherit>{column.dataType}</Text>}
                </Button>
              );
            })}
          </Group>
          {model.detail && table.columns.length > LINEAGE_ROWS && (
            <Button size="compact-xs" variant="default" onClick={actions.onToggleRows}>
              {t(actions.expanded ? "lineage.node.fewerColumns" : "lineage.panel.allColumns")}
            </Button>
          )}
        </Stack>
      )}
      <Group gap="xs">
        <ReasonTooltip reason={isFocus ? t("lineage.panel.focused") : null}>
          {(off) => (
            <Button size="xs" leftSection={<IconFocus2 size={14} />} onClick={isFocus ? undefined : actions.onFocus} {...off}>
              {t("graph.panel.focus")}
            </Button>
          )}
        </ReasonTooltip>
        <Button size="xs" variant="default" component={RouterLink} to={`/assets/${table.id}`}>
          {t("graph.panel.open")}
        </Button>
        <Button size="xs" variant="default" component={RouterLink} to={`/graph?focusId=${table.id}`}>
          {t("assets.page.showInGraph")}
        </Button>
        <Button
          size="xs"
          variant="default"
          component={RouterLink}
          to={pathsFromLink(picked ? { id: picked.id, kind: "COLUMN" } : { id: table.id, kind: "TABLE" })}
        >
          {t("assets.page.showPaths")}
        </Button>
      </Group>
    </Stack>
  );
}

function FlowDetails({
  model,
  flow,
  onSelect,
}: {
  model: LineageModel;
  flow: Flow;
  onSelect: (selection: LineageSelection) => void;
}) {
  const { t } = useTranslation();
  const columnName = (id: number) => model.columns.get(id)?.column.name ?? String(id);
  return (
    <Stack gap="xs">
      {flow.tableLinks.length > 0 && (
        <Stack gap={4}>
          <Text size="xs" fw={600}>
            {t("lineage.line.tableLevel")}
          </Text>
          <Links links={flow.tableLinks} />
        </Stack>
      )}
      {flow.columnLinks > 0 && (
        <Stack gap={4}>
          <Text size="xs" fw={600}>
            {t("lineage.line.columns", { count: flow.columnLinks })}
          </Text>
          <Stack gap={4} align="flex-start">
            {flow.pairs.map((pair) => (
              <Button key={pair.id} size="compact-xs" variant="default" onClick={() => onSelect({ kind: "pair", flow: flow.id, pair: pair.id })}>
                {t("lineage.line.pair", { from: columnName(pair.fromId), to: columnName(pair.toId) })}
              </Button>
            ))}
          </Stack>
          {!flow.complete && (
            <Text size="xs" style={WRAP}>
              {t(model.lineage.focusId === null ? "lineage.line.columnsPartial" : "lineage.line.columnsPartialFocus", {
                shown: loadedColumnLinks(flow),
                total: flow.columnLinks,
              })}
            </Text>
          )}
        </Stack>
      )}
    </Stack>
  );
}

/** What a selection stands for in the answer on screen; null when the answer no longer has it. */
function contentOf(model: LineageModel, labels: ReadonlyMap<number, string>, selection: LineageSelection) {
  if (selection.kind === "table") {
    const table = model.tables.get(selection.tableId);
    return table ? ({ kind: "table", table } as const) : null;
  }
  const flow = model.flows.get(selection.flow);
  if (!flow) return null;
  if (selection.kind === "flow") return { kind: "flow", flow, from: labels.get(flow.fromId), to: labels.get(flow.toId) } as const;
  const pair: ColumnPair | undefined = flow.pairs.find((candidate) => candidate.id === selection.pair);
  return pair
    ? ({ kind: "pair", flow, pair, from: columnLabel(model, pair.fromId, labels), to: columnLabel(model, pair.toId, labels) } as const)
    : null;
}

/**
 * The details of the chosen table or line, floating over the canvas. It takes the focus when it opens (and when it becomes about
 * something else); closing it, by the button or by Escape, hands the focus back (the page's `useReturnFocus`).
 */
export default function LineagePanel({
  model,
  labels,
  selection,
  floating,
  onSelect,
  onClose,
  actions,
}: {
  model: LineageModel;
  labels: ReadonlyMap<number, string>;
  selection: LineageSelection;
  /** Over the canvas; false where there is no canvas to float over. */
  floating: boolean;
  onSelect: (selection: LineageSelection) => void;
  onClose: () => void;
  actions: TableActions;
}) {
  const { t } = useTranslation();
  const panel = useRef<HTMLDivElement>(null);
  const subject = JSON.stringify(selection);
  useEffect(() => {
    panel.current?.focus();
    // Focusing scrolls only what is out of the window, and not out from under the header: this does, with the margin below.
    panel.current?.scrollIntoView?.({ block: "nearest" });
  }, [subject]);
  const content = contentOf(model, labels, selection);
  if (!content) return null;

  const title =
    content.kind === "table" ? content.table.name : t("lineage.line.title", { from: content.from, to: content.to });
  let body: ReactNode;
  if (content.kind === "table") body = <TableDetails model={model} table={content.table} actions={actions} />;
  else if (content.kind === "flow") body = <FlowDetails model={model} flow={content.flow} onSelect={onSelect} />;
  else {
    body = (
      <Stack gap="xs" align="flex-start">
        <Links links={content.pair.links} />
        <Button size="compact-xs" variant="default" onClick={() => onSelect({ kind: "flow", flow: content.flow.id })}>
          {t("lineage.line.back")}
        </Button>
      </Stack>
    );
  }
  return (
    <Paper
      ref={panel}
      tabIndex={-1}
      withBorder
      shadow="md"
      radius="md"
      p="sm"
      role="region"
      aria-label={content.kind === "table" ? t("graph.panel.title", { name: content.table.name }) : title}
      data-lineage-panel
      onKeyDown={(event) => {
        if (event.key === "Escape") onClose();
      }}
      style={{
        // Keeps the title and the close button clear of the 48px shell header when the panel is scrolled to.
        scrollMarginTop: 56,
        ...(floating
          ? {
              position: "absolute",
              top: 12,
              right: 12,
              width: "min(280px, calc(100% - 24px))",
              maxHeight: "calc(100% - 24px)",
              overflowY: "auto",
              zIndex: 5,
            }
          : { marginTop: "var(--mantine-spacing-sm)" }),
      }}
    >
      <Stack gap="xs">
        <Group gap={6} wrap="nowrap" justify="space-between" align="flex-start">
          <Group gap={6} wrap="nowrap" miw={0}>
            {content.kind === "table" && <AssetIcon kind="TABLE" tableType={content.table.tableType} />}
            <Text fw={600} size="sm" style={WRAP}>
              {title}
            </Text>
          </Group>
          <CloseButton size="sm" aria-label={t("graph.panel.close")} onClick={onClose} />
        </Group>
        {body}
      </Stack>
    </Paper>
  );
}
