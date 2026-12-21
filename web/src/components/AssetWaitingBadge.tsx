import { Badge, VisuallyHidden } from "@mantine/core";
import { IconChecklist } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { Asset } from "../api/assets";
import { showSuggestionsBeneath, showSuggestionsOf } from "../hooks/useSuggestionFilters";
import classes from "../theme.module.css";

/**
 * "3 suggested" on a table or column that has suggestions waiting, a link to the list of suggestions narrowed to it (every other
 * remembered filter forgotten, so the list's total is the number on the badge). It says how many, never what: nothing of a
 * suggestion is shown beside confirmed metadata, and the orange is the colour of "waiting for a person" in the navigation too.
 */
export default function AssetWaitingBadge({ asset, count }: { asset: Pick<Asset, "kind" | "id" | "path" | "name" | "databaseId">; count: number }) {
  const { t, i18n } = useTranslation();
  return (
    <Badge
      component={RouterLink}
      to="/suggestions"
      onClick={() => (asset.kind === "TABLE" ? showSuggestionsBeneath(asset) : showSuggestionsOf(asset))}
      color="orange"
      size="sm"
      tt="none"
      leftSection={<IconChecklist size={12} aria-hidden />}
      className={classes.badgeLink}
    >
      {t("assets.waiting.badge", { count, formatted: count.toLocaleString(i18n.language) })}
      <VisuallyHidden>
        {" "}
        {t("assets.waiting.review", { name: asset.name })}
      </VisuallyHidden>
    </Badge>
  );
}
