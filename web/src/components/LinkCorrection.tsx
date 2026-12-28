import { Text } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { LinkTransformation } from "../api/assets";
import type { Suggestion } from "../api/suggestions";
import { linkAsItIs } from "../utils/suggestionRules";
import LabelledText from "./LabelledText";
import LinkNoteValue from "./LinkNoteValue";
import type { TextDisclosure } from "./SuggestionChange";

/**
 * What a correction would make a link say. While it waits and the link can be read, only what differs: the transformation from one
 * value to the other, the note with the one it replaces beneath. Without that (`linkAsItIs`) the values suggested, and for a decided
 * one, as for a text, what is there now beneath where that is something else; nothing is called the value before. The disclosure is
 * the row's, for what decides it (`decidingText`): the note suggested and the note it replaces or deletes open and close together.
 */
export default function LinkCorrection({ suggestion, disclosure }: { suggestion: Suggestion; disclosure?: TextDisclosure }) {
  const { t } = useTranslation();
  const { status, linkKind, text, transformation, current } = suggestion;
  const before = linkAsItIs(suggestion);
  // Only a derived link says what happens to the data.
  const lineage = linkKind === "DERIVED_FROM";
  const words = (value: LinkTransformation | null) =>
    value ? t(`catalog.transformation.${value}`) : t("assets.links.transformationNone");
  const transformed = lineage && (before === null || before.transformation !== transformation);
  const noted = before === null || before.text !== text;
  // Of a decided one only what is there is said: an empty value may be a link that is gone.
  const decided = status !== "PENDING";
  const laterTransformation = decided && current.transformation !== transformation ? current.transformation : null;
  const laterNote = decided && current.text !== text ? current.text : null;
  const noteNow = before ? before.text : laterNote;

  if (!transformed && !noted) {
    return (
      <Text size="xs" c="dimmed">
        {t("suggestions.correction.unchanged")}
      </Text>
    );
  }
  return (
    <>
      {transformed &&
        (before ? (
          <Text size="sm">
            {t("suggestions.correction.transformation", { from: words(before.transformation), to: words(transformation) })}
          </Text>
        ) : (
          <LabelledText label={t("suggestions.correction.transformationLabel")}>
            <Text size="xs" span>
              {words(transformation)}
            </Text>
          </LabelledText>
        ))}
      {laterTransformation && (
        <LabelledText label={t("suggestions.now.label")}>
          <Text size="xs" c="dimmed" span>
            {words(laterTransformation)}
          </Text>
        </LabelledText>
      )}
      {noted && (
        <>
          <LabelledText label={t("suggestions.link.note")}>
            <LinkNoteValue note={text} size="xs" disclosure={disclosure} />
          </LabelledText>
          {(before !== null || laterNote !== null) && (
            <LabelledText label={t("suggestions.now.label")}>
              <LinkNoteValue note={noteNow} size="xs" c="dimmed" disclosure={before ? disclosure : undefined} />
            </LabelledText>
          )}
        </>
      )}
    </>
  );
}
