import { Alert, Anchor, Group, Text } from "@mantine/core";
import { IconChecklist } from "@tabler/icons-react";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset, AssetRef } from "../api/assets";
import { listSuggestions, type SuggestionFilters } from "../api/suggestions";
import { ASSET_SUGGESTION_LIMIT, useAssetSuggestions } from "../hooks/useAssetSuggestions";
import { showSuggestionsBeneath } from "../hooks/useSuggestionFilters";

type Scope = Pick<SuggestionFilters, "tableId" | "schemaId" | "databaseId">;

/** The filter that finds what is about an asset or beneath it, and the words for it: a table and its columns, a schema, a database. */
function scopeOf(asset: Asset): { filter: Scope; words: ParseKeys } | null {
  switch (asset.kind) {
    case "TABLE":
      return { filter: { tableId: asset.id }, words: "suggestions.below.table" };
    case "SCHEMA":
      return { filter: { schemaId: asset.id }, words: "suggestions.below.schema" };
    case "DATABASE":
      return { filter: { databaseId: asset.databaseId }, words: "suggestions.below.database" };
    case "COLUMN":
      return null;
  }
}

/** Whether a suggestion about `subject` is found by the scope of `asset`: the asset itself, or what is in it. */
function within(asset: Asset, subject: AssetRef): boolean {
  if (subject.id === asset.id) return true;
  switch (asset.kind) {
    case "TABLE":
      return subject.tableId === asset.id;
    case "SCHEMA":
      return subject.schemaId === asset.id;
    case "DATABASE":
      return subject.databaseId === asset.databaseId;
    case "COLUMN":
      return false;
  }
}

/**
 * One line under a table, a schema or a database: how many suggestions wait for what is in it, with a link to the list narrowed to
 * it. What waits about the asset itself is the card's, so it is not counted twice; when the card could not list all of its own (more
 * than the limit), the line says nothing and the card's link to the whole list covers the rest. Nothing is said while it is unknown
 * or when it cannot be fetched.
 */
export default function AssetSuggestionsBelow({ asset }: { asset: Asset }) {
  const { t, i18n } = useTranslation();
  const scope = scopeOf(asset);
  const own = useAssetSuggestions(asset);
  const below = useQuery({
    queryKey: ["assets", "suggestionsBelow", asset.id],
    queryFn: () => listSuggestions({ status: "PENDING", ...scope?.filter, page: 1, pageSize: 1, sort: "id" }),
    enabled: scope !== null && asset.state === "ACTIVE",
  });

  // What the card lists is counted by the scope as well when its subject is the asset or within it (a link from one of the
  // columns to the table itself ends here, and is the card's): it is known before anything is said.
  const ownRows = own.data;
  if (scope === null || below.data === undefined || ownRows === undefined || ownRows.total > ASSET_SUGGESTION_LIMIT) return null;
  const count = below.data.total - ownRows.items.filter((row) => within(asset, row.asset)).length;
  if (count <= 0) return null;

  return (
    <Alert color="orange" variant="light" icon={<IconChecklist size={18} />} role="note" py="xs">
      <Group gap="sm">
        <Text size="sm">{t(scope.words, { count, formatted: count.toLocaleString(i18n.language) })}</Text>
        <Anchor component={RouterLink} to="/suggestions" size="sm" fw={600} onClick={() => showSuggestionsBeneath(asset)}>
          {t("suggestions.below.review")}
        </Anchor>
      </Group>
    </Alert>
  );
}
