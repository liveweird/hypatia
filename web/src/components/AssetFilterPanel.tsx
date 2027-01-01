import { useEffect, type ReactNode } from "react";
import { Button, MultiSelect, Select, Tooltip } from "@mantine/core";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { DATA_ORIGINS, TABLE_TYPES } from "../api/assets";
import { CLASSIFICATIONS_KEY, listClassifications } from "../api/classifications";
import type { FilterView } from "../api/savedFilters";
import { TOADIE_LINK_FILTERS } from "../api/toadie";
import { useDropGoneChoice } from "../hooks/useDatabaseSchemaOptions";
import { useOwners } from "../hooks/useOwners";
import { useSettledData } from "../hooks/useSettledData";
import { useToadieAddress } from "../hooks/useToadieAddress";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import type { ViewFilters } from "../hooks/useViewFilters";
import { NO_OWNER, type AssetFilterFields } from "../utils/filterFields";
import { TOADIE_FILTER_OPTIONS } from "../utils/toadieKinds";
import ClearableTextInput from "./ClearableTextInput";
import DatabaseSchemaSelects from "./DatabaseSchemaSelects";
import FilterPanel from "./FilterPanel";

/** The state of any view that has the shared asset filters: the lists and the graph each have more of their own. */
export type AssetFilterState = ViewFilters<AssetFilterFields>;

/** The description of a control that is read, and not drawn: the hint is in a tooltip. */
const VISUALLY_HIDDEN = { position: "absolute", width: 1, height: 1, margin: -1, padding: 0, overflow: "hidden", clip: "rect(0 0 0 0)", whiteSpace: "nowrap" } as const;

/**
 * The catalog filter drawer shared by the tables, columns and graph views, over the shared asset filters of `useViewFilters`.
 * `children` are a view's own extra filters (they are fields of its own set, so the count and "Clear all" include them); `aside`
 * and `trailing` ride the drawer's header row. `savedView` is the page whose saved filters the row offers.
 */
export default function AssetFilterPanel({
  state,
  storageKey,
  savedView,
  showTableType = true,
  aside,
  trailing,
  children,
}: {
  state: AssetFilterState;
  storageKey: string;
  savedView?: FilterView;
  showTableType?: boolean;
  aside?: ReactNode;
  trailing?: ReactNode;
  children?: ReactNode;
}) {
  const { t } = useTranslation();
  const classifications = useQuery({ queryKey: CLASSIFICATIONS_KEY, queryFn: listClassifications });
  const owners = useOwners();
  const toadieAddress = useToadieAddress();
  const { values, set } = state;
  // Only where there is a Toadie to be linked to, as the card on the asset page is. A filter that is in force is never invisible,
  // whatever the address is (or before it is read): it shows so that it can be seen and cleared.
  const showToadie = Boolean(toadieAddress) || values.toadieReference !== null;
  const active = state.activeCount;
  // A remembered owner that is gone, or not loaded yet, is still the filter in force: it shows as its key.
  const ownerChoices = [
    { value: NO_OWNER, label: t("catalog.filter.ownerNone") },
    ...(owners.data ?? []).map((o) => ({ value: o.key, label: o.name })),
  ];
  if (values.owner !== null && !ownerChoices.some((choice) => choice.value === values.owner)) {
    ownerChoices.push({ value: values.owner, label: values.owner });
  }

  // Keys that an address brought and the catalog does not have are left out, with the note: they could not be seen or undone. Only a
  // list fetched since they came up judges: a classification or an owner added a minute ago is in the list that is on its way.
  const { fromAddress, drop } = state;
  useDropGoneChoice(values.databaseId, values.schemaId, drop);
  const classificationList = useSettledData(classifications, fromAddress ? JSON.stringify(values.classification) : "", (list) => values.classification.every((key) => list.some((c) => c.key === key)));
  const ownerList = useSettledData(owners, fromAddress && values.owner !== null && values.owner !== NO_OWNER ? values.owner : "", (list) => list.some((o) => o.key === values.owner));
  useEffect(() => {
    if (!fromAddress) return;
    if (classificationList) {
      const known = new Set(classificationList.map((c) => c.key));
      if (values.classification.some((key) => !known.has(key))) drop({ classification: values.classification.filter((key) => known.has(key)) });
    }
    if (ownerList && values.owner !== null && values.owner !== NO_OWNER && !ownerList.some((o) => o.key === values.owner)) {
      drop({ owner: null });
    }
    // drop is a new function at every render; what decides is what the address brought and what the catalog has.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [fromAddress, classificationList, ownerList, values.classification, values.owner]);

  return (
    <FilterPanel
      activeFilterCount={active}
      storageKey={storageKey}
      link={state.link}
      saved={savedView && { view: savedView, filters: state.saved }}
      aside={aside}
      trailing={trailing}
    >
      <ClearableTextInput
        label={t("catalog.filter.text")}
        value={values.q}
        onChange={(q) => set({ q })}
        clearLabel={t("catalog.filter.clearText")}
        maxLength={FILTER_TEXT_MAX_LENGTH}
      />
      <DatabaseSchemaSelects
        databaseId={values.databaseId}
        schemaId={values.schemaId}
        onDatabaseChange={(databaseId) => set({ databaseId, schemaId: null })}
        onSchemaChange={(schemaId) => set({ schemaId })}
      />
      <Select
        label={t("catalog.filter.coverage")}
        data={[
          { value: "any", label: t("common.state.any") },
          { value: "unclassified", label: t("catalog.filter.unclassified") },
        ]}
        value={values.coverage ?? "any"}
        onChange={(value) => set({ coverage: value === "unclassified" ? "unclassified" : null })}
        allowDeselect={false}
      />
      <MultiSelect
        label={t("catalog.filter.classification")}
        placeholder={values.classification.length === 0 ? t("common.state.any") : undefined}
        data={(classifications.data ?? []).map((c) => ({ value: c.key, label: c.name }))}
        value={values.classification}
        onChange={(classification) => set({ classification })}
        disabled={values.coverage !== null}
        searchable
        clearable
        miw={200}
      />
      <Select
        label={t("catalog.filter.owner")}
        placeholder={t("common.state.any")}
        data={ownerChoices}
        value={values.owner}
        onChange={(owner) => set({ owner })}
        searchable
        clearable
      />
      {showToadie && (
        // The hint is a tooltip (pointer and keyboard) and the control's description for a screen reader, as a sort header's is: a
        // visible description would make this control wider and taller than its neighbours.
        <Tooltip label={t("catalog.filter.toadieHint")} multiline maw={300} events={{ hover: true, focus: true, touch: true }}>
          <Select
            label={t("catalog.filter.toadie")}
            description={t("catalog.filter.toadieHint")}
            // Without the gap a visible description would have, so that the label stands in line with its neighbours.
            styles={{ description: VISUALLY_HIDDEN, wrapper: { marginTop: 0 } }}
            placeholder={t("common.state.any")}
            data={TOADIE_LINK_FILTERS.map((kind) => ({ value: kind, label: t(TOADIE_FILTER_OPTIONS[kind]) }))}
            value={values.toadieReference}
            onChange={(value) => set({ toadieReference: TOADIE_LINK_FILTERS.find((kind) => kind === value) ?? null })}
            clearable
          />
        </Tooltip>
      )}
      <Select
        label={t("catalog.filter.origin")}
        placeholder={t("common.state.any")}
        data={DATA_ORIGINS.map((o) => ({ value: o, label: t(`catalog.origin.${o}`) }))}
        value={values.origin}
        onChange={(value) => set({ origin: DATA_ORIGINS.find((o) => o === value) ?? null })}
        clearable
      />
      <Select
        label={t("catalog.filter.described")}
        placeholder={t("common.state.any")}
        data={[
          { value: "yes", label: t("catalog.filter.describedYes") },
          { value: "no", label: t("catalog.filter.describedNo") },
        ]}
        value={values.described}
        onChange={(value) => set({ described: value === "yes" || value === "no" ? value : null })}
        clearable
      />
      {showTableType && (
        <Select
          label={t("catalog.filter.tableType")}
          placeholder={t("common.state.any")}
          data={TABLE_TYPES.map((type) => ({ value: type, label: t(`catalog.tableType.${type}`) }))}
          value={values.tableType}
          onChange={(value) => set({ tableType: TABLE_TYPES.find((type) => type === value) ?? null })}
          clearable
        />
      )}
      {children}
      {active > 0 && (
        <Button
          variant="subtle"
          color="gray"
          onClick={state.clear}
        >
          {t("catalog.filter.clearAll")}
        </Button>
      )}
    </FilterPanel>
  );
}
