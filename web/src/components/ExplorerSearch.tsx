import { Alert, Group, Stack, Text } from "@mantine/core";
import { IconSearchOff } from "@tabler/icons-react";
import { useQueries } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssets, type AssetKind } from "../api/assets";
import { assetPlace } from "../utils/assetPlace";
import { loadErrorMessage } from "../utils/saveError";
import AssetName from "./AssetName";
import EmptyState from "./EmptyState";
import LoadingBlock from "./LoadingBlock";

const KINDS: ReadonlyArray<AssetKind> = ["DATABASE", "SCHEMA", "TABLE", "COLUMN"];
const PER_KIND = 25;

/**
 * Matches of a name search over the whole catalog as one flat list: the API lists one kind at a time, so the four
 * levels are asked for side by side and shown outermost first, each with its place.
 */
export default function ExplorerSearch({ q }: { q: string }) {
  const { t, i18n } = useTranslation();
  const results = useQueries({
    queries: KINDS.map((kind) => ({
      queryKey: ["assets", "explorerSearch", kind, q],
      queryFn: () => listAssets({ page: 1, pageSize: PER_KIND, sort: "name", kind, q }),
    })),
  });
  const pending = results.some((result) => result.isPending);
  const failed = results.find((result) => result.isError);
  const items = results.flatMap((result) => result.data?.items ?? []);
  const total = results.reduce((sum, result) => sum + (result.data?.total ?? 0), 0);

  if (pending) return <LoadingBlock />;
  return (
    <Stack gap="xs">
      {failed && (
        <Alert color="red" variant="light" title={t("assets.loadFailed")}>
          {loadErrorMessage(failed.error, t)}
        </Alert>
      )}
      {items.length === 0 && !failed ? (
        <EmptyState icon={IconSearchOff} label={t("assets.explorer.noMatches")} />
      ) : (
        <ul style={{ listStyle: "none", margin: 0, padding: 0 }} aria-label={t("assets.explorer.matches")}>
          {items.map((asset) => (
            <li key={asset.id}>
              <Group gap="sm" wrap="nowrap" py={4}>
                <AssetName asset={asset} />
                <Text size="sm" c="dimmed">
                  {assetPlace(asset)}
                </Text>
                {asset.kind === "COLUMN" && asset.dataType && (
                  <Text size="xs" c="dimmed" ff="monospace">
                    {asset.dataType}
                  </Text>
                )}
              </Group>
            </li>
          ))}
        </ul>
      )}
      {total > items.length && (
        <Text size="sm" c="dimmed">
          {t("assets.explorer.refine", { shown: items.length.toLocaleString(i18n.language), total: total.toLocaleString(i18n.language) })}
        </Text>
      )}
    </Stack>
  );
}
