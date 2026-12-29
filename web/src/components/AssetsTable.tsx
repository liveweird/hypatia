import { Checkbox, Group, Table, Text } from "@mantine/core";
import { IconColumns3, IconTable } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import { assetPlace } from "../utils/assetPlace";
import { inheritedInEffect, ownerInEffect } from "../utils/ownerInEffect";
import AssetName from "./AssetName";
import AssetWaitingBadge from "./AssetWaitingBadge";
import ClassificationBadges from "./ClassificationBadges";
import DataTable from "./DataTable";
import EmptyState from "./EmptyState";
import HintedBadge from "./HintedBadge";
import KeyMarks from "./KeyMarks";
import SortHeader, { type SortDir } from "./SortHeader";
import TableLoadingRow from "./TableLoadingRow";

/** The fields a list of tables or columns can be ordered by (the API's whitelist, the ones a header offers). */
export type AssetSortField = "name" | "path" | "rowEstimate" | "dataType" | "byteLength";

export type AssetSort = {
  field: AssetSortField;
  dir: SortDir;
  onToggle: (field: AssetSortField) => void;
};

export type AssetSelection = {
  ids: ReadonlySet<number>;
  onToggle: (id: number) => void;
  onTogglePage: (ids: number[], select: boolean) => void;
};

/** The owner in effect: the asset's own as plain text, an inherited one outlined and saying where it comes from, as classifications do. */
function OwnerCell({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const owner = ownerInEffect(asset);
  if (!owner) return <Text size="sm">—</Text>;
  const inherited = inheritedInEffect(asset);
  if (!inherited) return <Text size="sm">{owner.name}</Text>;
  const kind = t(`catalog.kind.${inherited.from.kind}`).toLowerCase();
  const hint = `${t("assets.owner.inheritedFrom", { kind })} ${inherited.from.name}`;
  return <HintedBadge color="gray" variant="outline" size="sm" label={owner.name} hint={hint} tabStop={false} />;
}

/**
 * The one table of tables or columns: the Tables and Columns pages, and the column list of a table's own page, differ only
 * in the props. `sort` and `selection` are optional; without `sort` the headers are plain.
 */
export default function AssetsTable({
  kind,
  label,
  rows,
  isLoading,
  isError,
  emptyLabel,
  sort,
  selection,
  showPlace = true,
  waiting,
}: {
  kind: "TABLE" | "COLUMN";
  label: string;
  rows: ReadonlyArray<Asset> | undefined;
  isLoading: boolean;
  isError: boolean;
  emptyLabel: string;
  sort?: AssetSort;
  selection?: AssetSelection;
  /** False where the page already says where every row sits (a table's own column list). */
  showPlace?: boolean;
  /** How many suggestions wait about each row that has some (`useWaitingSuggestionCounts`); a row not in it shows nothing. */
  waiting?: ReadonlyMap<number, number>;
}) {
  const { t, i18n } = useTranslation();
  const isColumns = kind === "COLUMN";
  const header = (field: AssetSortField, text: string) =>
    sort ? (
      <SortHeader field={field} label={text} activeField={sort.field} activeDir={sort.dir} onToggle={sort.onToggle} />
    ) : (
      <Table.Th>{text}</Table.Th>
    );
  const columnCount = (selection ? 1 : 0) + (showPlace ? 1 : 0) + (isColumns ? 8 : 7);
  const pageIds = (rows ?? []).map((row) => row.id);
  const selectedOnPage = selection ? pageIds.filter((id) => selection.ids.has(id)).length : 0;
  const number = (value: number | null) => (value === null ? "—" : value.toLocaleString(i18n.language));

  return (
    <Table.ScrollContainer minWidth={isColumns ? 1200 : 1150}>
      <DataTable label={label}>
        <Table.Thead>
          <Table.Tr>
            {selection && (
              <Table.Th style={{ width: 1 }}>
                <Checkbox
                  aria-label={t("assets.select.page")}
                  checked={pageIds.length > 0 && selectedOnPage === pageIds.length}
                  indeterminate={selectedOnPage > 0 && selectedOnPage < pageIds.length}
                  disabled={pageIds.length === 0}
                  onChange={(event) => selection.onTogglePage(pageIds, event.currentTarget.checked)}
                />
              </Table.Th>
            )}
            {header("name", t("common.field.name"))}
            {showPlace && header("path", t("assets.field.place"))}
            {isColumns ? (
              <>
                {header("dataType", t("assets.field.dataType"))}
                {header("byteLength", t("assets.field.byteLength"))}
                <Table.Th>{t("assets.field.nullable")}</Table.Th>
                <Table.Th>{t("assets.field.keys")}</Table.Th>
              </>
            ) : (
              <>
                <Table.Th>{t("assets.field.tableType")}</Table.Th>
                <Table.Th>{t("assets.field.columnCount")}</Table.Th>
                {header("rowEstimate", t("assets.field.rowEstimate"))}
              </>
            )}
            <Table.Th>{t("assets.field.classifications")}</Table.Th>
            {!isColumns && <Table.Th>{t("assets.field.owner")}</Table.Th>}
            {isColumns && <Table.Th>{t("assets.field.origin")}</Table.Th>}
            <Table.Th miw={200}>{t("assets.field.description")}</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {isLoading ? (
            <TableLoadingRow colSpan={columnCount} />
          ) : rows && rows.length > 0 ? (
            rows.map((row) => (
              <Table.Tr key={row.id} bg={selection?.ids.has(row.id) ? "var(--mantine-color-default-hover)" : undefined}>
                {selection && (
                  <Table.Td>
                    <Checkbox
                      aria-label={t("assets.select.row", { name: row.name })}
                      checked={selection.ids.has(row.id)}
                      onChange={() => selection.onToggle(row.id)}
                    />
                  </Table.Td>
                )}
                <Table.Td>
                  <Group gap="xs" wrap="nowrap">
                    <AssetName asset={row} />
                    {waiting?.has(row.id) && <AssetWaitingBadge asset={row} count={waiting.get(row.id) ?? 0} />}
                  </Group>
                </Table.Td>
                {showPlace && (
                  <Table.Td>
                    <Text size="sm" c="dimmed">
                      {assetPlace(row)}
                    </Text>
                  </Table.Td>
                )}
                {isColumns ? (
                  <>
                    <Table.Td>
                      <Text size="sm" ff="monospace">
                        {row.dataType ?? "—"}
                      </Text>
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{number(row.byteLength)}</Text>
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">
                        {row.nullable === null ? "—" : row.nullable ? t("assets.cell.yes") : t("assets.cell.no")}
                      </Text>
                    </Table.Td>
                    <Table.Td>
                      <KeyMarks column={row} />
                    </Table.Td>
                  </>
                ) : (
                  <>
                    <Table.Td>
                      <Text size="sm">{row.tableType ? t(`catalog.tableType.${row.tableType}`) : "—"}</Text>
                      {/* The Redis types of the keys of a pattern and whether they expire: `hash+string (ttl: mixed)`. */}
                      {row.tableType === "KEY_PATTERN" && row.dataType && (
                        <Text size="xs" c="dimmed" ff="monospace" style={{ overflowWrap: "anywhere" }}>
                          {row.dataType}
                        </Text>
                      )}
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{row.childCount.toLocaleString(i18n.language)}</Text>
                    </Table.Td>
                    <Table.Td>
                      <Text size="sm">{number(row.rowEstimate)}</Text>
                    </Table.Td>
                  </>
                )}
                <Table.Td>
                  <ClassificationBadges
                    own={row.classifications}
                    inherited={row.inheritedClassifications}
                    fromColumns={row.columnClassifications}
                    tabStops={false}
                  />
                </Table.Td>
                {!isColumns && (
                  <Table.Td>
                    <OwnerCell asset={row} />
                  </Table.Td>
                )}
                {isColumns && (
                  <Table.Td>
                    <Text size="sm">{row.origin ? t(`catalog.origin.${row.origin}`) : "—"}</Text>
                  </Table.Td>
                )}
                <Table.Td maw={320}>
                  <Text size="sm" c="dimmed" lineClamp={2} title={row.description ?? row.comment ?? undefined}>
                    {row.description ?? row.comment ?? ""}
                  </Text>
                </Table.Td>
              </Table.Tr>
            ))
          ) : !isError ? (
            <Table.Tr>
              <Table.Td colSpan={columnCount}>
                <EmptyState icon={isColumns ? IconColumns3 : IconTable} label={emptyLabel} />
              </Table.Td>
            </Table.Tr>
          ) : null}
        </Table.Tbody>
      </DataTable>
    </Table.ScrollContainer>
  );
}
