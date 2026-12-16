import type { ReactNode } from "react";
import { ActionIcon, Anchor, Group, Table, Text, Tooltip } from "@mantine/core";
import { IconChecklist, IconFilter } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { AssetRef } from "../api/assets";
import type { Suggestion, SuggestionStatus } from "../api/suggestions";
import { refPlace } from "../utils/assetPlace";
import AssetName from "./AssetName";
import DataTable from "./DataTable";
import EmptyState from "./EmptyState";
import HintedBadge from "./HintedBadge";
import LoadingBlock from "./LoadingBlock";
import MarkedName from "./MarkedName";
import SortHeader, { type SortDir } from "./SortHeader";
import SuggestionChange from "./SuggestionChange";
import SuggestionStatusCell from "./SuggestionStatusCell";
import TimeAgo from "./TimeAgo";

/** The fields the list can be ordered by (the API's whitelist, the ones a header offers). */
export type SuggestionSortField = "path" | "createdAt" | "decidedAt";

export type SuggestionSort = {
  field: SuggestionSortField;
  dir: SortDir;
  onToggle: (field: SuggestionSortField) => void;
};

// Asset, suggested, key, first suggested, status. The rows that span the table (a group header, the spinner, the empty state) use it.
const COLUMN_COUNT = 5;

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

/**
 * The list of suggestions. Sorted by place, the rows of one table sit in a group of their own under a header naming it; sorted by
 * time, every row says where it is, because neighbours have nothing to do with each other. `onOnlyTable` and `onOnlyKey` narrow the
 * list from a row.
 */
export default function SuggestionsTable({
  label,
  rows,
  isLoading,
  isError,
  status,
  filtered,
  sort,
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
  onOnlyTable: (table: AssetRef) => void;
  onOnlyKey: (key: { id: number; name: string }) => void;
}) {
  const { t } = useTranslation();
  const waiting = status === "PENDING";
  const grouped = sort.field === "path";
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

  const renderRow = (row: Suggestion) => (
    <Table.Tr key={row.id}>
      <Table.Th scope="row" miw={ASSET_WIDTH} style={ROW_HEADER}>
        <AssetName asset={row.asset} showState={false} />
        {!grouped && <Place asset={row.asset} />}
        {row.suggestedPath !== row.asset.path && (
          <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
            {t("suggestions.wasAt")} <MarkedName text={row.suggestedPath} />
          </Text>
        )}
      </Table.Th>
      <Table.Td style={TOP}>
        <SuggestionChange suggestion={row} />
      </Table.Td>
      <Table.Td style={TOP}>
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
      <Table.Td style={TOP}>
        <TimeAgo at={row.createdAt} />
      </Table.Td>
      <Table.Td style={TOP}>
        <SuggestionStatusCell suggestion={row} />
      </Table.Td>
    </Table.Tr>
  );

  // One body per table: its header row names the group of rows beneath it for assistive technology (`scope="rowgroup"`).
  const renderGroup = (group: TableGroup) => {
    const pin = t("suggestions.pin.onlyTable", { name: group.ref.name });
    return (
      <Table.Tbody key={group.key}>
        <Table.Tr bg="var(--mantine-color-default-hover)">
          <Table.Th scope="rowgroup" colSpan={COLUMN_COUNT} py={6} style={{ fontWeight: "normal", textAlign: "left" }}>
            <Group gap="xs" wrap="nowrap">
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
    <Table.Tbody>
      <Table.Tr>
        <Table.Td colSpan={COLUMN_COUNT} p={0}>
          <div style={SEEN}>{content}</div>
        </Table.Td>
      </Table.Tr>
    </Table.Tbody>
  );

  const renderBody = () => {
    if (isLoading) return spanning(<LoadingBlock py="md" />);
    if (rows && rows.length > 0) {
      return grouped ? groupByTable(rows).map(renderGroup) : <Table.Tbody>{rows.map(renderRow)}</Table.Tbody>;
    }
    if (isError) return <Table.Tbody />;
    const emptyKey = filtered ? "filtered" : status;
    const emptyHint = filtered
      ? t("suggestions.emptyHint.filtered")
      : status === "PENDING"
        ? t("suggestions.emptyHint.PENDING", { write: t("integration.scopeWrite") })
        : undefined;
    return spanning(<EmptyState icon={IconChecklist} label={t(`suggestions.empty.${emptyKey}`)} hint={emptyHint} />);
  };

  return (
    <div style={SEEN_WIDTH}>
      <Table.ScrollContainer minWidth={1040}>
        <DataTable label={label}>
          <Table.Thead>
            <Table.Tr>
              {header("path", t("suggestions.column.asset"), ASSET_WIDTH)}
              <Table.Th miw={320}>{t("suggestions.column.suggestion")}</Table.Th>
              <Table.Th miw={150}>{t("suggestions.column.key")}</Table.Th>
              {header("createdAt", t("suggestions.column.firstSuggested"), 140, t("suggestions.column.firstSuggestedHint"))}
              {waiting ? (
                <Table.Th miw={240}>{t("suggestions.column.check")}</Table.Th>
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
