import { useState, type ReactNode } from "react";
import { Alert, Badge, Button, Group, Loader, Modal, Select, Stack, Text, Textarea } from "@mantine/core";
import { useMutation, useQuery, useQueryClient } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import {
  DATA_ORIGINS,
  LINK_TRANSFORMATIONS,
  getAsset,
  listAssetLinks,
  type Asset,
  type DataOrigin,
  type Link,
  type LinkTransformation,
} from "../api/assets";
import { ApiError } from "../api/http";
import { listToadieReferences, type ToadieReference } from "../api/toadie";
import { approveSuggestion, listSuggestions, type Suggestion, type SuggestionApproveOneRequest } from "../api/suggestions";
import { useOwnerEffectWords } from "../hooks/useOwnerEffectWords";
import { useOwners } from "../hooks/useOwners";
import { SUGGESTIONS_KEY } from "../hooks/usePendingSuggestionCount";
import { relationOf, RELATION_LABELS } from "../utils/assetLinks";
import { ASSET_DESCRIPTION_MAX, ORIGIN_NOTE_MAX, TOADIE_NOTE_MAX } from "../utils/limits";
import { isDatabaseBusy, saveErrorMessage } from "../utils/saveError";
import { canForce, changeLabelKey, conditionHintKey, linkAsItIs } from "../utils/suggestionRules";
import { refreshAfterDecision } from "../utils/suggestionInvalidation";
import { formatDateTime } from "../utils/relativeTime";
import { hiddenCharacters, withoutHidden } from "../utils/visibleText";
import { showSuccessToast } from "../utils/toast";
import LabelledText from "./LabelledText";
import LinkNoteValue from "./LinkNoteValue";
import MarkedName from "./MarkedName";
import MarkedText from "./MarkedText";
import RawText from "./RawText";
import { ReferenceChange, ReferenceName } from "./SuggestionChange";
import ToadieStateNote from "./ToadieStateNote";
import SuggestionConditionBadge from "./SuggestionConditionBadge";

/** The problem types of a `409` of approving one, as words. The conditions are said with their own explanations. */
const CONFLICTS: Record<string, ParseKeys> = {
  "urn:hypatia:suggestion-not-pending": "suggestions.approve.error.notPending",
  "urn:hypatia:suggestion-revision-changed": "suggestions.approve.error.revisionChanged",
  "urn:hypatia:suggestion-condition-changed": "suggestions.approve.error.conditionChanged",
  "urn:hypatia:suggestion-classification-gone": "suggestions.approve.error.classificationGone",
  "urn:hypatia:suggestion-owner-gone": "suggestions.approve.error.ownerGone",
  "urn:hypatia:suggestion-link-gone": "suggestions.conditionHint.LINK_GONE",
  "urn:hypatia:suggestion-limit": "suggestions.approve.error.limit",
  "urn:hypatia:suggestion-already-so": "suggestions.approve.error.alreadySo",
  "urn:hypatia:suggestion-changed-since": "suggestions.conditionHint.CHANGED_SINCE",
  "urn:hypatia:suggestion-rejected-before": "suggestions.conditionHint.REJECTED_BEFORE",
  "urn:hypatia:suggestion-rival": "suggestions.conditionHint.RIVAL",
  "urn:hypatia:suggestion-asset-removed": "suggestions.conditionHint.ASSET_REMOVED",
};

/** `references`: for a suggestion about one, the asset's OWN references to Toadie; else empty. */
type Fresh = { gone: false; asset: Asset; row: Suggestion; link: Link | null; references: ToadieReference[] } | { gone: true };

const PAGE_SIZE = 100;

/** The suggestion as it waits now, looking through every page of what waits on its asset; null when it does not wait any more. */
async function findWaiting(suggestion: Suggestion): Promise<Suggestion | null> {
  for (let page = 1; ; page++) {
    const result = await listSuggestions({ status: "PENDING", assetId: suggestion.asset.id, page, pageSize: PAGE_SIZE, sort: "id" });
    const found = result.items.find((row) => row.id === suggestion.id);
    if (found) return found;
    if (result.items.length === 0 || page * PAGE_SIZE >= result.total) return null;
  }
}

/**
 * The link a suggestion to add one is about, among those of its source: one of that kind to that target. The link of a correction
 * or a removal is not looked for here: what it says is in the suggestion itself (`current`), also where the source has more links
 * than the list of them returns.
 */
function linkOf({ linkKind, target }: Suggestion, links: ReadonlyArray<Link>): Link | null {
  return links.find((link) => link.kind === linkKind && link.target.id === target?.id) ?? null;
}

/** Whether a suggestion takes words off a link that is there, a correction or a removal: forcing one says which words were seen. */
function writesOverLink({ kind, action }: Suggestion): boolean {
  return kind === "LINK" && action !== "ADD";
}

/**
 * What the list does not know any more: the suggestion with its condition, its `conditionStamp` and `current` now (the server
 * reads them together, so the link of a correction or a removal shown and sent as seen is of one moment), the asset as it is
 * now, for a link to add that link, and for a reference to Toadie the references the asset has of its own. The suggestion is
 * read FIRST, so that nothing shown beside it is older than the stamp: what changes in between is refused, not passed unseen.
 * A suggestion that is not among what waits is `gone`, never the stale row of the list.
 */
async function readFresh(suggestion: Suggestion): Promise<Fresh> {
  const row = await findWaiting(suggestion);
  if (!row) return { gone: true };
  const [detail, links, references] = await Promise.all([
    getAsset(suggestion.asset.id),
    suggestion.kind === "LINK" && suggestion.action === "ADD" ? listAssetLinks(suggestion.asset.id) : Promise.resolve(null),
    suggestion.kind === "REFERENCE" ? listToadieReferences(suggestion.asset.id) : Promise.resolve(null),
  ]);
  return {
    gone: false,
    asset: detail.asset,
    row,
    link: links ? linkOf(row, links.items) : null,
    references: references?.items.filter((reference) => !reference.inherited) ?? [],
  };
}

function Block({ title, children }: { title: string; children: ReactNode }) {
  return (
    <Stack gap={2}>
      <Text size="xs" fw={600} c="dimmed">
        {title}
      </Text>
      {children}
    </Stack>
  );
}

/** What a link says or would say, that a correction or a removal is about: the transformation (of a derived link only) and the note. */
function LinkValues({
  kind,
  transformation,
  note,
}: {
  kind: Suggestion["linkKind"];
  transformation: LinkTransformation | null;
  note: string | null;
}) {
  const { t } = useTranslation();
  return (
    <Stack gap={4}>
      {kind === "DERIVED_FROM" && (
        <LabelledText label={t("suggestions.correction.transformationLabel")}>
          <Text size="sm" span>
            {transformation ? t(`catalog.transformation.${transformation}`) : t("assets.links.transformationNone")}
          </Text>
        </LabelledText>
      )}
      <LabelledText label={t("suggestions.link.note")}>
        <LinkNoteValue note={note} size="sm" />
      </LabelledText>
    </Stack>
  );
}

/**
 * For a reference to remove, that reference as it is on the asset now; for one to add, what the asset already says about Toadie
 * itself, so that a second entity of the same kind does not go unseen.
 */
function ReferencesNow({ row, references }: { row: Suggestion; references: ReadonlyArray<ToadieReference> }) {
  const { t } = useTranslation();
  if (row.action === "REMOVE") {
    const found = references.find((reference) => reference.id === row.reference?.referenceId);
    if (!found) return <Text size="sm">{t("suggestions.approve.noSuchReference")}</Text>;
    return (
      <Stack gap={4}>
        <ReferenceName reference={found} />
        <ToadieStateNote state={found.toadieState} goneSince={found.goneSince} />
        <LabelledText label={t("suggestions.reference.noteNow")}>
          <LinkNoteValue note={found.note} size="sm" />
        </LabelledText>
      </Stack>
    );
  }
  if (references.length === 0) {
    return (
      <Text size="sm" c="dimmed">
        {t("suggestions.approve.noReferences")}
      </Text>
    );
  }
  return (
    <Stack gap={4}>
      {references.map((reference) => (
        <Stack key={reference.id} gap={2}>
          <ReferenceName reference={reference} />
          {/* Only what is not current is said, so that one that is gone is not taken for one the addition would stand beside. */}
          <ToadieStateNote state={reference.toadieState} goneSince={reference.goneSince} />
          {reference.toadieState === "NOT_READ" && (
            <Text size="xs" c="dimmed">
              {t("suggestions.reference.notRead")}
            </Text>
          )}
        </Stack>
      ))}
    </Stack>
  );
}

/** The field the suggestion is about, as it is now. */
function Now({ fresh }: { fresh: Extract<Fresh, { gone: false }> }) {
  const { t } = useTranslation();
  const { asset, row, link, references } = fresh;
  const none = (
    <Text size="sm" c="dimmed">
      {t("suggestions.approve.nothing")}
    </Text>
  );
  switch (row.kind) {
    case "DESCRIPTION":
      return asset.description ? <RawText text={asset.description} /> : none;
    case "ORIGIN_NOTE":
      return asset.originNote ? <RawText text={asset.originNote} /> : none;
    case "ORIGIN":
      return asset.origin ? <Text size="sm">{t(`catalog.origin.${asset.origin}`)}</Text> : none;
    case "CLASSIFICATION":
      return asset.classifications.length > 0 ? (
        <Group gap={4}>
          {asset.classifications.map((c) => (
            <Badge key={c.id} color={c.color} size="sm" tt="none" variant="light">
              <MarkedName text={c.name} />
            </Badge>
          ))}
        </Group>
      ) : (
        none
      );
    case "OWNER":
      return asset.owner ? <Text size="sm">{asset.owner.name}</Text> : none;
    case "REFERENCE":
      return <ReferencesNow row={row} references={references} />;
    case "LINK": {
      const noSuchLink = <Text size="sm">{t("suggestions.approve.noSuchLink")}</Text>;
      if (writesOverLink(row)) {
        const before = linkAsItIs(row);
        if (before) return <LinkValues kind={row.linkKind} transformation={before.transformation} note={before.text} />;
        // Under a removed end two empty values may be an empty link or none: neither is claimed.
        return row.condition === "ASSET_REMOVED" ? none : noSuchLink;
      }
      if (!link) return noSuchLink;
      return (
        <Text size="sm">
          {t("suggestions.approve.linkExists")}
          {link.transformation ? ` ${t(`catalog.transformation.${link.transformation}`)}` : ""}
        </Text>
      );
    }
  }
}

/**
 * A correction whose transformation was edited so that the link would stay as it is: the approval writes nothing, and an approved
 * suggestion is not a refused one, which the agent would make again.
 */
function NothingToWrite({
  suggestion,
  current,
  transformation,
}: {
  suggestion: Suggestion;
  current: Suggestion["current"];
  transformation: LinkTransformation | null;
}) {
  const { t } = useTranslation();
  const edited = transformation !== suggestion.transformation;
  if (suggestion.action !== "CHANGE" || !edited || current.text !== suggestion.text || current.transformation !== transformation) return null;
  return (
    <Alert color="orange" variant="light" py="xs">
      {t("suggestions.approve.editChangesNothing")}
    </Alert>
  );
}

/** What the person is about to put there: the value as the agent wrote it, or the one they typed, or the clearing. */
function Replacement({
  row,
  text,
  origin,
  transformation,
  owner,
  note = true,
}: {
  row: Suggestion;
  text: string;
  origin: DataOrigin | null;
  transformation: LinkTransformation | null;
  owner: string | null;
  /** Off where the note of a reference is in the field beneath. */
  note?: boolean;
}) {
  const { t } = useTranslation();
  if (row.action === "CLEAR") return <Text size="sm">{t("suggestions.approve.clears")}</Text>;
  switch (row.kind) {
    case "DESCRIPTION":
    case "ORIGIN_NOTE":
      return <RawText text={text} />;
    case "ORIGIN":
      return <Text size="sm">{origin ? t(`catalog.origin.${origin}`) : ""}</Text>;
    case "CLASSIFICATION":
      return (
        <Text size="sm">
          {t(row.action === "ADD" ? "suggestions.approve.adds" : "suggestions.approve.removes")}{" "}
          {row.classification && <MarkedName text={row.classification.name} />}
        </Text>
      );
    case "OWNER":
      return <OwnerName id={owner} fallback={row.owner?.name ?? ""} />;
    case "REFERENCE":
      return (
        <>
          <Text size="sm">{t(changeLabelKey(row))}</Text>
          <ReferenceChange suggestion={row} addedNote={note} removedNote={false} effect={false} />
        </>
      );
    case "LINK":
      return (
        <>
          <Text size="sm">
            {t(changeLabelKey(row))}
            {row.linkKind && `: ${t(RELATION_LABELS[relationOf(row.linkKind, true)])} `}
            {row.target ? <MarkedName text={row.target.path} /> : <MarkedName text={row.suggestedTargetPath ?? ""} />}
            {transformation && row.action !== "CHANGE" && ` (${t(`catalog.transformation.${transformation}`)})`}
          </Text>
          {row.action === "CHANGE" && <LinkValues kind={row.linkKind} transformation={transformation} note={row.text} />}
        </>
      );
  }
}

/** The name of the owner with this id, from the shared list of owners; the suggested one's own name until the list is there. */
function OwnerName({ id, fallback }: { id: string | null; fallback: string }) {
  const owners = useOwners();
  const name = owners.data?.find((o) => String(o.id) === id)?.name ?? fallback;
  return (
    <Text size="sm" style={{ overflowWrap: "anywhere" }}>
      {name}
    </Text>
  );
}

/**
 * The warning about the owner: what approving a reference would do to it, or that Toadie names another one than the one that is
 * about to be set, which is the one `picked` here when it is being edited; nothing where there is nothing to say.
 */
function OwnerNotice({ row, editing, picked }: { row: Suggestion; editing: boolean; picked: string | null }) {
  const words = useOwnerEffectWords(row, editing && picked !== null ? Number(picked) : undefined);
  if (!words) return null;
  return (
    <Alert color="orange" variant="light" py="xs">
      {words}
    </Alert>
  );
}

/** Whether there is nothing to do but reject: what no `force` passes. */
function isBlocked(row: Suggestion): boolean {
  switch (row.condition) {
    case "CLASSIFICATION_GONE":
    case "OWNER_GONE":
    case "LINK_GONE":
    case null:
      return true;
    default:
      return row.condition === "ASSET_REMOVED" && !canForce(row);
  }
}

/**
 * The body of the approval: the person's changes and the revision of the read, `force` when the condition asks for it, with `force`
 * the `conditionStamp` of the same read (the server refuses when it would pass over something that came up since), and with a
 * forced correction or removal of a link the link as the dialog showed it (`linkSeen`, from the same `current` of the same read):
 * editing a link moves no revision, so the server compares this with the link and refuses when somebody wrote on it since. Neither
 * is sent in any other case.
 */
function requestOf(
  changes: Partial<SuggestionApproveOneRequest>,
  revision: number,
  force: boolean,
  row: Suggestion,
): Partial<SuggestionApproveOneRequest> {
  if (!force) return { ...changes, revision };
  const forced = { ...changes, revision, force, conditionStamp: row.conditionStamp };
  if (!writesOverLink(row)) return forced;
  return { ...forced, linkSeen: { text: row.current.text, transformation: row.current.transformation } };
}

/** What a person changed in the agent's origin, owner or transformation: only what differs from what the agent suggested. */
function changesOf(
  suggestion: Suggestion,
  { origin, transformation, owner }: { origin: DataOrigin | null; transformation: LinkTransformation | null; owner: string | null },
): Partial<SuggestionApproveOneRequest> {
  switch (suggestion.kind) {
    case "ORIGIN":
      return origin !== null && origin !== suggestion.origin ? { origin } : {};
    case "OWNER":
      return owner !== null && owner !== String(suggestion.owner?.id) ? { ownerId: Number(owner) } : {};
    case "LINK":
      return transformation !== null && transformation !== suggestion.transformation ? { transformation } : {};
    default:
      return {};
  }
}

/** The owner an approval would set, picked from the shared list of owners; the suggested one is there before the list is. */
function OwnerEditor({ suggestion, value, onChange }: { suggestion: Suggestion; value: string | null; onChange: (id: string | null) => void }) {
  const { t } = useTranslation();
  const owners = useOwners();
  return (
    <Select
      label={t("suggestions.approve.ownerLabel")}
      data={(owners.data ?? (suggestion.owner ? [suggestion.owner] : [])).map((o) => ({ value: String(o.id), label: o.name }))}
      value={value}
      onChange={onChange}
      disabled={owners.data === undefined}
      searchable
      allowDeselect={false}
      error={owners.isError ? t("assets.owner.loadFailed") : undefined}
    />
  );
}

/** What stands in the way of approving it plainly, as the fresh read has it; for an earlier rejection, who, when and why. */
function ConditionNotice({ row, blocked }: { row: Suggestion; blocked: boolean }) {
  const { t, i18n } = useTranslation();
  if (!row.condition || row.condition === "OK") return null;
  const earlier = row.condition === "REJECTED_BEFORE" ? row.earlierRejection : null;
  return (
    <Alert color={blocked ? "red" : "orange"} variant="light" title={<SuggestionConditionBadge condition={row.condition} kind={row.kind} />}>
      <Stack gap={4}>
        <Text size="sm">{t(conditionHintKey(row, row.condition))}</Text>
        {earlier && (
          <Text size="sm">
            {t("suggestions.earlier.label", { name: earlier.rejectedByName })} {formatDateTime(earlier.rejectedAt, i18n.language)}.{" "}
            {earlier.reason ? (
              <>
                {t("suggestions.decision.reason")} <MarkedText text={earlier.reason} />
              </>
            ) : (
              t("suggestions.decision.noReason")
            )}
          </Text>
        )}
        {blocked && <Text size="sm">{t("suggestions.approve.cannot")}</Text>}
      </Stack>
    </Alert>
  );
}

/** What the field of each kind of text is called and holds. Only the note of a reference may be left empty. */
const TEXT_FIELDS = {
  DESCRIPTION: { label: "suggestions.approve.replacement", hint: "suggestions.approve.rawHint", max: ASSET_DESCRIPTION_MAX },
  ORIGIN_NOTE: { label: "suggestions.approve.replacement", hint: "suggestions.approve.rawHint", max: ORIGIN_NOTE_MAX },
  REFERENCE: { label: "suggestions.approve.referenceNote", hint: "suggestions.approve.referenceNoteHint", max: TOADIE_NOTE_MAX },
} as const;

type TextKind = keyof typeof TEXT_FIELDS;

/** The kind of the text a person may change before approving; null where the suggestion has none. */
function textKindOf({ kind, action }: Suggestion): TextKind | null {
  if (kind === "DESCRIPTION" || kind === "ORIGIN_NOTE") return kind;
  return kind === "REFERENCE" && action === "ADD" ? kind : null;
}

/** What would be sent for what is in the field: a blank note of a reference is no note, the empty string. */
function textValue(kind: TextKind, text: string): string {
  return kind === "REFERENCE" && text.trim() === "" ? "" : text;
}

/** The text field: the agent's own text, the characters in it that cannot be seen, and an offer to take them out. */
function TextEditor({ kind, text, blank, onChange }: { kind: TextKind; text: string; blank: boolean; onChange: (text: string) => void }) {
  const { t } = useTranslation();
  const field = TEXT_FIELDS[kind];
  const hidden = hiddenCharacters(text);
  return (
    <Stack gap="xs">
      <Textarea
        label={t(field.label)}
        description={t(field.hint)}
        placeholder={kind === "REFERENCE" ? t("suggestions.correction.noNote") : undefined}
        value={text}
        onChange={(event) => onChange(event.currentTarget.value)}
        autosize
        minRows={3}
        maxRows={12}
        maxLength={field.max}
        error={blank ? t("suggestions.approve.blank") : undefined}
        data-autofocus
      />
      {hidden.length > 0 && (
        <Alert color="orange" variant="light" py="xs" title={t("suggestions.approve.hiddenTitle", { count: hidden.reduce((sum, h) => sum + h.count, 0) })}>
          <Group gap="xs" align="center">
            {hidden.map(({ code, count }) => (
              <Group key={code} gap={4} wrap="nowrap">
                <MarkedText text={String.fromCodePoint(Number.parseInt(code.slice(2), 16))} />
                {count > 1 && <Text size="xs">×{count}</Text>}
              </Group>
            ))}
            <Button size="compact-xs" variant="default" onClick={() => onChange(withoutHidden(text))}>
              {t("suggestions.approve.removeHidden")}
            </Button>
          </Group>
        </Alert>
      )}
    </Stack>
  );
}

/**
 * A text being changed before it is approved: the field, for a reference under what is added, and the word that another note
 * cannot be set on a reference that is there already (`noteNotSet`).
 */
function TextChange({
  kind,
  row,
  text,
  blank,
  noteNotSet,
  onChange,
}: {
  kind: TextKind;
  row: Suggestion;
  text: string;
  blank: boolean;
  noteNotSet: boolean;
  onChange: (text: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <>
      {kind === "REFERENCE" && (
        <Block title={t("suggestions.approve.replacement")}>
          <Replacement row={row} text={text} origin={null} transformation={null} owner={null} note={false} />
        </Block>
      )}
      <TextEditor kind={kind} text={text} blank={blank} onChange={onChange} />
      {noteNotSet && (
        <Alert color="orange" variant="light" py="xs">
          {t("suggestions.approve.noteNotSet")}
        </Alert>
      )}
    </>
  );
}

/**
 * One suggestion approved by a person who has seen what is there: "Approve anyway" over what bulk approval skips, or "Edit and
 * approve" with another value. What is there now is read fresh (never taken from the list), and what is sent is the revision of
 * that read, `force` only when the fresh condition asks for it, and only what the person changed. A `409` says what changed and
 * offers to look again. Mounted while it is open.
 */
export default function SuggestionApproveModal({
  suggestion,
  mode,
  onClose,
}: {
  suggestion: Suggestion;
  mode: "force" | "edit";
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const [text, setText] = useState(suggestion.text ?? "");
  const [origin, setOrigin] = useState<DataOrigin | null>(suggestion.origin);
  const [transformation, setTransformation] = useState<LinkTransformation | null>(suggestion.transformation);
  const [owner, setOwner] = useState<string | null>(suggestion.owner ? String(suggestion.owner.id) : null);
  const fresh = useQuery({
    queryKey: [SUGGESTIONS_KEY, "fresh", suggestion.id],
    queryFn: () => readFresh(suggestion),
    staleTime: 0,
    gcTime: 0,
    refetchOnWindowFocus: false,
    retry: false,
  });

  const editing = mode === "edit";
  const textKind = editing ? textKindOf(suggestion) : null;
  const value = textKind ? textValue(textKind, text) : "";
  const changes = {
    // Compared trimmed, as the server does: a space at an end is no other text. A real edit is sent as it was typed.
    ...(textKind && value.trim() !== (suggestion.text ?? "") ? { text: value } : {}),
    ...(editing ? changesOf(suggestion, { origin, transformation, owner }) : {}),
  };
  const edited = Object.keys(changes).length > 0;
  const live = fresh.data && !fresh.data.gone ? fresh.data : null;
  const row = live?.row ?? suggestion;
  // A reference that is there already keeps its note: approving writes nothing, so another note can only be refused.
  const noteNotSet = row.kind === "REFERENCE" && row.condition === "ALREADY_SO" && edited;
  // A person approves over what bulk approval skips, and an edit over an agent's value that is already so replaces what somebody typed.
  const force = canForce(row) || (row.condition === "ALREADY_SO" && edited && !noteNotSet);
  const blocked = isBlocked(row);
  const blankText = textKind !== null && textKind !== "REFERENCE" && text.trim() === "";

  const approve = useMutation({
    mutationFn: () => {
      if (!live) throw new Error("unread");
      return approveSuggestion(suggestion.id, requestOf(changes, live.asset.revision, force, row));
    },
    onError: (failure) => {
      if (isNoLongerWaiting(failure)) void queryClient.invalidateQueries({ queryKey: [SUGGESTIONS_KEY] });
    },
    onSuccess: async () => {
      showSuccessToast(t("suggestions.approve.done"));
      await refreshAfterDecision(queryClient);
      onClose();
    },
  });
  const lookAgain = () => {
    approve.reset();
    void fresh.refetch();
  };
  const problem = approve.error;
  const conflict = problem instanceof ApiError && problem.status === 409 && !isDatabaseBusy(problem);
  // Somebody decided it first (or it is deleted): it waits no more, and there is nothing left to do but close.
  const gone = fresh.data?.gone === true || isNoLongerWaiting(problem);
  const busy = approve.isPending;

  return (
    <Modal
      opened
      onClose={() => !busy && onClose()}
      size="lg"
      centered
      title={t(editing ? "suggestions.approve.editTitle" : "suggestions.approve.forceTitle")}
    >
      <Stack gap="md">
        <Text size="sm">
          <MarkedName text={suggestion.suggestedPath} /> {" · "} {t(changeLabelKey(suggestion))}
        </Text>
        {fresh.isPending && <Loader size="sm" role="status" aria-label={t("common.loading")} />}
        {fresh.isError && (
          <Alert color="red" variant="light" title={t("suggestions.approve.readFailed")}>
            <Button size="xs" variant="default" onClick={lookAgain}>
              {t("suggestions.approve.lookAgain")}
            </Button>
          </Alert>
        )}
        {live && !gone && (
          <>
            <ConditionNotice row={row} blocked={blocked} />
            <Block title={t("suggestions.approve.nowTitle")}>
              <Now fresh={live} />
            </Block>
            {textKind ? (
              <TextChange kind={textKind} row={row} text={text} blank={blankText} noteNotSet={noteNotSet} onChange={setText} />
            ) : editing && suggestion.kind === "ORIGIN" ? (
              <Select
                label={t("suggestions.approve.replacement")}
                data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
                value={origin}
                onChange={(value) => setOrigin(DATA_ORIGINS.find((o) => o === value) ?? null)}
                allowDeselect={false}
              />
            ) : editing && suggestion.kind === "OWNER" ? (
              <OwnerEditor suggestion={suggestion} value={owner} onChange={setOwner} />
            ) : editing && suggestion.kind === "LINK" ? (
              <>
                <Block title={t("suggestions.approve.replacement")}>
                  <Replacement row={suggestion} text={text} origin={origin} transformation={transformation} owner={owner} />
                </Block>
                <Select
                  label={t("suggestions.approve.transformation")}
                  placeholder={t("assets.links.transformationNone")}
                  data={LINK_TRANSFORMATIONS.map((x) => ({ value: x, label: t(`catalog.transformation.${x}`) }))}
                  value={transformation}
                  onChange={(value) => setTransformation(LINK_TRANSFORMATIONS.find((x) => x === value) ?? null)}
                  allowDeselect={false}
                />
                <NothingToWrite suggestion={suggestion} current={live.row.current} transformation={transformation} />
              </>
            ) : (
              <Block title={t("suggestions.approve.replacement")}>
                <Replacement
                  // A reference is nothing but words of now (title, state, the agent's note): those of the fresh read are approved.
                  row={suggestion.kind === "REFERENCE" ? row : suggestion}
                  text={text}
                  origin={origin}
                  transformation={transformation}
                  owner={owner}
                />
              </Block>
            )}
            <OwnerNotice row={row} editing={editing} picked={owner} />
          </>
        )}
        {gone && (
          <Alert color="orange" variant="light" title={t("suggestions.approve.failedTitle")}>
            {t("suggestions.approve.gone")}
          </Alert>
        )}
        {problem !== null && !gone && (
          <Alert color="red" variant="light" title={t("suggestions.approve.failedTitle")}>
            <Stack gap="xs">
              <Text size="sm">{failureText(problem, suggestion, t)}</Text>
              {conflict && (
                <Group>
                  <Button size="xs" variant="default" onClick={lookAgain}>
                    {t("suggestions.approve.lookAgain")}
                  </Button>
                </Group>
              )}
            </Stack>
          </Alert>
        )}
        <Group justify="flex-end" gap="sm">
          <Button variant="default" onClick={onClose} disabled={busy}>
            {t(gone ? "common.action.close" : "common.action.cancel")}
          </Button>
          {!gone && (
            <Button
              color={force ? "orange" : "teal"}
              loading={busy}
              // Not while it is read anew: what would be sent is what is still on the screen, which the server has just refused.
              disabled={!live || fresh.isFetching || blocked || blankText || noteNotSet || conflict}
              onClick={() => approve.mutate()}
            >
              {t(force ? "suggestions.approve.anyway" : "suggestions.approve.submit")}
            </Button>
          )}
        </Group>
      </Stack>
    </Modal>
  );
}

/** The answer to an approval of a suggestion that does not wait any more: deleted (404), or decided, replaced or closed meanwhile (409). */
function isNoLongerWaiting(problem: unknown): boolean {
  return problem instanceof ApiError && (problem.status === 404 || problem.type === "urn:hypatia:suggestion-not-pending");
}

/** The words for the problem type of a `409`; a reference to Toadie has its own for some of them. */
function conflictKey(suggestion: Suggestion, type: string | undefined): ParseKeys {
  if (suggestion.kind === "REFERENCE") {
    if (type === "urn:hypatia:suggestion-limit") return "suggestions.approve.error.referenceLimit";
    if (type === "urn:hypatia:suggestion-already-so") return "suggestions.approve.error.referenceAlreadySo";
    if (type === "urn:hypatia:suggestion-changed-since") return conditionHintKey(suggestion, "CHANGED_SINCE");
    if (type === "urn:hypatia:suggestion-asset-removed") return conditionHintKey(suggestion, "ASSET_REMOVED");
  }
  return (type ? CONFLICTS[type] : undefined) ?? "suggestions.approve.error.conflict";
}

function failureText(problem: unknown, suggestion: Suggestion, t: TFunction): string {
  if (isDatabaseBusy(problem)) return saveErrorMessage(problem, t, { failed: "common.error.saveFailedNetwork" });
  if (problem instanceof ApiError) {
    // The server's one type for both: for a correction the link was there from the start, and what it says already is the change.
    if (suggestion.action === "CHANGE" && problem.type === "urn:hypatia:suggestion-already-so") {
      return t("suggestions.approve.error.correctionAlreadySo");
    }
    // Of a correction or a removal the one type says either: the asset it starts at changed, or the link no longer says what was shown.
    if (writesOverLink(suggestion) && problem.type === "urn:hypatia:suggestion-revision-changed") {
      return t("suggestions.approve.error.linkRevisionChanged");
    }
    if (problem.status === 409) return t(conflictKey(suggestion, problem.type));
    if (problem.status === 404) return t("suggestions.approve.error.gone");
    if (problem.status === 400 && problem.detail) return problem.detail;
    return t("common.error.saveFailedStatus", { status: problem.status });
  }
  return t("common.error.saveFailedNetwork");
}
