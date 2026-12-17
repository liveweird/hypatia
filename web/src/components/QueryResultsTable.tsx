import { Table, Text } from "@mantine/core";
import type { TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import { assetPlace } from "../utils/assetPlace";
import AssetName from "./AssetName";
import ClassificationBadges from "./ClassificationBadges";
import DataTable from "./DataTable";

/** What kind of thing the row is, in the words a reader expects: a table's type, a column's data type, else the level. */
function typeText(asset: Asset, t: TFunction): string {
  if (asset.kind === "TABLE" && asset.tableType) return t(`catalog.tableType.${asset.tableType}`);
  if (asset.kind === "COLUMN") return asset.dataType ?? "";
  return t(`catalog.kind.${asset.kind}`);
}

/** The assets a query returned: icon and name, place, type, classifications and description. */
export default function QueryResultsTable({ label, rows }: { label: string; rows: ReadonlyArray<Asset> }) {
  const { t } = useTranslation();
  return (
    <Table.ScrollContainer minWidth={900}>
      <DataTable label={label}>
        <Table.Thead>
          <Table.Tr>
            <Table.Th>{t("queries.results.name")}</Table.Th>
            <Table.Th>{t("queries.results.place")}</Table.Th>
            <Table.Th>{t("queries.results.type")}</Table.Th>
            <Table.Th>{t("queries.results.classifications")}</Table.Th>
            <Table.Th>{t("queries.results.description")}</Table.Th>
          </Table.Tr>
        </Table.Thead>
        <Table.Tbody>
          {rows.map((asset) => (
            <Table.Tr key={asset.id}>
              <Table.Td>
                <AssetName asset={asset} />
              </Table.Td>
              <Table.Td>
                <Text size="sm" c="dimmed">
                  {assetPlace(asset)}
                </Text>
              </Table.Td>
              <Table.Td>
                <Text size="sm">{typeText(asset, t)}</Text>
              </Table.Td>
              <Table.Td>
                <ClassificationBadges
                  own={asset.classifications}
                  inherited={asset.inheritedClassifications}
                  fromColumns={asset.columnClassifications}
                  tabStops={false}
                />
              </Table.Td>
              <Table.Td maw={360}>
                <Text size="sm" lineClamp={2}>
                  {asset.description}
                </Text>
              </Table.Td>
            </Table.Tr>
          ))}
        </Table.Tbody>
      </DataTable>
    </Table.ScrollContainer>
  );
}
