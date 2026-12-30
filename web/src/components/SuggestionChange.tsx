import { Anchor, Badge, Group, Stack, Text } from "@mantine/core";
import { IconMinus } from "@tabler/icons-react";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import type { ClassificationRef } from "../api/assets";
import type { Suggestion } from "../api/suggestions";
import type { ToadieReferenceKind } from "../api/toadie";
import { useOwnerEffectWords } from "../hooks/useOwnerEffectWords";
import { changeLabelKey, linkAsItIs } from "../utils/suggestionRules";
import { RELATION_LABELS, relationOf } from "../utils/assetLinks";
import { toadieKeys, toadieTitle } from "../utils/toadieEntity";
import { TOADIE_GROUP_LABELS } from "../utils/toadieKinds";
import LabelledText from "./LabelledText";
import LinkCorrection from "./LinkCorrection";
import MarkedName from "./MarkedName";
import RawText from "./RawText";
import ToadieStateNote from "./ToadieStateNote";

/** Control of the one text of a row that decides it (the suggested description, origin note or note): whether it is open. */
export type TextDisclosure = { open: boolean; onOpenChange: (open: boolean) => void };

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

/**
 * The owner a suggestion sets or takes away. While it waits, "from A to B" with the asset's own owner on the left (none is said in
 * words); once decided the asset's owner is whatever it became, so only what was suggested is shown, as the text kinds do. The
 * contact of the one it sets is below, and then a word where Toadie names another owner. Names and contacts are plain text,
 * wrapped, never Markdown.
 */
function OwnerChange({ suggestion }: { suggestion: Suggestion }) {
  const { t } = useTranslation();
  const none = t("suggestions.owner.none");
  const to = suggestion.owner;
  const waiting = suggestion.status === "PENDING";
  const toadieWords = useOwnerEffectWords(suggestion);
  return (
    <Stack gap={2}>
      {waiting ? (
        <Text size="sm" style={{ overflowWrap: "anywhere" }}>
          {t("suggestions.owner.change", { from: suggestion.current.owner?.name ?? none, to: to?.name ?? none })}
        </Text>
      ) : (
        to && (
          <Text size="sm" style={{ overflowWrap: "anywhere" }}>
            {to.name}
          </Text>
        )
      )}
      {to?.contact && (
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          {to.contact}
        </Text>
      )}
      {toadieWords && (
        <Text size="xs" fw={500} style={{ overflowWrap: "anywhere" }}>
          {toadieWords}
        </Text>
      )}
    </Stack>
  );
}

/**
 * A link to add, correct or remove: how it reads from the asset, where it leads, what the agent says happens to the data, and its
 * note (of a correction, what would differ: `LinkCorrection`; of a removal, the one on the link now, which goes with it). A link
 * is about its source and names its target; `viewpoint` is the asset whose page shows it, and when that is the target the link reads
 * from there ("Referenced by", and the source is where it leads).
 */
function LinkChange({ suggestion, disclosure, viewpoint }: { suggestion: Suggestion; disclosure?: TextDisclosure; viewpoint?: number }) {
  const { t } = useTranslation();
  const { linkKind, transformation, text, action } = suggestion;
  const correcting = action === "CHANGE";
  const noteLost = action === "REMOVE" ? linkAsItIs(suggestion)?.text : null;
  const incoming = viewpoint !== undefined && suggestion.asset.id !== viewpoint && suggestion.target?.id === viewpoint;
  const target = incoming ? suggestion.asset : suggestion.target;
  return (
    <Stack gap={4}>
      <Group gap={6} wrap="wrap">
        {linkKind && (
          <Text size="sm" fw={500}>
            {t(RELATION_LABELS[relationOf(linkKind, !incoming)])}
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
        {transformation && !correcting && (
          <Badge size="sm" color="gray" tt="none">
            {t(`catalog.transformation.${transformation}`)}
          </Badge>
        )}
      </Group>
      {correcting && <LinkCorrection suggestion={suggestion} disclosure={disclosure} />}
      {!correcting && text && (
        <LabelledText label={t("suggestions.link.note")}>
          <RawText text={text} size="xs" miw={0} {...disclosure} />
        </LabelledText>
      )}
      {noteLost && (
        <LabelledText label={t("suggestions.link.noteNow")}>
          <RawText text={noteLost} size="xs" miw={0} {...disclosure} />
        </LabelledText>
      )}
    </Stack>
  );
}

/**
 * A reference to Toadie as words: the relation, the entity's title where there is one worth showing, and its blueprint and
 * identifier. Title and names are another system's or an agent's text: plain, with hidden characters marked.
 */
export function ReferenceName({
  reference,
}: {
  reference: { kind: ToadieReferenceKind; blueprint: string; identifier: string; title: string | null };
}) {
  const { t } = useTranslation();
  const title = toadieTitle(reference);
  const keys = toadieKeys(reference);
  return (
    <Group gap={6} wrap="wrap">
      <Text size="sm" fw={500}>
        {t(TOADIE_GROUP_LABELS[reference.kind])}
      </Text>
      <Text size="sm" style={{ overflowWrap: "anywhere" }}>
        <MarkedName text={title ?? keys} />
      </Text>
      {title !== null && (
        <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
          <MarkedName text={keys} />
        </Text>
      )}
    </Group>
  );
}

/** The names the agent gave the entity, where it goes by others now: a person may know it only by those. Not for another case of a letter, which Toadie does not tell apart. */
function SuggestedAs({ reference }: { reference: NonNullable<Suggestion["reference"]> }) {
  const { t } = useTranslation();
  const { suggestedAs } = reference;
  if (!suggestedAs || toadieKeys(suggestedAs).toLowerCase() === toadieKeys(reference).toLowerCase()) return null;
  return (
    <Text size="xs" c="dimmed" style={{ overflowWrap: "anywhere" }}>
      {t("suggestions.wasAt")} <MarkedName text={toadieKeys(suggestedAs)} />
    </Text>
  );
}

/**
 * A reference to Toadie to add or to remove: the entity, what it was called when suggested, what is wrong with it now, and a note. To add, the note is the agent's,
 * which a dialog that has it in a field leaves out (`addedNote`); to remove, it is the one on the reference now (`current.text`),
 * which goes with it and which a dialog that shows it elsewhere leaves out (`removedNote`). `disclosure` controls whichever it is. `effect` says what an approval would do to the owner.
 */
export function ReferenceChange({
  suggestion,
  disclosure,
  addedNote = true,
  removedNote = true,
  effect = true,
}: {
  suggestion: Suggestion;
  disclosure?: TextDisclosure;
  addedNote?: boolean;
  removedNote?: boolean;
  effect?: boolean;
}) {
  const { t } = useTranslation();
  const ownerWords = useOwnerEffectWords(suggestion);
  const { reference, action, text, current } = suggestion;
  if (!reference) return null;
  return (
    <Stack gap={4}>
      <ReferenceName reference={reference} />
      <SuggestedAs reference={reference} />
      <ToadieStateNote state={reference.toadieState} goneSince={reference.goneSince} bare />
      {reference.toadieState === "NOT_READ" && (
        <Text size="xs" c="dimmed">
          {t("suggestions.reference.notRead")}
        </Text>
      )}
      {action === "ADD" && addedNote && text && (
        <LabelledText label={t("suggestions.link.note")}>
          <RawText text={text} size="xs" miw={0} {...disclosure} />
        </LabelledText>
      )}
      {action === "REMOVE" && removedNote && current.text && (
        <LabelledText label={t("suggestions.reference.noteNow")}>
          <RawText text={current.text} size="xs" miw={0} {...disclosure} />
        </LabelledText>
      )}
      {effect && ownerWords && (
        <Text size="xs" fw={500} style={{ overflowWrap: "anywhere" }}>
          {ownerWords}
        </Text>
      )}
    </Stack>
  );
}

/**
 * What a suggestion would change, in words: the action, the proposed value exactly as the agent wrote it (`RawText`, never rendered
 * as Markdown) and, below it, what is there now.
 */
export default function SuggestionChange({
  suggestion,
  disclosure,
  viewpoint,
}: {
  suggestion: Suggestion;
  disclosure?: TextDisclosure;
  /** The asset whose page shows the suggestion, when that is not the one it is about (the target of a link). */
  viewpoint?: number;
}) {
  const { t } = useTranslation();
  const { kind, action } = suggestion;
  const setting = action === "SET";
  return (
    <Stack gap={4}>
      <Text size="xs" fw={600} c="dimmed">
        {t(changeLabelKey(suggestion))}
      </Text>
      {setting && (kind === "DESCRIPTION" || kind === "ORIGIN_NOTE") && suggestion.text !== null && (
        <RawText text={suggestion.text} {...disclosure} />
      )}
      {setting && kind === "ORIGIN" && suggestion.origin && <Text size="sm">{t(`catalog.origin.${suggestion.origin}`)}</Text>}
      {kind === "CLASSIFICATION" && suggestion.classification && (
        <ClassificationChange classification={suggestion.classification} removing={action === "REMOVE"} />
      )}
      {kind === "OWNER" && <OwnerChange suggestion={suggestion} />}
      {kind === "REFERENCE" && <ReferenceChange suggestion={suggestion} disclosure={disclosure} />}
      {kind === "LINK" && <LinkChange suggestion={suggestion} disclosure={disclosure} viewpoint={viewpoint} />}
      <Now suggestion={suggestion} />
    </Stack>
  );
}
