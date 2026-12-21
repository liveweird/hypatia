import { Anchor, Group, Stack, Text } from "@mantine/core";
import { Link } from "react-router-dom";
import { useTranslation } from "react-i18next";
import type { Graph, SuggestedGraphLine } from "../api/graph";
import { nodeLabel, SUGGESTED_SIGN } from "../utils/catalogGraph";
import { suggestedLinksLink } from "../utils/viewLinks";

/**
 * The suggested lines of the graph as a list: the way to them by keyboard and screen reader (the lines on the canvas cannot be
 * reached by either). Each is a link to the suggestions behind it; nothing is decided here, and what was suggested is not told.
 */
export default function GraphSuggestedLinks({ graph, lines }: { graph: Graph; lines: ReadonlyArray<SuggestedGraphLine> }) {
  const { t } = useTranslation();
  const names = new Map(graph.nodes.map((node) => [node.id, nodeLabel(node)]));
  const shown = lines.filter((line) => names.has(line.sourceId) && names.has(line.targetId));
  if (shown.length === 0) return null;
  return (
    <Stack gap={4} component="section" aria-label={t("graph.suggested.title")}>
      <Text size="sm" fw={600}>
        {t("graph.suggested.title")}
      </Text>
      <Text size="xs" c="dimmed">
        {t("graph.suggested.hint")}
      </Text>
      <Stack gap={2} component="ul" m={0} p={0} style={{ listStyle: "none", maxHeight: 220, overflowY: "auto" }}>
        {shown.map((line) => (
          <li key={`${line.kind}:${line.action}:${line.sourceId}:${line.targetId}`}>
            <Group gap={6} wrap="nowrap">
              <Text size="xs" component="span" aria-hidden="true" w={14} ta="center" fw={700}>
                {SUGGESTED_SIGN[line.action]}
              </Text>
              <Anchor component={Link} to={suggestedLinksLink(line)} size="xs">
                {t("graph.suggested.line", {
                  from: names.get(line.sourceId),
                  to: names.get(line.targetId),
                  kind: t(`catalog.link.${line.kind}`),
                  action: t(`graph.suggested.${line.action}`),
                  count: line.count,
                })}
              </Anchor>
            </Group>
          </li>
        ))}
      </Stack>
    </Stack>
  );
}
