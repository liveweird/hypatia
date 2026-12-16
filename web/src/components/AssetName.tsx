import { Anchor, Badge, Group } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { AssetKind, AssetState, TableType } from "../api/assets";
import AssetIcon from "./AssetIcon";

/** An asset's name as a link to its page, with its kind icon; one that is gone from the database reads gray and says so. */
export default function AssetName({
  asset,
}: {
  asset: { id: number; kind: AssetKind; name: string; state: AssetState; tableType?: TableType | null };
}) {
  const { t } = useTranslation();
  const removed = asset.state === "REMOVED";
  return (
    <Group gap={6} wrap="nowrap">
      <AssetIcon kind={asset.kind} tableType={asset.tableType} color={removed ? "gray" : undefined} />
      <Anchor component={RouterLink} to={`/assets/${asset.id}`} size="sm" fw={500} c={removed ? "dimmed" : undefined}>
        {asset.name}
      </Anchor>
      {removed && (
        <Badge size="xs" color="gray" variant="light" tt="none">
          {t("catalog.state.REMOVED")}
        </Badge>
      )}
    </Group>
  );
}
