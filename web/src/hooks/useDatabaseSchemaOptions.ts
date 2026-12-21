import { useEffect } from "react";
import { useQuery } from "@tanstack/react-query";
import { listAssets } from "../api/assets";
import { listDatabases } from "../api/databases";
import { useSettledData } from "./useSettledData";

const OPTION_PAGE = 100;
const isGone = (options: { items: ReadonlyArray<{ id: number }>; total: number } | undefined, id: number | null) =>
  id !== null && options !== undefined && options.total <= options.items.length && !options.items.some((item) => item.id === id);

/** The databases and the schemas of the chosen one, as the pickers offer them. One answer for every user of them. */
export function useDatabaseSchemaOptions(databaseId: number | null) {
  const databases = useQuery({
    queryKey: ["databases", "options"],
    queryFn: () => listDatabases({ page: 1, pageSize: OPTION_PAGE, sort: "name" }),
  });
  const schemas = useQuery({
    queryKey: ["assets", "schemaOptions", databaseId],
    queryFn: () =>
      listAssets({
        page: 1,
        pageSize: OPTION_PAGE,
        sort: "name",
        kind: "SCHEMA",
        databaseId: databaseId ?? undefined,
      }),
    enabled: databaseId !== null,
  });
  return { databases, schemas };
}

/**
 * A database that is no longer in the catalog (or a schema that is no longer in its database), remembered or from an address, is
 * dropped as soon as the options say so: a filter nobody can see or undo would leave the list empty. This is called by the page, not
 * by the pickers, because the drawer that holds them is closed until it is opened and the drop must not wait for that. `onGone`
 * is the view's `drop`.
 */
export function useDropGoneChoice(
  databaseId: number | null,
  schemaId: number | null,
  onGone: (change: { databaseId: null; schemaId: null } | { schemaId: null }) => void,
) {
  const { databases, schemas } = useDatabaseSchemaOptions(databaseId);
  // Only a complete list, fetched since the value came up, can say that something is not in it.
  const databaseList = useSettledData(databases, databaseId === null ? "" : String(databaseId), (list) => list.items.some((item) => item.id === databaseId));
  const schemaList = useSettledData(schemas, databaseId === null || schemaId === null ? "" : `${databaseId}:${schemaId}`, (list) => list.items.some((item) => item.id === schemaId));
  const databaseGone = isGone(databaseList, databaseId);
  const schemaGone = databaseId !== null && isGone(schemaList, schemaId);
  useEffect(() => {
    if (databaseGone) onGone({ databaseId: null, schemaId: null });
    else if (schemaGone) onGone({ schemaId: null });
    // The handler is a new function at every render; what decides is whether the id is gone.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [databaseGone, schemaGone]);
}

