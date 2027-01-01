import { Button, Group, Pill, Select } from "@mantine/core";
import { useTranslation } from "react-i18next";
import { SUGGESTION_CONDITIONS, SUGGESTION_KINDS, SUGGESTION_STATUSES } from "../api/suggestions";
import { useDropGoneChoice } from "../hooks/useDatabaseSchemaOptions";
import type { Pin, SuggestionFilterState } from "../hooks/useSuggestionFilters";
import { pinName } from "../utils/pinName";
import { FILTER_TEXT_MAX_LENGTH } from "../hooks/useStoredState";
import ClearableTextInput from "./ClearableTextInput";
import DatabaseSchemaSelects from "./DatabaseSchemaSelects";
import FilterPanel from "./FilterPanel";
import MarkedName from "./MarkedName";

/** What a row narrowed the list to, as a chip beside the Filters button, so it shows with the drawer closed and goes with one click. */
function PinChip({ pin, prefix, onRemove }: { pin: Pin; prefix: string; onRemove: () => void }) {
  const { t } = useTranslation();
  // The API's name for it, or none yet (a link brings only the id): never a name that somebody typed into an address.
  const name = pinName(pin);
  return (
    // Pill hides its remove button from the keyboard and from assistive technology; here it is the only way to undo the chip.
    <Pill
      withRemoveButton
      onRemove={onRemove}
      removeButtonProps={{ "aria-label": t("suggestions.pin.remove", { name }), "aria-hidden": false, tabIndex: 0 }}
    >
      {prefix} <MarkedName text={name} />
    </Pill>
  );
}

/** A chip for a filter that is a word (the kind or the action of a line of the graph), removable like a pin's. */
function WordChip({ prefix, value, onRemove }: { prefix: string; value: string; onRemove: () => void }) {
  const { t } = useTranslation();
  return (
    <Pill
      withRemoveButton
      onRemove={onRemove}
      removeButtonProps={{ "aria-label": t("suggestions.pin.remove", { name: value }), "aria-hidden": false, tabIndex: 0 }}
    >
      {prefix} {value}
    </Pill>
  );
}

/** The filter drawer of the suggestions list, over `useSuggestionFilters`. */
export default function SuggestionFilterPanel({ state }: { state: SuggestionFilterState }) {
  const { t } = useTranslation();
  const waiting = state.status === "PENDING";
  useDropGoneChoice(state.databaseId, state.schemaId, state.drop);
  return (
    <FilterPanel
      activeFilterCount={state.activeCount}
      storageKey="suggestions"
      link={state.link}
      saved={{ view: "SUGGESTIONS", filters: state.saved }}
      aside={
        (state.table || state.asset || state.client || state.linkFrom || state.linkTo || state.linkKind || state.linkAction) && (
          <Group gap={6}>
            {state.table && (
              <PinChip pin={state.table} prefix={t("suggestions.pin.table")} onRemove={() => state.setTable(null)} />
            )}
            {state.asset && (
              <PinChip pin={state.asset} prefix={t("suggestions.pin.asset")} onRemove={() => state.setAsset(null)} />
            )}
            {state.client && (
              <PinChip pin={state.client} prefix={t("suggestions.pin.key")} onRemove={() => state.setClient(null)} />
            )}
            {state.linkFrom && (
              <PinChip pin={state.linkFrom} prefix={t("suggestions.pin.linkFrom")} onRemove={() => state.setLinkFrom(null)} />
            )}
            {state.linkTo && (
              <PinChip pin={state.linkTo} prefix={t("suggestions.pin.linkTo")} onRemove={() => state.setLinkTo(null)} />
            )}
            {state.linkKind && (
              <WordChip
                prefix={t("suggestions.pin.linkKind")}
                value={t(`catalog.link.${state.linkKind}`)}
                onRemove={() => state.setLinkKind(null)}
              />
            )}
            {state.linkAction && (
              <WordChip
                prefix={t("suggestions.pin.linkAction")}
                value={t(`suggestions.linkAction.${state.linkAction}`)}
                onRemove={() => state.setLinkAction(null)}
              />
            )}
          </Group>
        )
      }
    >
      <ClearableTextInput
        label={t("suggestions.filter.text")}
        value={state.q}
        onChange={state.setQ}
        clearLabel={t("suggestions.filter.clearText")}
        maxLength={FILTER_TEXT_MAX_LENGTH}
      />
      <Select
        label={t("suggestions.filter.status")}
        data={SUGGESTION_STATUSES.map((status) => ({ value: status, label: t(`suggestions.status.${status}`) }))}
        value={state.status}
        onChange={(value) => state.setStatus(SUGGESTION_STATUSES.find((status) => status === value) ?? "PENDING")}
        allowDeselect={false}
      />
      <Select
        label={t("suggestions.filter.kind")}
        placeholder={t("common.state.any")}
        data={SUGGESTION_KINDS.map((kind) => ({ value: kind, label: t(`suggestions.kind.${kind}`) }))}
        value={state.kind}
        onChange={(value) => state.setKind(SUGGESTION_KINDS.find((kind) => kind === value) ?? null)}
        clearable
      />
      <Select
        label={t("suggestions.filter.condition")}
        placeholder={waiting ? t("common.state.any") : t("suggestions.filter.conditionNeedsWaiting")}
        data={SUGGESTION_CONDITIONS.map((condition) => ({ value: condition, label: t(`suggestions.condition.${condition}`) }))}
        value={waiting ? state.condition : null}
        onChange={(value) => state.setCondition(SUGGESTION_CONDITIONS.find((condition) => condition === value) ?? null)}
        disabled={!waiting}
        clearable
      />
      <DatabaseSchemaSelects
        databaseId={state.databaseId}
        schemaId={state.schemaId}
        onDatabaseChange={state.setDatabaseId}
        onSchemaChange={state.setSchemaId}
      />
      {state.activeCount > 0 && (
        <Button variant="subtle" color="gray" onClick={state.clear}>
          {t("catalog.filter.clearAll")}
        </Button>
      )}
    </FilterPanel>
  );
}
