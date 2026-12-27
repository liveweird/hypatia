import type { QueryClient } from "@tanstack/react-query";
import { ALL_DATABASES_KEY, getDatabase, listAllDatabases } from "../api/databases";
import { ApiError } from "../api/http";
import { accessBody, type AccessDraft, withoutDatabases } from "./keyAccess";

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
