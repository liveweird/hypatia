import { useState } from "react";
import { ActionIcon, Alert, Button, Code, Fieldset, Group, Modal, Select, SimpleGrid, Stack, Switch, Text, TextInput } from "@mantine/core";
import { IconPlus, IconTrash } from "@tabler/icons-react";
import type { ParseKeys, i18n } from "i18next";
import { useTranslation } from "react-i18next";
import type { AssetKind } from "../api/assets";
import type { QueryVocabulary } from "../api/queries";
import { useOpening } from "../hooks/useOpening";
import { useQueryVocabulary } from "../hooks/useQueryVocabulary";
import {
  EMPTY_GUIDED_QUERY,
  MAX_GUIDED_CONDITIONS,
  buildGuidedQuery,
  canChain,
  connectionOf,
  needsValue,
  operatorsOf,
  propertiesOf,
  relationsOf,
  targetsOf,
  withKind,
  withRelation,
  withTarget,
  type GuidedCondition,
  type GuidedConnection,
  type GuidedIssueCode,
  type GuidedOperator,
  type GuidedProperty,
  type GuidedQuery,
  type GuidedRelation,
  type GuidedResult,
} from "../utils/guidedQuery";
import { loadErrorMessage } from "../utils/saveError";
import LoadingBlock from "./LoadingBlock";

const KIND_LABELS: Record<AssetKind, ParseKeys> = {
  DATABASE: "queries.builder.kind.DATABASE",
  SCHEMA: "queries.builder.kind.SCHEMA",
  TABLE: "queries.builder.kind.TABLE",
  COLUMN: "queries.builder.kind.COLUMN",
};
const KINDS = Object.keys(KIND_LABELS) as AssetKind[];

const OPERATOR_LABELS: Record<GuidedOperator, ParseKeys> = {
  eq: "queries.builder.operator.eq",
  neq: "queries.builder.operator.neq",
  lt: "queries.builder.operator.lt",
  lte: "queries.builder.operator.lte",
  gt: "queries.builder.operator.gt",
  gte: "queries.builder.operator.gte",
  has: "queries.builder.operator.has",
  hasNot: "queries.builder.operator.hasNot",
  contains: "queries.builder.operator.contains",
  startsWith: "queries.builder.operator.startsWith",
  endsWith: "queries.builder.operator.endsWith",
  isNull: "queries.builder.operator.isNull",
  isNotNull: "queries.builder.operator.isNotNull",
};

const RELATION_LABELS: Record<GuidedRelation, ParseKeys> = {
  contains: "queries.builder.relation.contains",
  within: "queries.builder.relation.within",
  references: "queries.builder.relation.references",
  referencedBy: "queries.builder.relation.referencedBy",
  derivedFrom: "queries.builder.relation.derivedFrom",
  feeds: "queries.builder.relation.feeds",
  duplicates: "queries.builder.relation.duplicates",
};

const ISSUE_LABELS: Record<GuidedIssueCode, ParseKeys> = {
  kindRequired: "queries.builder.issue.kindRequired",
  propertyRequired: "queries.builder.issue.propertyRequired",
  valueRequired: "queries.builder.issue.valueRequired",
  numberInvalid: "queries.builder.issue.numberInvalid",
  queryTooLong: "queries.builder.issue.queryTooLong",
};

/** The properties whose values the rest of the app has words for. */
const VALUE_LABELS: Record<string, string> = { engine: "catalog.engine", origin: "catalog.origin", tableType: "catalog.tableType" };

/** A text the UI may not have for a newer server's vocabulary reads as the server's own word. */
function wordOr(i18n: i18n, key: string, fallback: string): string {
  return i18n.exists(key) ? String(i18n.t(key as ParseKeys)) : fallback;
}

type ValueFieldProps = { property: GuidedProperty | undefined; value: string; error?: string; onChange: (value: string) => void };

function ValueField({ property, value, error, onChange }: ValueFieldProps) {
  const { t, i18n } = useTranslation();
  const label = t("queries.builder.value");
  const values = property?.type === "BOOLEAN" ? ["true", "false"] : property?.values;
  if (!property || !values) {
    return (
      <TextInput
        label={label}
        value={value}
        onChange={(e) => onChange(e.currentTarget.value)}
        error={error}
        disabled={!property}
        inputMode={property?.type === "NUMBER" ? "decimal" : undefined}
      />
    );
  }
  const text = (one: string) => {
    if (property.type === "BOOLEAN") return t(one === "true" ? "assets.cell.yes" : "assets.cell.no");
    const known = VALUE_LABELS[property.name];
    return known ? wordOr(i18n, `${known}.${one}`, one) : one;
  };
  return (
    <Select
      label={label}
      data={values.map((one) => ({ value: one, label: text(one) }))}
      value={value || null}
      onChange={(next) => onChange(next ?? "")}
      error={error}
      searchable
      allowDeselect={false}
    />
  );
}

type ConditionsProps = {
  legend: string;
  path: string;
  conditions: GuidedCondition[];
  properties: GuidedProperty[];
  issue: (path: string) => string | undefined;
  onChange: (conditions: GuidedCondition[]) => void;
};

function Conditions({ legend, path, conditions, properties, issue, onChange }: ConditionsProps) {
  const { t, i18n } = useTranslation();
  const replace = (index: number, next: GuidedCondition) => onChange(conditions.map((one, i) => (i === index ? next : one)));
  const start = (name: string): GuidedCondition => {
    const property = properties.find((one) => one.name === name);
    return { property: name, operator: property ? operatorsOf(property)[0] : "eq", value: property?.type === "BOOLEAN" ? "true" : "" };
  };
  return (
    <Fieldset legend={legend} style={{ minInlineSize: 0 }}>
      <Stack gap="sm">
        {conditions.some((one) => properties.some((p) => p.name === one.property && p.type === "STRING" && !p.values)) && (
          <Text size="xs" c="dimmed">
            {t("queries.builder.caseHint")}
          </Text>
        )}
        {conditions.map((condition, index) => {
          const property = properties.find((one) => one.name === condition.property);
          return (
            <Group key={index} align="flex-start" wrap="nowrap" gap="xs" role="group" aria-label={t("queries.builder.conditionLabel", { number: index + 1 })}>
              <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs" style={{ flex: 1, minWidth: 0 }}>
                <Select
                  label={t("queries.builder.property")}
                  data={properties.map((one) => ({ value: one.name, label: wordOr(i18n, `queries.builder.name.${one.name}`, one.name) }))}
                  value={condition.property || null}
                  onChange={(name) => name && replace(index, start(name))}
                  error={issue(`${path}.${index}.property`)}
                  searchable
                  allowDeselect={false}
                />
                <Select
                  label={t("queries.builder.operatorLabel")}
                  data={property ? operatorsOf(property).map((one) => ({ value: one, label: t(OPERATOR_LABELS[one]) })) : []}
                  value={property ? condition.operator : null}
                  onChange={(next) => next && replace(index, { ...condition, operator: next as GuidedOperator })}
                  disabled={!property}
                  allowDeselect={false}
                />
                {needsValue(condition.operator) && (
                  <ValueField
                    property={property}
                    value={condition.value}
                    error={issue(`${path}.${index}.value`)}
                    onChange={(value) => replace(index, { ...condition, value })}
                  />
                )}
              </SimpleGrid>
              <ActionIcon
                variant="subtle"
                color="gray"
                mt={26}
                aria-label={t("queries.builder.removeCondition", { number: index + 1 })}
                onClick={() => onChange(conditions.filter((_, i) => i !== index))}
              >
                <IconTrash size={16} />
              </ActionIcon>
            </Group>
          );
        })}
        <Group>
          <Button
            variant="default"
            size="xs"
            leftSection={<IconPlus size={14} />}
            disabled={conditions.length >= MAX_GUIDED_CONDITIONS}
            onClick={() => onChange([...conditions, { property: "", operator: "eq", value: "" }])}
          >
            {t("queries.builder.addCondition")}
          </Button>
        </Group>
      </Stack>
    </Fieldset>
  );
}

type ConnectionProps = {
  kind: AssetKind;
  connection: GuidedConnection | null;
  vocabulary: QueryVocabulary;
  issue: (path: string) => string | undefined;
  onChange: (connection: GuidedConnection | null) => void;
};

function Connection({ kind, connection, vocabulary, issue, onChange }: ConnectionProps) {
  const { t } = useTranslation();
  const relations = relationsOf(kind);
  return (
    <Stack gap="sm">
      <Switch
        label={t("queries.builder.connect")}
        description={t("queries.builder.connectHint")}
        checked={connection !== null}
        onChange={(e) => onChange(e.currentTarget.checked ? connectionOf(kind, relations[0]) : null)}
      />
      {connection && (
        <>
          <SimpleGrid cols={{ base: 1, sm: 3 }} spacing="xs">
            <Select
              label={t("queries.builder.presence")}
              data={[
                { value: "present", label: t("queries.builder.present") },
                { value: "absent", label: t("queries.builder.absent") },
              ]}
              value={connection.absent ? "absent" : "present"}
              onChange={(next) => onChange({ ...connection, absent: next === "absent" })}
              allowDeselect={false}
            />
            <Select
              label={t("queries.builder.relationLabel")}
              data={relations.map((one) => ({ value: one, label: t(RELATION_LABELS[one]) }))}
              value={connection.relation}
              onChange={(next) => next && onChange(withRelation(connection, kind, next as GuidedRelation, vocabulary))}
              allowDeselect={false}
            />
            <Select
              label={t("queries.builder.target")}
              data={targetsOf(kind, connection.relation).map((one) => ({ value: one, label: t(KIND_LABELS[one]) }))}
              value={connection.target}
              onChange={(next) => next && onChange(withTarget(connection, kind, next as AssetKind, vocabulary))}
              allowDeselect={false}
            />
          </SimpleGrid>
          {canChain(kind, connection) && (
            <Switch
              label={t("queries.builder.chain")}
              checked={connection.chain}
              onChange={(e) => onChange({ ...connection, chain: e.currentTarget.checked })}
            />
          )}
          <Conditions
            legend={t("queries.builder.targetConditions")}
            path="connection.conditions"
            conditions={connection.conditions}
            properties={propertiesOf(vocabulary, connection.target)}
            issue={issue}
            onChange={(conditions) => onChange({ ...connection, conditions })}
          />
        </>
      )}
    </Stack>
  );
}

function Preview({ result }: { result: GuidedResult }) {
  const { t } = useTranslation();
  const tooLong = result.issues.some((issue) => issue.code === "queryTooLong");
  return (
    <Stack gap={4}>
      <Text size="sm" fw={500}>
        {t("queries.builder.preview")}
      </Text>
      {tooLong ? (
        <Alert color="red" variant="light">
          {t(ISSUE_LABELS.queryTooLong)}
        </Alert>
      ) : result.query ? (
        <Code block role="region" aria-label={t("queries.builder.preview")}>
          {result.query}
        </Code>
      ) : (
        <Text size="sm" c="dimmed">
          {t("queries.builder.emptyPreview")}
        </Text>
      )}
    </Stack>
  );
}

type Props = { opened: boolean; replaces: boolean; onClose: () => void; onUse: (query: string) => void };

/** A form for a simple question, for those who do not write the query language. `replaces` warns that the editor has a text. */
export default function GuidedQueryModal({ opened, onClose, ...form }: Props) {
  const { t } = useTranslation();
  const vocabulary = useQueryVocabulary();
  const opening = useOpening(opened);
  return (
    <Modal opened={opened} onClose={onClose} title={t("queries.builder.title")} size="xl" centered>
      {vocabulary.data ? (
        <GuidedQueryForm key={opening} vocabulary={vocabulary.data} onClose={onClose} {...form} />
      ) : vocabulary.isError ? (
        <Alert color="red" variant="light" title={t("queries.builder.loadFailed")}>
          {loadErrorMessage(vocabulary.error, t)}
        </Alert>
      ) : (
        <LoadingBlock />
      )}
    </Modal>
  );
}

/** Mounted per opening, so every question starts from an empty form. */
function GuidedQueryForm({ vocabulary, replaces, onClose, onUse }: Omit<Props, "opened"> & { vocabulary: QueryVocabulary }) {
  const { t } = useTranslation();
  const [guided, setGuided] = useState<GuidedQuery>(EMPTY_GUIDED_QUERY);
  // Nothing is red before somebody tried to use the query: an empty field is simply not filled in yet.
  const [tried, setTried] = useState(false);
  const result = buildGuidedQuery(guided, vocabulary);
  const issue = (path: string) => {
    const found = tried ? result.issues.find((one) => one.path === path) : undefined;
    return found && t(ISSUE_LABELS[found.code]);
  };
  const { kind, connection } = guided;
  const use = () => {
    setTried(true);
    if (result.query === "") return;
    onUse(result.query);
    onClose();
  };

  return (
    <Stack gap="md" style={{ minWidth: 0 }}>
      <Select
        label={t("queries.builder.find")}
        placeholder={t("queries.builder.findPlaceholder")}
        data={KINDS.map((one) => ({ value: one, label: t(KIND_LABELS[one]) }))}
        value={kind}
        onChange={(next) => next && setGuided(withKind(guided, next as AssetKind, vocabulary))}
        error={issue("kind")}
        allowDeselect={false}
        data-autofocus
      />
      {kind && (
        <>
          <Conditions
            legend={t("queries.builder.conditions")}
            path="conditions"
            conditions={guided.conditions}
            properties={propertiesOf(vocabulary, kind)}
            issue={issue}
            onChange={(conditions) => setGuided({ ...guided, conditions })}
          />
          <Connection
            kind={kind}
            connection={connection}
            vocabulary={vocabulary}
            issue={issue}
            onChange={(next) => setGuided({ ...guided, connection: next })}
          />
          {connection && !connection.absent && (
            <Select
              label={t("queries.builder.returns")}
              data={[
                { value: "start", label: t(KIND_LABELS[kind]) },
                { value: "target", label: t("queries.builder.returnsTarget", { kind: t(KIND_LABELS[connection.target]) }) },
                { value: "both", label: t("queries.builder.returnsBoth") },
              ]}
              value={guided.returns}
              onChange={(next) => next && setGuided({ ...guided, returns: next as GuidedQuery["returns"] })}
              allowDeselect={false}
            />
          )}
        </>
      )}
      <Preview result={result} />
      {replaces && (
        <Text size="sm" c="dimmed">
          {t("queries.builder.replaceHint")}
        </Text>
      )}
      <Group justify="flex-end" gap="sm">
        <Button variant="default" onClick={onClose}>
          {t("common.action.cancel")}
        </Button>
        <Button onClick={use}>{t("queries.builder.use")}</Button>
      </Group>
    </Stack>
  );
}
