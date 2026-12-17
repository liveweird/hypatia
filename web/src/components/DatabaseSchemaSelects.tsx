import { useEffect } from "react";
import { Select } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { listAssets } from "../api/assets";
import { listDatabases } from "../api/databases";

const OPTION_PAGE = 100;
const isGone = (options: { items: ReadonlyArray<{ id: number }>; total: number } | undefined, id: number | null) =>
  id !== null && options !== undefined && options.total <= options.items.length && !options.items.some((item) => item.id === id);
const toId = (value: string | null) => (value === null ? null : Number(value));

/**
 * The database and schema pickers of the filter drawers: a schema belongs to one database, so it is offered once one is chosen. The
 * caller forgets the schema when the database changes. A remembered database that is no longer in the catalog (or a schema that is no
 * longer in its database) is dropped as soon as the options say so: a filter nobody can see or undo would leave the list empty.
 */
export default function DatabaseSchemaSelects({
  databaseId,
  schemaId,
  onDatabaseChange,
  onSchemaChange,
}: {
  databaseId: number | null;
  schemaId: number | null;
  onDatabaseChange: (id: number | null) => void;
  onSchemaChange: (id: number | null) => void;
}) {
  const { t } = useTranslation();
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
  // Only a complete list can say that something is not in it.
  const databaseGone = isGone(databases.data, databaseId);
  const schemaGone = databaseId !== null && isGone(schemas.data, schemaId);
  useEffect(() => {
    if (databaseGone) onDatabaseChange(null);
    else if (schemaGone) onSchemaChange(null);
    // The handlers are new functions at every render; what decides is whether the id is gone.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [databaseGone, schemaGone]);
  return (
    <>
      <Select
        label={t("catalog.kind.DATABASE")}
        placeholder={t("common.state.any")}
        data={(databases.data?.items ?? []).map((d) => ({ value: String(d.id), label: d.name }))}
        value={databaseId === null ? null : String(databaseId)}
        onChange={(value) => onDatabaseChange(toId(value))}
        searchable
        clearable
      />
      <Select
        label={t("catalog.kind.SCHEMA")}
        placeholder={databaseId === null ? t("catalog.filter.pickDatabase") : t("common.state.any")}
        data={(schemas.data?.items ?? []).map((s) => ({ value: String(s.id), label: s.name }))}
        value={schemaId === null ? null : String(schemaId)}
        onChange={(value) => onSchemaChange(toId(value))}
        disabled={databaseId === null}
        searchable
        clearable
      />
    </>
  );
}
