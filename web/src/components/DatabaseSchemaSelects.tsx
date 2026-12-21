import { Select } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { useDatabaseSchemaOptions } from "../hooks/useDatabaseSchemaOptions";

const toId = (value: string | null) => (value === null ? null : Number(value));

/** The database and schema pickers of the filter drawers: a schema belongs to one database, so it is offered once one is chosen. The caller forgets the schema when the database changes. */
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
  const { databases, schemas } = useDatabaseSchemaOptions(databaseId);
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
