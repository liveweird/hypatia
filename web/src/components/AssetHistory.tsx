import { useState } from "react";
import { Anchor, Stack, Text } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import type { ParseKeys, TFunction } from "i18next";
import { useTranslation } from "react-i18next";
import { Link as RouterLink } from "react-router-dom";
import { DATA_ORIGINS, LINK_TRANSFORMATIONS, TABLE_TYPES, listAssetEvents, type AssetEvent } from "../api/assets";
import { TOADIE_REFERENCE_KINDS } from "../api/toadie";
import { RELATION_LABELS, relationOf } from "../utils/assetLinks";
import { TOADIE_PHRASES } from "../utils/toadieKinds";
import EventTimeline from "./EventTimeline";
import LabelledText from "./LabelledText";
import LinkNoteValue from "./LinkNoteValue";
import MarkedName from "./MarkedName";

const PAGE_SIZE = 10;

/** The field names the server records, mapped to the labels the page already shows for them. */
const FIELD_LABELS: Record<string, ParseKeys> = {
  comment: "assets.history.field.comment",
  tableType: "assets.field.tableType",
  dataType: "assets.field.dataType",
  nullable: "assets.field.nullable",
  defaultExpression: "assets.history.field.defaultExpression",
  allowedValues: "assets.field.allowedValues",
  generated: "assets.history.field.generated",
  keys: "assets.field.keys",
  references: "assets.history.field.references",
  derivedFrom: "assets.history.field.derivedFrom",
  description: "assets.field.description",
  origin: "assets.field.origin",
  originNote: "assets.metadata.originNote",
  classifications: "assets.field.classifications",
  owner: "assets.field.owner",
  transformation: "assets.links.transformation",
};

/** A field this build does not know reads as the name the server sent: a newer server must not blank a line out. */
function fieldLabel(field: string, t: TFunction): string {
  const key = FIELD_LABELS[field];
  return key ? t(key) : field;
}

function changedFields(params: Record<string, string>): string[] {
  return (params.changed ?? "").split(",").filter(Boolean);
}

/** A recorded value in words: enum names and booleans read as the rest of the page does. */
function valueText(field: string, value: string, t: TFunction): string {
  if (field === "origin") return DATA_ORIGINS.find((o) => o === value) ? t(`catalog.origin.${value as (typeof DATA_ORIGINS)[number]}`) : value;
  if (field === "tableType") return TABLE_TYPES.find((o) => o === value) ? t(`catalog.tableType.${value as (typeof TABLE_TYPES)[number]}`) : value;
  if (field === "transformation") {
    return LINK_TRANSFORMATIONS.find((o) => o === value) ? t(`catalog.transformation.${value as (typeof LINK_TRANSFORMATIONS)[number]}`) : value;
  }
  if (value === "true") return t("assets.cell.yes");
  if (value === "false") return t("assets.cell.no");
  return value;
}

/** The note of a changed link: free text of any length, so it is not a line of the entry but [NoteChange] beneath them. */
const NOTE_FIELD = "note";

/** One line per changed field that has values; a field named without values (free text, long values) has none. */
function changeLine(params: Record<string, string>, field: string, t: TFunction): string | null {
  if (field === NOTE_FIELD) return null;
  const label = fieldLabel(field, t);
  const from = params[`${field}.from`];
  const to = params[`${field}.to`];
  const added = params[`${field}.added`];
  const removed = params[`${field}.removed`];
  // A transformation says what it was also when it is taken away: an absent side is "Not stated", not a bare "cleared".
  if (field === "transformation") {
    const words = (value: string | undefined) => (value ? valueText(field, value, t) : t("assets.links.transformationNone"));
    return t("assets.history.change.fromTo", { label, from: words(from), to: words(to) });
  }
  if (added && removed) return t("assets.history.change.addedRemoved", { label, added, removed });
  if (added) return t("assets.history.change.added", { label, added });
  if (removed) return t("assets.history.change.removed", { label, removed });
  if (from && to) return t("assets.history.change.fromTo", { label, from: valueText(field, from, t), to: valueText(field, to, t) });
  if (to) return t("assets.history.change.set", { label, to: valueText(field, to, t) });
  if (from) return t("assets.history.change.cleared", { label });
  return null;
}

function describe(event: AssetEvent, t: TFunction): string {
  const { params } = event;
  const fields = changedFields(params)
    .map((field) => fieldLabel(field, t))
    .join(", ");
  switch (event.type) {
    case "REMOVED":
      return t("assets.history.removed");
    case "RESTORED":
      return t("assets.history.restored");
    case "RENAMED":
      return t("assets.history.renamed", { from: params["name.from"] ?? "", to: params["name.to"] ?? "" });
    case "STRUCTURE_CHANGED":
      return t("assets.history.structureChanged", { fields });
    case "METADATA_CHANGED":
      // "Follow Toadie" takes the hand-set owner away and nothing else: the sentence says it all.
      return params.followedToadie
        ? t("assets.history.followedToadie", { owner: params["owner.from"] ?? "", toadieOwner: params.followedToadie })
        : t("assets.history.metadataChanged", { fields });
    case "OWNER_KEPT":
      return t("assets.history.ownerKept", { owner: params.owner ?? "", toadieOwner: params.toadieOwner ?? "" });
    case "LINK_ADDED":
      return t("assets.history.linkAdded", { relation: linkRelation(event, t) });
    case "LINK_CHANGED":
      return t("assets.history.linkChanged", { relation: linkRelation(event, t) });
    case "LINK_REMOVED":
      return t("assets.history.linkRemoved", { relation: linkRelation(event, t) });
    case "REFERENCE_ADDED":
      return t("assets.history.referenceAdded", referenceWords(params, t));
    case "REFERENCE_REMOVED":
      return t("assets.history.referenceRemoved", referenceWords(params, t));
    // The source column is the link beneath, as the other end of a link is.
    case "EXEMPTION_ADDED":
      return t("assets.history.exemptionAdded", { classification: params.classification ?? "" });
    case "EXEMPTION_REMOVED":
      return t("assets.history.exemptionRemoved", { classification: params.classification ?? "" });
    default:
      return event.type;
  }
}

/** What a reference line says: how the asset relates to an entity of Toadie, and the entity as its blueprint and identifier. */
function referenceWords(params: Record<string, string>, t: TFunction): { relation: string; entity: string } {
  const kind = TOADIE_REFERENCE_KINDS.find((k) => k === params.kind);
  return { relation: kind ? t(TOADIE_PHRASES[kind]) : "", entity: `${params.blueprint ?? ""} / ${params.identifier ?? ""}` };
}

function linkRelation(event: AssetEvent, t: TFunction): string {
  const kind = event.params.kind;
  if (kind !== "REFERENCES" && kind !== "DERIVED_FROM" && kind !== "DUPLICATES") return "";
  return t(RELATION_LABELS[relationOf(kind, event.params.direction === "OUT")]).toLowerCase();
}

/**
 * The note of a link before and after a change, each whole and as a reviewer reads a note (`LinkNoteValue`: line breaks kept, long
 * words wrapped, hidden characters marked, for an agent may have written it). Where there was or is none, that is said in words.
 */
function NoteChange({ params }: { params: Record<string, string> }) {
  const { t } = useTranslation();
  if (!changedFields(params).includes(NOTE_FIELD)) return null;
  return (
    <Stack gap={2}>
      <Text size="sm" c="dimmed">
        {t("assets.links.note")}
      </Text>
      <LabelledText label={t("assets.history.noteBefore")}>
        <LinkNoteValue note={params["note.from"] ?? null} size="sm" />
      </LabelledText>
      <LabelledText label={t("assets.history.noteAfter")}>
        <LinkNoteValue note={params["note.to"] ?? null} size="sm" />
      </LabelledText>
    </Stack>
  );
}

/** The note that went with a removed link or reference to Toadie, whole and shown as [NoteChange] shows one; without a note, nothing. */
function RemovedNote({ event }: { event: AssetEvent }) {
  const { t } = useTranslation();
  if ((event.type !== "LINK_REMOVED" && event.type !== "REFERENCE_REMOVED") || !event.params.note) return null;
  return (
    <LabelledText label={t("assets.history.noteRemoved")}>
      <LinkNoteValue note={event.params.note} size="sm" />
    </LabelledText>
  );
}

/**
 * Where an entry came from, when it came from suggestions: the keys whose suggestions it applied (the server's display text, which is
 * not a list to split: a key's name may hold a comma) and, when the person who approved it changed the value first, that. The param
 * does not say which value (a text, an origin, the transformation of a link), so the words do not either.
 */
function SuggestionOrigin({ event }: { event: AssetEvent }) {
  const { t } = useTranslation();
  const { suggestedBy, suggestionEdited } = event.params;
  if (!suggestedBy) return null;
  return (
    <Stack gap={0}>
      <Text size="sm" c="dimmed">
        {t("assets.history.fromSuggestion")} <MarkedName text={suggestedBy} />
      </Text>
      {suggestionEdited === "true" && (
        <Text size="sm" c="dimmed">
          {t("assets.history.suggestionEdited")}
        </Text>
      )}
    </Stack>
  );
}

/**
 * An asset's change history in the viewer's language, newest first as the server orders it. The events carry fields and
 * values, never sentences, so each line is composed here.
 */
export default function AssetHistory({ assetId }: { assetId: number }) {
  const { t } = useTranslation();
  const [page, setPage] = useState(1);
  const { data, isLoading, isError, error } = useQuery({
    queryKey: ["assets", "events", assetId, page],
    queryFn: () => listAssetEvents(assetId, page, PAGE_SIZE),
  });

  return (
    <EventTimeline
      items={data?.items.map((event) => ({
        key: event.id,
        title: describe(event, t),
        lines: changedFields(event.params)
          // The title of a followed owner already says that the hand-set one went.
          .filter((field) => !(field === "owner" && event.params.followedToadie))
          .map((field) => changeLine(event.params, field, t))
          .filter((line): line is string => line !== null),
        content: (
          <>
            <NoteChange params={event.params} />
            <RemovedNote event={event} />
            <SuggestionOrigin event={event} />
            {event.params.other && event.params.otherId && (
              <Anchor component={RouterLink} to={`/assets/${event.params.otherId}`} size="sm" style={{ overflowWrap: "anywhere" }}>
                {event.params.other}
              </Anchor>
            )}
          </>
        ),
        who: event.byAgent
          ? t("assets.history.byAgent", { name: event.userName })
          : event.userDeleted
            ? t("assets.history.deletedUser", { name: event.userName })
            : event.userName,
        when: event.timestamp,
      }))}
      isLoading={isLoading}
      isError={isError}
      error={error}
      emptyMessage={t("assets.history.empty")}
      page={page}
      pageSize={PAGE_SIZE}
      total={data?.total ?? 0}
      onPageChange={setPage}
    />
  );
}
