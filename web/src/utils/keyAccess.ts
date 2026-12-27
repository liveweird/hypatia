// What an integration key may do and reach, as the key form holds it and the list sums it up.

import type { ParseKeys, TFunction } from "i18next";
import type { IntegrationClient, IntegrationClientAccess, IntegrationScope } from "../api/integrationClients";

/**
 * One label, hint and colour per stored scope, in the order of what they may do — literal keys (`unusedKeys.test.ts`), and a record
 * over the whole scope union so a further scope cannot compile without its own entry (a key of an unlisted scope must never read
 * as "Read"). Orange marks the key whose entries need no approval: a soft finding, as the colour vocabulary has it; the two that
 * change nothing or wait for a person are neutral gray (the label tells them apart).
 */
export const SCOPE_BADGES: Record<IntegrationScope, { label: ParseKeys; hint: ParseKeys; color: string }> = {
  read: { label: "integration.scopeRead", hint: "integration.scopeReadHint", color: "gray" },
  write: { label: "integration.scopeWrite", hint: "integration.scopeWriteHint", color: "gray" },
  trusted: { label: "integration.scopeTrusted", hint: "integration.scopeTrustedHint", color: "orange" },
};
export const SCOPES = Object.keys(SCOPE_BADGES) as IntegrationScope[];

/**
 * The access as it is being edited. The two lists are kept while "all" is chosen, so that going back and forth loses nothing;
 * [accessBody] sends only what counts.
 */
export type AccessDraft = { scope: IntegrationScope; seesAll: boolean; sees: number[]; changesAll: boolean; changes: number[] };

export const NEW_KEY_ACCESS: AccessDraft = { scope: "read", seesAll: true, sees: [], changesAll: true, changes: [] };

export function accessOf(client: IntegrationClient): AccessDraft {
  return {
    scope: client.scope,
    seesAll: client.seesAll,
    sees: client.seesDatabaseIds,
    changesAll: client.changesAll,
    changes: client.changesDatabaseIds,
  };
}

/** The chosen databases to change, of those the key sees. */
export function changesAmongSeen(draft: AccessDraft): number[] {
  return draft.seesAll ? draft.changes : draft.changes.filter((id) => draft.sees.includes(id));
}

/**
 * The draft with another choice of what the key sees. It changes of them only what it saw and still sees: a database taken off is
 * taken off what it changes too, and one added does not bring back an older choice to change it, which nobody has seen since.
 */
export function withSees(draft: AccessDraft, sees: number[]): AccessDraft {
  return { ...draft, sees, changes: draft.changes.filter((id) => draft.sees.includes(id) && sees.includes(id)) };
}

/** The draft without the databases that were deleted. */
export function withoutDatabases(draft: AccessDraft, deleted: ReadonlySet<number>): AccessDraft {
  return { ...draft, sees: draft.sees.filter((id) => !deleted.has(id)), changes: draft.changes.filter((id) => !deleted.has(id)) };
}

/** As the server takes it: no ids beside "all", and nothing to change that the key does not see. A read key's list goes too. */
export function accessBody(draft: AccessDraft): IntegrationClientAccess {
  return {
    scope: draft.scope,
    seesAll: draft.seesAll,
    seesDatabaseIds: draft.seesAll ? [] : draft.sees,
    changesAll: draft.changesAll,
    changesDatabaseIds: draft.changesAll ? [] : changesAmongSeen(draft),
  };
}

/** The list's one column: what a key sees and, unless it only reads, what it changes. */
export function accessSummary(client: IntegrationClient, t: TFunction): string {
  const reads = client.scope === "read";
  const changes = client.changesDatabaseIds.length;
  if (client.seesAll) {
    if (reads || client.changesAll) return t("integration.summary.all");
    return changes === 0 ? t("integration.summary.changesNothing") : t("integration.summary.changes", { changes });
  }
  const sees = client.seesDatabaseIds.length;
  if (sees === 0) return t("integration.summary.seesNothing");
  if (reads) return t("integration.summary.sees", { sees });
  const changed = client.changesAll ? sees : changes;
  return changed === 0 ? t("integration.summary.seesChangesNothing", { sees }) : t("integration.summary.seesChanges", { sees, changes: changed });
}
