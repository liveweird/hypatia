import { Group, Text } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { LINK_STYLE } from "../utils/catalogGraph";
import { LINK_KINDS, type LinkKind } from "../api/assets";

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
      {LINK_KINDS.map((kind) => {
        const look = LINK_STYLE[kind];
        return (
          <Group key={kind} gap={6} wrap="nowrap" role="listitem">
            <svg width={32} height={10} aria-hidden="true" style={{ flexShrink: 0 }}>
              <line x1={0} y1={5} x2={look.arrow ? 26 : 32} y2={5} strokeWidth={1.5} style={{ stroke: look.stroke }} strokeDasharray={look.dash} />
              {look.arrow && <polygon points="24,1 32,5 24,9" style={{ fill: look.stroke }} />}
            </svg>
            <Text size="xs">{t(`catalog.link.${kind}`)}</Text>
            <Text size="xs" c="dimmed">
              {t(HINT[kind])}
            </Text>
          </Group>
        );
      })}
    </Group>
  );
}
