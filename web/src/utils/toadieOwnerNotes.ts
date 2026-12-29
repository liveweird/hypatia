import type { ToadieReference, ToadieReferenceTeam } from "../api/toadie";

// Why no owner follows from the "same as" references of an asset (`.claude/docs/catalog-model.md` "References to Toadie"): one of
// their entities names several teams, their entities name different teams between them, or their one team is not in Toadie or has
// no owner tied to it. One team with an owner says nothing.

export type NoOwnerReason =
  | { why: "several" }
  | { why: "different" }
  | { why: "untied" | "missing"; team: ToadieReferenceTeam };

/** The "same as" references of one asset: its last row, the last that names a team, and the teams they name between them. */
type Said = { lastRow: number; lastNaming: number; lastOfSeveral?: number; teams: Map<string, ToadieReferenceTeam> };

/**
 * The reason for each asset that has one, by the id of the reference the words stand after: where one entity names several teams,
 * the last of that asset whose entity does; where they name different teams, its last, whatever that one names; else its last
 * that names the team. Each asset is judged by itself, its own and those above alike.
 */
export function whyNoOwner(references: ToadieReference[]): Map<number, NoOwnerReason> {
  const said = new Map<number, Said>();
  for (const { id, kind, asset, teams } of references) {
    if (kind !== "SAME") continue;
    const found: Said = said.get(asset.id) ?? { lastRow: id, lastNaming: id, teams: new Map() };
    found.lastRow = id;
    if (teams.length > 0) found.lastNaming = id;
    if (teams.length > 1) found.lastOfSeveral = id;
    for (const team of teams) found.teams.set(team.identifier, team);
    said.set(asset.id, found);
  }
  const reasons = new Map<number, NoOwnerReason>();
  for (const { lastRow, lastNaming, lastOfSeveral, teams } of said.values()) {
    const [first, second] = teams.values();
    if (lastOfSeveral !== undefined) reasons.set(lastOfSeveral, { why: "several" });
    else if (second) reasons.set(lastRow, { why: "different" });
    else if (first && first.owner === null) reasons.set(lastNaming, { why: first.inToadie ? "untied" : "missing", team: first });
  }
  return reasons;
}
