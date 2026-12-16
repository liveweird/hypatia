import { type ReactNode } from "react";
import { Button, MultiSelect, Select } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { DATA_ORIGINS, TABLE_TYPES } from "../api/assets";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import type { AssetFilterState } from "../hooks/useAssetFilters";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import ClearableTextInput from "./ClearableTextInput";
import DatabaseSchemaSelects from "./DatabaseSchemaSelects";
import FilterPanel from "./FilterPanel";

/**
 * The catalog filter drawer shared by the tables, columns, explorer and graph views, over `useAssetFilters`. `children` are a
 * view's own extra filters; `aside` and `trailing` ride the drawer's header row.
 */
export default function AssetFilterPanel({
  state,
  storageKey,
  showTableType = true,
  extraActive = 0,
  onClearExtra,
  aside,
  trailing,
  children,
}: {
  state: AssetFilterState;
  storageKey: string;
  showTableType?: boolean;
  /** How many of the view's own extra filters are active. */
  extraActive?: number;
  onClearExtra?: () => void;
  aside?: ReactNode;
  trailing?: ReactNode;
  children?: ReactNode;
}) {
  const { t } = useTranslation();
  const classifications = useQuery({ queryKey: CLASSIFICATIONS_KEY, queryFn: listClassifications });
  const active = state.activeCount + extraActive;

  return (
    <FilterPanel activeFilterCount={active} storageKey={storageKey} aside={aside} trailing={trailing}>
      <ClearableTextInput
        label={t("catalog.filter.text")}
        value={state.q}
        onChange={state.setQ}
        clearLabel={t("catalog.filter.clearText")}
        maxLength={FILTER_TEXT_MAX_LENGTH}
      />
      <DatabaseSchemaSelects
        databaseId={state.databaseId}
        schemaId={state.schemaId}
        onDatabaseChange={state.setDatabaseId}
        onSchemaChange={state.setSchemaId}
      />
      <Select
        label={t("catalog.filter.coverage")}
        data={[
          { value: "any", label: t("common.state.any") },
          { value: "unclassified", label: t("catalog.filter.unclassified") },
        ]}
        value={state.coverage ?? "any"}
        onChange={(value) => state.setCoverage(value === "unclassified" ? "unclassified" : null)}
        allowDeselect={false}
      />
      <MultiSelect
        label={t("catalog.filter.classification")}
        placeholder={state.classification.length === 0 ? t("common.state.any") : undefined}
        data={(classifications.data ?? []).map((c) => ({ value: c.key, label: c.name }))}
        value={state.classification}
        onChange={state.setClassification}
        disabled={state.coverage !== null}
        searchable
        clearable
        miw={200}
      />
      <Select
        label={t("catalog.filter.origin")}
        placeholder={t("common.state.any")}
        data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
        value={state.origin}
        onChange={(value) => state.setOrigin(DATA_ORIGINS.find((o) => o === value) ?? null)}
        clearable
      />
      <Select
        label={t("catalog.filter.described")}
        placeholder={t("common.state.any")}
        data={[
          { value: "yes", label: t("catalog.filter.describedYes") },
          { value: "no", label: t("catalog.filter.describedNo") },
        ]}
        value={state.described}
        onChange={(value) => state.setDescribed(value === "yes" || value === "no" ? value : null)}
        clearable
      />
      {showTableType && (
        <Select
          label={t("catalog.filter.tableType")}
          placeholder={t("common.state.any")}
          data={TABLE_TYPES.map((type) => ({ value: type, label: t(`catalog.tableType.${type}`) }))}
          value={state.tableType}
          onChange={(value) => state.setTableType(TABLE_TYPES.find((type) => type === value) ?? null)}
          clearable
        />
      )}
      {children}
      {active > 0 && (
        <Button
          variant="subtle"
          color="gray"
          onClick={() => {
            state.clear();
            onClearExtra?.();
          }}
        >
          {t("catalog.filter.clearAll")}
        </Button>
      )}
    </FilterPanel>
  );
}
