import type { Asset, DataOrigin } from "../api/assets";

/** What the metadata form holds while an asset is edited. */
export type Draft = {
  /** The revision the draft was started from: what the save claims to have read. */
  revision: number;
  description: string;
  classificationIds: string[];
  origin: DataOrigin | null;
  originNote: string;
  /** The picked owner's id; a column never has one. */
  ownerId: string | null;
};

export function draftOf(asset: Asset): Draft {
  return {
    revision: asset.revision,
    description: asset.description ?? "",
    classificationIds: asset.classifications.map((c) => String(c.id)),
    origin: asset.origin,
    originNote: asset.originNote ?? "",
    ownerId: asset.owner ? String(asset.owner.id) : null,
  };
}

function sameIds(a: string[], b: string[]): boolean {
  return a.length === b.length && a.every((id, index) => id === b[index]);
}

/** Whether the typed values differ from the ones the edit started from (the revision is not typed). */
export function changed(draft: Draft, baseline: Draft): boolean {
  return (
    draft.description !== baseline.description ||
    draft.origin !== baseline.origin ||
    draft.originNote !== baseline.originNote ||
    draft.ownerId !== baseline.ownerId ||
    !sameIds(draft.classificationIds, baseline.classificationIds)
  );
}

/**
 * The draft on top of a newer version of the asset: a field the person typed in keeps what they typed, every other takes the
 * newer value, so that saving does not undo what somebody else changed. The revision is the newer one.
 */
export function rebase(draft: Draft, baseline: Draft, fresh: Draft): Draft {
  return {
    revision: fresh.revision,
    description: draft.description !== baseline.description ? draft.description : fresh.description,
    origin: draft.origin !== baseline.origin ? draft.origin : fresh.origin,
    originNote: draft.originNote !== baseline.originNote ? draft.originNote : fresh.originNote,
    ownerId: draft.ownerId !== baseline.ownerId ? draft.ownerId : fresh.ownerId,
    classificationIds: sameIds(draft.classificationIds, baseline.classificationIds) ? fresh.classificationIds : draft.classificationIds,
  };
}
