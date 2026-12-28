import type { QueryClient } from "@tanstack/react-query";
import type { TFunction } from "i18next";
import { ALL_DATABASES_KEY, getDatabase, listAllDatabases } from "../api/databases";
import { ApiError } from "../api/http";
import { accessBody, type AccessDraft, withoutDatabases } from "./keyAccess";

const DATABASE_BUSY = "urn:hypatia:database-busy";

/**
 * The databases a `409` says are being imported or deleted, none where they were free again by the time the server looked; null
 * for any other failure.
 */
export function busyDatabases(err: unknown): string[] | null {
  if (!(err instanceof ApiError) || err.type !== DATABASE_BUSY) return null;
  const names = (err.body as { databases?: unknown }).databases;
  return Array.isArray(names) ? names.filter((name): name is string => typeof name === "string") : [];
}

const quoted = (names: string[], t: TFunction) => names.map((name) => t("integration.error.quotedDatabase", { name })).join(", ");

/** Why the access of a key was not changed while [names] are held. */
export function accessBusyMessage(names: string[], t: TFunction): string {
  if (names.length === 0) return t("integration.error.accessBusyUnnamed");
  return t("integration.error.accessBusy", { count: names.length, names: quoted(names, t) });
}

/** Why no key was created while [names] are held. */
export function createBusyMessage(names: string[], t: TFunction): string {
  if (names.length === 0) return t("integration.error.createBusyUnnamed");
  return t("integration.error.createBusy", { count: names.length, names: quoted(names, t) });
}

/** Only the server's word that there is no such database counts. */
async function isDeleted(id: number): Promise<boolean> {
  try {
    await getDatabase(id);
    return false;
  } catch (err) {
    return err instanceof ApiError && err.status === 404;
  }
}

/**
 * After a `400` for a key's access: the databases are read anew, and the draft comes back without those of the request that were
 * deleted meanwhile. The same draft means that none was, so the refusal is about something else (also where nothing could be read).
 * One that the list does not have is asked for by itself: a database deleted between two pages moves another one out of both.
 */
export async function dropDeletedDatabases(queryClient: QueryClient, draft: AccessDraft): Promise<AccessDraft> {
  const { seesDatabaseIds, changesDatabaseIds } = accessBody(draft);
  const sent = [...new Set([...seesDatabaseIds, ...changesDatabaseIds])];
  // Nothing chosen, nothing that could be gone.
  if (sent.length === 0) return draft;
  try {
    const databases = await queryClient.fetchQuery({ queryKey: ALL_DATABASES_KEY, queryFn: listAllDatabases, staleTime: 0 });
    const listed = new Set(databases.map((database) => database.id));
    const missing = sent.filter((id) => !listed.has(id));
    const answers = await Promise.all(missing.map(isDeleted));
    const deleted = new Set(missing.filter((_, index) => answers[index]));
    return deleted.size === 0 ? draft : withoutDatabases(draft, deleted);
  } catch {
    return draft;
  }
}
