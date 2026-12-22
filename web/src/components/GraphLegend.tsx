import { Group, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { LINK_KINDS, type LinkKind } from "../api/assets";
import LinkLineSample from "./LinkLineSample";

const HINT: Record<LinkKind, ParseKeys> = {
  REFERENCES: "graph.legend.REFERENCES",
  DERIVED_FROM: "graph.legend.DERIVED_FROM",
  DUPLICATES: "graph.legend.DUPLICATES",
};

/** What each line style means: the kind of link and, for the arrowed ones, the direction. */
export default function GraphLegend() {
  const { t } = useTranslation();
  return (
    <Group gap="md" role="list" aria-label={t("graph.legend.title")}>
      {LINK_KINDS.map((kind) => (
        <Group key={kind} gap={6} wrap="nowrap" role="listitem">
          <LinkLineSample kind={kind} />
          <Text size="xs">{t(`catalog.link.${kind}`)}</Text>
          <Text size="xs" c="dimmed">
            {t(HINT[kind])}
          </Text>
        </Group>
      ))}
    </Group>
  );
}
