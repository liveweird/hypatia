import { Badge, Group, Tooltip } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { ClassificationRef } from "../api/assets";

/**
 * An asset's classifications as badges in their registry colour. The asset's own are filled tints; those it only
 * inherits, or (for a table) collects from its columns, are outlined and say so in a tooltip.
 */
export default function ClassificationBadges({
  own,
  inherited = [],
  fromColumns = [],
}: {
  own: ReadonlyArray<ClassificationRef>;
  inherited?: ReadonlyArray<ClassificationRef>;
  fromColumns?: ReadonlyArray<ClassificationRef>;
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
        <Tooltip key={c.id} label={hint}>
          <Badge color={c.color} variant="outline" size="sm" tt="none">
            {c.name}
          </Badge>
        </Tooltip>
      ))}
    </Group>
  );
}
