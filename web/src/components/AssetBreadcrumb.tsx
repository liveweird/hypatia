import { Anchor, Breadcrumbs, Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";

/** The levels above an asset, each linked: the database, the schema and the table. */
export default function AssetBreadcrumb({ asset }: { asset: Asset }) {
  const { t } = useTranslation();
  const above: Array<{ label: string; to: string }> = [];
  if (asset.kind !== "DATABASE") above.push({ label: asset.databaseName, to: `/databases/${asset.databaseId}` });
  if (asset.schemaId !== null && asset.schemaName !== null && asset.kind !== "SCHEMA") {
    above.push({ label: asset.schemaName, to: `/assets/${asset.schemaId}` });
  }
  if (asset.kind === "COLUMN" && asset.tableId !== null && asset.tableName !== null) {
    above.push({ label: asset.tableName, to: `/assets/${asset.tableId}` });
  }
  return (
    <nav aria-label={t("assets.page.breadcrumb")}>
    <Breadcrumbs separatorMargin="xs">
      {above.map((level) => (
        <Anchor key={level.to} component={RouterLink} to={level.to} size="sm" c="dimmed">
          {level.label}
        </Anchor>
      ))}
      <Text size="sm" aria-current="page">
        {asset.name}
      </Text>
    </Breadcrumbs>
    </nav>
  );
}
