import { Badge, Group } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ClassificationRef } from "../api/assets";
import HintedBadge from "./HintedBadge";

/**
 * An asset's classifications as badges in their registry colour. The asset's own are filled tints; those it only
 * inherits, or (for a table) collects from its columns, are outlined and say so as a hint that the keyboard and a tap reach too. In
 * a list of many rows (`tabStops={false}`) the hint is no tab stop of every row: it stays a tooltip for the pointer and a tap, and
 * text for a screen reader; the asset's own page has the badges with the stops.
 */
export default function ClassificationBadges({
  own,
  inherited = [],
  fromColumns = [],
  tabStops = true,
}: {
  own: ReadonlyArray<ClassificationRef>;
  inherited?: ReadonlyArray<ClassificationRef>;
  fromColumns?: ReadonlyArray<ClassificationRef>;
  tabStops?: boolean;
}) {
  const { t } = useTranslation();
  const ownIds = new Set(own.map((c) => c.id));
  const outlined = [
    ...inherited.map((c) => ({ c, hint: t("catalog.classification.inherited") })),
    ...fromColumns.map((c) => ({ c, hint: t("catalog.classification.fromColumns") })),
  ].filter(({ c }, index, all) => !ownIds.has(c.id) && all.findIndex((other) => other.c.id === c.id) === index);
  if (own.length === 0 && outlined.length === 0) return null;
  return (
    <Group gap={4}>
      {own.map((c) => (
        <Badge key={c.id} color={c.color} size="sm" tt="none">
          {c.name}
        </Badge>
      ))}
      {outlined.map(({ c, hint }) => (
        <HintedBadge key={c.id} color={c.color} variant="outline" size="sm" label={c.name} hint={hint} tabStop={tabStops} />
      ))}
    </Group>
  );
}
