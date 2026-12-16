import { Badge, Group } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";

/** The roles a column plays in its table's keys. A primary or unique key is an index already, so that is not said twice. */
export default function KeyMarks({
  column,
}: {
  column: Pick<Asset, "inPrimaryKey" | "inForeignKey" | "inUnique" | "inIndex">;
}) {
  const { t } = useTranslation();
  const marks = [
    column.inPrimaryKey && t("assets.keyMark.primary"),
    column.inForeignKey && t("assets.keyMark.foreign"),
    column.inUnique && t("assets.keyMark.unique"),
    column.inIndex && !column.inPrimaryKey && !column.inUnique && t("assets.keyMark.indexed"),
  ].filter((mark): mark is string => typeof mark === "string");
  if (marks.length === 0) return null;
  return (
    <Group gap={4}>
      {marks.map((mark) => (
        <Badge key={mark} size="xs" variant="outline" color="gray" tt="none" miw="max-content">
          {mark}
        </Badge>
      ))}
    </Group>
  );
}
