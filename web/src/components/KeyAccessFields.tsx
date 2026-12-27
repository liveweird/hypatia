import { Alert, Loader, MultiSelect, Pill, Radio, Select, Stack, Text } from "@mantine/core";
import type { Ref } from "react";
import { useQuery } from "@tanstack/react-query";
import { useTranslation } from "react-i18next";
import { ALL_DATABASES_KEY, listAllDatabases } from "../api/databases";
import type { IntegrationScope } from "../api/integrationClients";
import { type AccessDraft, changesAmongSeen, SCOPE_BADGES, SCOPES, withSees } from "../utils/keyAccess";
import { KEY_DATABASES_MAX } from "../utils/limits";
import { loadErrorMessage } from "../utils/saveError";

/** How many databases the dropdown draws at once: the rest is found by typing. */
const OPTIONS_SHOWN = 100;

/**
 * A key's access, as the create form and the edit dialog ask for it: its scope, the databases it sees and, unless it only reads,
 * those it changes. The databases are read only once a list has to be chosen.
 */
export default function KeyAccessFields({
  value,
  onChange,
  disabled = false,
  scopeRef,
}: {
  value: AccessDraft;
  onChange: (value: AccessDraft) => void;
  disabled?: boolean;
  /** The first field, for a caller that sends the person back to the top. */
  scopeRef?: Ref<HTMLInputElement>;
}) {
  const { t } = useTranslation();
  const writes = value.scope !== "read";
  const changesChosen = writes && !value.changesAll;
  const databases = useQuery({
    queryKey: ALL_DATABASES_KEY,
    queryFn: listAllDatabases,
    enabled: !value.seesAll || changesChosen,
  });
  const names = new Map(databases.data?.map((database) => [database.id, database.name]));
  const offered = [...names.keys()];
  const changes = changesAmongSeen(value);
  const loading = databases.isLoading;

  /** A chosen database has to be named even when its name is not there (yet, or because the list could not be read). */
  const nameOf = (id: number) => names.get(id) ?? (loading ? t("common.loading") : t("integration.access.unknown", { id }));
  const options = (ids: number[], chosen: number[]) => [...new Set([...ids, ...chosen])].map((id) => ({ value: String(id), label: nameOf(id) }));

  const picker = (label: string, ids: number[], chosen: number[], nothing: string, choose: (chosen: number[]) => void) => {
    let note: string | undefined;
    if (chosen.length === 0) note = nothing;
    else if (chosen.length >= KEY_DATABASES_MAX) note = t("integration.access.full", { max: KEY_DATABASES_MAX });
    return (
      <MultiSelect
        label={label}
        description={note}
        placeholder={t("integration.access.search")}
        data={options(ids, chosen)}
        value={chosen.map(String)}
        onChange={(next) => choose(next.map(Number))}
        // Enter picks the marked database; without one it must not send the form this field stands in.
        onKeyDown={(event) => {
          if (event.key === "Enter") event.preventDefault();
        }}
        searchable
        nothingFoundMessage={loading ? undefined : t("integration.access.noMatch")}
        limit={OPTIONS_SHOWN}
        maxValues={KEY_DATABASES_MAX}
        // Two long names may start alike: an option wraps, and a chosen one, which may be cut, has its whole name as the title.
        styles={{ option: { overflowWrap: "anywhere" } }}
        renderPill={({ value: id, onRemove }) => (
          <Pill title={nameOf(Number(id))} withRemoveButton onRemove={onRemove} disabled={disabled}>
            {nameOf(Number(id))}
          </Pill>
        )}
        rightSection={loading ? <Loader size="xs" role="status" aria-label={t("common.loading")} /> : undefined}
        disabled={disabled}
      />
    );
  };

  const reach = (label: string, all: boolean, allLabel: string, choose: (all: boolean) => void) => (
    <Radio.Group label={label} value={all ? "all" : "chosen"} onChange={(next) => choose(next === "all")}>
      <Stack gap="xs" mt={4}>
        <Radio value="all" label={allLabel} disabled={disabled} />
        <Radio value="chosen" label={t("integration.access.chosen")} disabled={disabled} />
      </Stack>
    </Radio.Group>
  );

  return (
    <Stack gap="md">
      <Select
        ref={scopeRef}
        label={t("integration.scope")}
        description={t(SCOPE_BADGES[value.scope].hint)}
        data={SCOPES.map((scope) => ({ value: scope, label: t(SCOPE_BADGES[scope].label) }))}
        value={value.scope}
        onChange={(scope) => onChange({ ...value, scope: (scope as IntegrationScope | null) ?? "read" })}
        allowDeselect={false}
        disabled={disabled}
        data-autofocus
      />
      {reach(t("integration.access.sees"), value.seesAll, t("integration.access.seesAll"), (seesAll) => onChange({ ...value, seesAll }))}
      {!value.seesAll && (
        <>
          {picker(t("integration.access.seesDatabases"), offered, value.sees, t("integration.access.seesNothing"), (sees) =>
            onChange(withSees(value, sees)),
          )}
          <Text size="sm">
            {t("integration.access.hidden")}
            {writes && ` ${t("integration.access.hiddenName")}`}
          </Text>
          <Text size="sm">{t("integration.access.registries")}</Text>
        </>
      )}
      {writes &&
        reach(t("integration.access.changes"), value.changesAll, t("integration.access.changesAll"), (changesAll) =>
          onChange({ ...value, changesAll }),
        )}
      {changesChosen &&
        picker(
          t("integration.access.changesDatabases"),
          // By name, as the list of what it sees; one whose name is not there goes last.
          value.seesAll ? offered : [...offered.filter((id) => value.sees.includes(id)), ...value.sees],
          changes,
          t("integration.access.changesNothing"),
          (next) => onChange({ ...value, changes: next }),
        )}
      {writes && (!value.seesAll || !value.changesAll) && <Text size="sm">{t("integration.access.created")}</Text>}
      {databases.isError && (!value.seesAll || changesChosen) && (
        <Alert color="red" variant="light" title={t("databases.loadFailed")}>
          {loadErrorMessage(databases.error, t)}
        </Alert>
      )}
    </Stack>
  );
}
