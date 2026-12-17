import { Anchor, Badge, Group } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { AssetKind, AssetState, TableType } from "../api/assets";
import AssetIcon from "./AssetIcon";
import MarkedName from "./MarkedName";

/**
 * An asset's name as a link to its page, with its kind icon; one that is gone from the database reads gray and, unless `showState`
 * is off (a list that says it elsewhere), says so. A character in the name that draws nothing is shown as a mark.
 */
export default function AssetName({
  asset,
  showState = true,
}: {
  asset: { id: number; kind: AssetKind; name: string; state: AssetState; tableType?: TableType | null };
  showState?: boolean;
}) {
  const { t } = useTranslation();
  const removed = asset.state === "REMOVED";
  return (
    <Group gap={6} wrap="nowrap">
      <AssetIcon kind={asset.kind} tableType={asset.tableType} color={removed ? "gray" : undefined} style={{ flexShrink: 0 }} />
      <Anchor component={RouterLink} to={`/assets/${asset.id}`} size="sm" fw={500} c={removed ? "dimmed" : undefined}>
        <MarkedName text={asset.name} />
      </Anchor>
      {removed && showState && (
        <Badge size="xs" color="gray" variant="light" tt="none">
          {t("catalog.state.REMOVED")}
        </Badge>
      )}
    </Group>
  );
}
