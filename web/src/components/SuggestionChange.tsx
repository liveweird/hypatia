import { Anchor, Badge, Group, Stack, Text } from "@mantine/core";
import { IconMinus } from "@tabler/icons-react";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { ClassificationRef } from "../api/assets";
import type { Suggestion, SuggestionAction, SuggestionKind } from "../api/suggestions";
import { RELATION_LABELS, relationOf } from "../utils/assetLinks";
import LabelledText from "./LabelledText";
import MarkedName from "./MarkedName";
import RawText from "./RawText";

const CHANGE_LABELS: Partial<Record<`${SuggestionKind}.${SuggestionAction}`, ParseKeys>> = {
  "DESCRIPTION.SET": "suggestions.change.descriptionSet",
  "DESCRIPTION.CLEAR": "suggestions.change.descriptionClear",
  "ORIGIN.SET": "suggestions.change.originSet",
  "ORIGIN.CLEAR": "suggestions.change.originClear",
  "ORIGIN_NOTE.SET": "suggestions.change.originNoteSet",
  "ORIGIN_NOTE.CLEAR": "suggestions.change.originNoteClear",
  "CLASSIFICATION.ADD": "suggestions.change.classificationAdd",
  "CLASSIFICATION.REMOVE": "suggestions.change.classificationRemove",
  "LINK.ADD": "suggestions.change.linkAdd",
  "LINK.REMOVE": "suggestions.change.linkRemove",
};

/** The value a suggestion would replace, as it is now: the confirmed description, origin or origin note. */
function Now({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const { kind, current } = suggestion;
  if (kind !== "DESCRIPTION" && kind !== "ORIGIN" && kind !== "ORIGIN_NOTE") return null;
  const origin = kind === "ORIGIN" && current.origin ? t(`catalog.origin.${current.origin}`) : null;
  const text = kind === "ORIGIN" ? origin : current.text;
  if (!text) {
    return (
      <Text size="xs" c="dimmed">
        {t("suggestions.now.none")}
      </Text>
    );
  }
  return (
    <LabelledText label={t("suggestions.now.label")}>
      {origin ? (
        <Text size="xs" c="dimmed" span>
          {origin}
        </Text>
      ) : (
        <RawText text={text} size="xs" c="dimmed" miw={0} />
      )}
    </LabelledText>
  );
}

/**
 * The classification a suggestion adds or removes, in its registry colour. One to remove is outlined, struck through and marked with
 * a minus, so that it cannot be taken for one the asset has.
 */
function ClassificationChange({ classification, removing }: { classification: ClassificationRef; removing: boolean }) {
  return (
    <div>
      <Badge
        color={classification.color}
        variant={removing ? "outline" : "light"}
        size="sm"
        tt="none"
        leftSection={removing ? <IconMinus size={12} aria-hidden /> : undefined}
        c={removing ? "var(--mantine-color-text)" : undefined}
        style={removing ? { textDecoration: "line-through" } : undefined}
      >
        <MarkedName text={classification.name} />
      </Badge>
    </div>
  );
}

/** A link to add or remove: how it reads from the asset, where it leads, what the agent says happens to the data, and its note. */
function LinkChange({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const { linkKind, target, transformation, text } = suggestion;
  return (
    <Stack gap={4}>
      <Group gap={6} wrap="wrap">
        {linkKind && (
          <Text size="sm" fw={500}>
            {t(RELATION_LABELS[relationOf(linkKind, true)])}
          </Text>
        )}
        {target ? (
          <Anchor component={RouterLink} to={`/assets/${target.id}`} size="sm" style={{ overflowWrap: "anywhere" }}>
            <MarkedName text={target.path} />
          </Anchor>
        ) : (
          <Text size="sm" c="dimmed" style={{ overflowWrap: "anywhere" }}>
            <MarkedName text={suggestion.suggestedTargetPath ?? ""} /> {t("suggestions.link.gone")}
          </Text>
        )}
        {transformation && (
          <Badge size="sm" color="gray" tt="none">
            {t(`catalog.transformation.${transformation}`)}
          </Badge>
        )}
      </Group>
      {text && (
        <LabelledText label={t("suggestions.link.note")}>
          <RawText text={text} size="xs" miw={0} />
        </LabelledText>
      )}
    </Stack>
  );
}

/**
 * What a suggestion would change, in words: the action, the proposed value exactly as the agent wrote it (`RawText`, never rendered
 * as Markdown) and, below it, what is there now.
 */
export default function SuggestionChange({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const { kind, action } = suggestion;
  const setting = action === "SET";
  return (
    <Stack gap={4}>
      <Text size="xs" fw={600} c="dimmed">
        {t(CHANGE_LABELS[`${kind}.${action}`] ?? `suggestions.kind.${kind}`)}
      </Text>
      {setting && (kind === "DESCRIPTION" || kind === "ORIGIN_NOTE") && suggestion.text !== null && (
        <RawText text={suggestion.text} />
      )}
      {setting && kind === "ORIGIN" && suggestion.origin && <Text size="sm">{t(`catalog.origin.${suggestion.origin}`)}</Text>}
      {kind === "CLASSIFICATION" && suggestion.classification && (
        <ClassificationChange classification={suggestion.classification} removing={action === "REMOVE"} />
      )}
      {kind === "LINK" && <LinkChange suggestion={suggestion} />}
      <Now suggestion={suggestion} />
    </Stack>
  );
}
