import type { ParseKeys } from "i18next";
import type { Asset, Link, LinkKind } from "../api/assets";

/** How a link reads from one asset's side. */
export type LinkRelation = "references" | "referencedBy" | "derivesFrom" | "feeds" | "duplicates";

export const LINK_RELATIONS: ReadonlyArray<LinkRelation> = ["references", "referencedBy", "derivesFrom", "feeds", "duplicates"];

export const RELATION_LABELS: Record<LinkRelation, ParseKeys> = {
  references: "assets.links.group.references",
  referencedBy: "assets.links.group.referencedBy",
  derivesFrom: "assets.links.group.derivesFrom",
  feeds: "assets.links.group.feeds",
  duplicates: "assets.links.group.duplicates",
};

/** The relation of a link from the viewpoint of `outgoing` (this side is the link's source). */
export function relationOf(kind: LinkKind, outgoing: boolean): LinkRelation {
  if (kind === "DUPLICATES") return "duplicates";
  if (kind === "REFERENCES") return outgoing ? "references" : "referencedBy";
  return outgoing ? "derivesFrom" : "feeds";
}

/** The kind and direction a relation stands for when a link is created from the asset's page. */
export function linkOfRelation(relation: LinkRelation): { kind: LinkKind; outgoing: boolean } {
  switch (relation) {
    case "references":
      return { kind: "REFERENCES", outgoing: true };
    case "referencedBy":
      return { kind: "REFERENCES", outgoing: false };
    case "derivesFrom":
      return { kind: "DERIVED_FROM", outgoing: true };
    case "feeds":
      return { kind: "DERIVED_FROM", outgoing: false };
    case "duplicates":
      return { kind: "DUPLICATES", outgoing: true };
  }
}

/** Whether the link starts at the asset: at the asset itself, or at one of its columns when it is a table. */
export function startsAt(link: Link, asset: Pick<Asset, "id">): boolean {
  return link.source.id === asset.id || link.source.tableId === asset.id;
}
