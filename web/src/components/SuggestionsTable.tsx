import type { ReactNode } from "react";
import { ActionIcon, Anchor, Button, Checkbox, Group, Table, Text, Tooltip } from "@mantine/core";
import { IconChecklist, IconFilter } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import classes from "../theme.module.css";
import type { AssetRef } from "../api/assets";
import {
  decidingText,
  hasDecisionTime,
  type DecidedSuggestion,
  type Suggestion,
  type SuggestionStatus,
} from "../api/suggestions";
import { useSuggestionRowKeys, type RowCommand } from "../hooks/useSuggestionRowKeys";
import { changeLabelKey, qualifiedName } from "../utils/suggestionRules";
import { refPlace } from "../utils/assetPlace";
import AssetName from "./AssetName";
import DataTable from "./DataTable";
import EmptyState from "./EmptyState";
import HintedBadge from "./HintedBadge";
import LoadingBlock from "./LoadingBlock";
import MarkedName from "./MarkedName";
import SortHeader, { type SortDir } from "./SortHeader";
import SuggestionChange, { type TextDisclosure } from "./SuggestionChange";
import SuggestionRowActions from "./SuggestionRowActions";
import SuggestionStatusCell from "./SuggestionStatusCell";
import TimeAgo from "./TimeAgo";

/** The fields the list can be ordered by (the API's whitelist, the ones a header offers). */
export type SuggestionSortField = "path" | "createdAt" | "decidedAt";

export type SuggestionSort = {
  field: SuggestionSortField;
  dir: SortDir;
  onToggle: (field: SuggestionSortField) => void;
};

// Asset, suggested, key, first suggested, status, and in front of them the checkbox of what waits. The rows that span the table (a
// group header, the spinner, the empty state) use the count.
const columnCount = (waiting: boolean) => (waiting ? 6 : 5);

// The table is wider than a phone, and scrolls inside its container. A body that is one line of its own (the spinner, the empty state)
// would sit in the middle of the whole width, out of sight: it is as wide as what is seen (container query units, Baseline 2023) and
// stays at the left edge while the table scrolls.
const SEEN_WIDTH = { containerType: "inline-size" } as const;
const SEEN = { position: "sticky", left: 0, width: "100cqw" } as const;

// A row is several lines tall: its cells start at the same line, the way a person reads across.
const TOP = { verticalAlign: "top" } as const;

// The asset is the header of its row: a header cell, but as plain as the cells beside it.
const ROW_HEADER = { ...TOP, fontWeight: "normal", textAlign: "left" } as const;

// The asset column never gets narrower than this, so that a name breaks after a dot or an underscore and not in the middle of a word.
const ASSET_WIDTH = 200;

type TableGroup = { key: string; ref: AssetRef; rows: Suggestion[] };

/** The rows of a page in the order they came, in runs of one table (or of the asset itself, for a table or a schema). */
function groupByTable(rows: ReadonlyArray<Suggestion>): TableGroup[] {
  const groups: TableGroup[] = [];
  for (const row of rows) {
    const ref = row.table ?? row.asset;
    const last = groups.at(-1);
    if (last?.ref.id === ref.id) last.rows.push(row);
    else groups.push({ key: `${ref.id}:${row.id}`, ref, rows: [row] });
  }
  return groups;
}

/** The place of an asset or a table, as `database / schema / table`; nothing when it has none. */
function Place({ asset }: { asset: AssetRef }) {
  const place = refPlace(asset);
  return place ? (
    <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
      <MarkedName text={place} />
    </Text>
  ) : null;
}

/** What a row of the list may be asked to do, by its buttons and its keys. */
export type SuggestionRowCommand = RowCommand | "force";

/**
 * The list of suggestions. Sorted by place, the rows of one table sit in a group of their own under a header naming it; sorted by
 * time, every row says where it is, because neighbours have nothing to do with each other. What waits can be ticked (a row, a table,
 * the page) and decided on (buttons in the first cell, and keys while a row has the focus); what was decided is only shown, except
 * that a rejected one has a button to reopen it (`onReopen`).
 * `onOnlyTable` and `onOnlyKey` narrow the list from a row.
 */
export default function SuggestionsTable({
  label,
  rows,
  isLoading,
  isError,
  status,
  filtered,
  sort,
  isSelected,
  onToggle,
  onToggleMany,
  busy,
  stale,
  disclosure,
  onCommand,
  onReopen,
  onOnlyTable,
  onOnlyKey,
}: {
  label: string;
  rows: ReadonlyArray<Suggestion> | undefined;
  isLoading: boolean;
  isError: boolean;
  /** The status the list shows: it decides the last column and the words of the empty state. */
  status: SuggestionStatus;
  /** Whether other filters than the status are on, so that an empty list means "none match" and not "none yet". */
  filtered: boolean;
  sort: SuggestionSort;
  isSelected: (id: number) => boolean;
  onToggle: (row: Suggestion) => void;
  /** Ticks all of these rows, or unticks them. */
  onToggleMany: (rows: ReadonlyArray<Suggestion>, on: boolean) => void;
  /** A decision is running: nothing more can be started. */
  busy: boolean;
  /** The rows shown are an earlier page or another filter's, kept until the new ones arrive: they cannot be touched. */
  stale: boolean;
  /** Whether the cut text of a row is open, and opening it. */
  disclosure: { isOpen: (row: Suggestion) => boolean; setOpen: (row: Suggestion, open: boolean) => void };
  onCommand: (command: SuggestionRowCommand, row: Suggestion, via: "key" | "button") => void;
  /** Asks to make a rejected suggestion wait again; without it the rejected rows have no button. */
  onReopen?: (row: DecidedSuggestion) => void;
  onOnlyTable: (table: AssetRef) => void;
  onOnlyKey: (key: { id: number; name: string }) => void;
}) {
  const { t, i18n } = useTranslation();
  const waiting = status === "PENDING";
  const columns = columnCount(waiting);
  const grouped = sort.field === "path";
  const list = rows ?? [];
  // What is shown while the real rows are on their way is a picture: no tick, button or key reaches it.
  const lock = { inert: stale };
  const keys = useSuggestionRowKeys({
    rows: list,
    tableOf: (row) => (row.table ?? row.asset).id,
    onToggle,
    onToggleTable: (group) => onToggleMany(group, !group.every((row) => isSelected(row.id))),
    onCommand: (command, row) => onCommand(command, row, "key"),
  });
  const header = (field: SuggestionSortField, text: string, width: number, hint?: string) => (
    <SortHeader
      field={field}
      label={text}
      activeField={sort.field}
      activeDir={sort.dir}
      onToggle={sort.onToggle}
      width={width}
      hint={hint}
    />
  );
  const tickedOf = (group: ReadonlyArray<Suggestion>) => group.filter((row) => isSelected(row.id)).length;
  const groupCheckbox = (group: ReadonlyArray<Suggestion>, name: string) => (
    <Checkbox
      size="xs"
      aria-label={t("suggestions.select.group", { count: group.length, name })}
      checked={group.length > 0 && tickedOf(group) === group.length}
      indeterminate={tickedOf(group) > 0 && tickedOf(group) < group.length}
      onChange={(event) => onToggleMany(group, event.currentTarget.checked)}
    />
  );

  const renderRow = (row: Suggestion) => {
    const selected = waiting && isSelected(row.id);
    const what = t(changeLabelKey(row));
    const text = decidingText(row);
    const position = list.findIndex((other) => other.id === row.id) + 1;
    const disclose: TextDisclosure | undefined =
      text === null ? undefined : { open: disclosure.isOpen(row), onOpenChange: (open) => disclosure.setOpen(row, open) };
    return (
      <Table.Tr
        key={row.id}
        role="row"
        bg={selected ? "var(--mantine-primary-color-light)" : undefined}
        className={classes.stackRow}
        {...(waiting
          ? {
              ...keys.rowProps(row),
              className: `mantine-focus-auto ${classes.stackRow}`,
              "aria-label": `${t("suggestions.row.label", {
                what,
                name: qualifiedName(row),
                key: row.client.name,
                position,
                total: list.length.toLocaleString(i18n.language),
              })}${selected ? `, ${t("suggestions.row.selected")}` : ""}`,
            }
          : {})}
      >
        {waiting && (
          <Table.Td role="cell" style={TOP} w={40} className={classes.stackTick}>
            <Checkbox
              size="xs"
              aria-label={t("suggestions.select.row", { what, name: qualifiedName(row) })}
              checked={selected}
              onChange={() => onToggle(row)}
            />
          </Table.Td>
        )}
        <Table.Th scope="row" role="rowheader" miw={ASSET_WIDTH} style={ROW_HEADER}>
          <AssetName asset={row.asset} showState={false} />
          {!grouped && <Place asset={row.asset} />}
          {row.suggestedPath !== row.asset.path && (
            <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
              {t("suggestions.wasAt")} <MarkedName text={row.suggestedPath} />
            </Text>
          )}
          {waiting && <SuggestionRowActions suggestion={row} busy={busy} onCommand={(command) => onCommand(command, row, "button")} />}
          {status === "REJECTED" && onReopen && hasDecisionTime(row) && (
            <Group mt={6}>
              <Button
                size="compact-xs"
                variant="default"
                disabled={busy || stale}
                data-reopen
                aria-label={t("suggestions.row.reopen", { what: `${what}, ${qualifiedName(row)}` })}
                onClick={() => onReopen(row)}
              >
                {t("suggestions.row.reopenShort")}
              </Button>
            </Group>
          )}
        </Table.Th>
        <Table.Td role="cell" style={TOP}>
          <SuggestionChange suggestion={row} disclosure={disclose} />
        </Table.Td>
        <Table.Td role="cell" style={TOP}>
          <Anchor
            component="button"
            type="button"
            size="sm"
            fw={500}
            ta="left"
            style={{ overflowWrap: "break-word" }}
            aria-label={t("suggestions.pin.onlyKey", { name: row.client.name })}
            onClick={() => onOnlyKey(row.client)}
          >
            <MarkedName text={row.client.name} />
          </Anchor>
          {row.client.revoked && (
            <div>
              <HintedBadge color="gray" label={t("suggestions.revoked.label")} hint={t("suggestions.revoked.hint")} />
            </div>
          )}
        </Table.Td>
        <Table.Td role="cell" style={TOP}>
          <TimeAgo at={row.createdAt} />
        </Table.Td>
        <Table.Td role="cell" style={TOP}>
          <SuggestionStatusCell suggestion={row} />
        </Table.Td>
      </Table.Tr>
    );
  };

  // One body per table: its header row names the group of rows beneath it for assistive technology (`scope="rowgroup"`).
  const renderGroup = (group: TableGroup) => {
    const pin = t("suggestions.pin.onlyTable", { name: group.ref.name });
    return (
      <Table.Tbody key={group.key} role="rowgroup" {...lock}>
        <Table.Tr role="row" bg="var(--mantine-color-default-hover)">
          <Table.Th scope="rowgroup" role="rowheader" colSpan={columns} py={6} style={{ fontWeight: "normal", textAlign: "left" }}>
            <Group gap="xs" wrap="nowrap">
              {waiting && groupCheckbox(group.rows, group.ref.name)}
              <AssetName asset={group.ref} showState={false} />
              <Place asset={group.ref} />
              {group.ref.kind === "TABLE" && (
                <Tooltip label={pin}>
                  <ActionIcon size="sm" aria-label={pin} onClick={() => onOnlyTable(group.ref)}>
                    <IconFilter size={14} />
                  </ActionIcon>
                </Tooltip>
              )}
            </Group>
          </Table.Th>
        </Table.Tr>
        {group.rows.map(renderRow)}
      </Table.Tbody>
    );
  };

  // A body of one row that spans the table: the spinner, or what an empty list says.
  const spanning = (content: ReactNode) => (
    <Table.Tbody role="rowgroup">
      <Table.Tr role="row">
        <Table.Td role="cell" colSpan={columns} p={0}>
          <div style={SEEN}>{content}</div>
        </Table.Td>
      </Table.Tr>
    </Table.Tbody>
  );

  const renderBody = () => {
    if (isLoading) return spanning(<LoadingBlock py="md" />);
    if (rows && rows.length > 0) {
      return grouped ? groupByTable(rows).map(renderGroup) : <Table.Tbody role="rowgroup" {...lock}>
          {rows.map(renderRow)}
        </Table.Tbody>;
    }
    if (isError) return <Table.Tbody role="rowgroup" />;
    const emptyKey = filtered ? "filtered" : status;
    const emptyHint = filtered
      ? t("suggestions.emptyHint.filtered")
      : status === "PENDING"
        ? t("suggestions.emptyHint.PENDING", { write: t("integration.scopeWrite") })
        : undefined;
    return spanning(<EmptyState icon={IconChecklist} label={t(`suggestions.empty.${emptyKey}`)} hint={emptyHint} />);
  };

  return (
    // The keys are the rows': the handler looks at the element that has the focus and does nothing unless that is a row.
    <div style={SEEN_WIDTH} onKeyDown={keys.onKeyDown}>
      <Table.ScrollContainer minWidth={1040} className={classes.stackScroller}>
        <DataTable label={label} role="table" aria-busy={stale} className={classes.stackTable}>
          <Table.Thead role="rowgroup" className={classes.stackHead}>
            <Table.Tr role="row">
              {waiting && (
                <Table.Th w={40} role="columnheader">
                  <Checkbox
                    size="xs"
                    aria-label={t("suggestions.select.page", { count: list.length })}
                    checked={list.length > 0 && tickedOf(list) === list.length}
                    indeterminate={tickedOf(list) > 0 && tickedOf(list) < list.length}
                    disabled={list.length === 0 || stale}
                    onChange={(event) => onToggleMany(list, event.currentTarget.checked)}
                  />
                </Table.Th>
              )}
              {header("path", t("suggestions.column.asset"), ASSET_WIDTH)}
              <Table.Th role="columnheader" miw={320} className={classes.stackHide}>
                {t("suggestions.column.suggestion")}
              </Table.Th>
              <Table.Th role="columnheader" miw={150} className={classes.stackHide}>
                {t("suggestions.column.key")}
              </Table.Th>
              {header("createdAt", t("suggestions.column.firstSuggested"), 140, t("suggestions.column.firstSuggestedHint"))}
              {waiting ? (
                <Table.Th role="columnheader" miw={240} className={classes.stackHide}>
                  {t("suggestions.column.check")}
                </Table.Th>
              ) : (
                header("decidedAt", t("suggestions.column.decision"), 240)
              )}
            </Table.Tr>
          </Table.Thead>
          {renderBody()}
        </DataTable>
      </Table.ScrollContainer>
    </div>
  );
}
