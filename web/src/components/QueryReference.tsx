import { Alert, Box, Code, Collapse, Group, Stack, Text, UnstyledButton } from "@mantine/core";
import { useDisclosure } from "@mantine/hooks";
import { IconBook } from "@tabler/icons-react";
import type { ParseKeys, i18n } from "i18next";
import { useTranslation } from "react-i18next";
import type { QueryVocabulary } from "../api/queries";
import { useQueryVocabulary } from "../hooks/useQueryVocabulary";
import { loadErrorMessage } from "../utils/saveError";
import LoadingBlock from "./LoadingBlock";
import ToolbarToggle from "./ToolbarToggle";

type Property = QueryVocabulary["labels"][number]["properties"][number];

const TYPE_LABEL: Record<Property["type"], ParseKeys> = {
  STRING: "queries.reference.type.STRING",
  NUMBER: "queries.reference.type.NUMBER",
  BOOLEAN: "queries.reference.type.BOOLEAN",
  LIST: "queries.reference.type.LIST",
};

/** A list that grows with the installation (owners, classifications) shows its first ones; the editor completes every one. */
const MAX_SHOWN_VALUES = 20;

function valuesText(values: ReadonlyArray<string>): string {
  const shown = values.slice(0, MAX_SHOWN_VALUES).join(", ");
  return values.length > MAX_SHOWN_VALUES ? `${shown}, …` : shown;
}

function Properties({ properties }: { properties: ReadonlyArray<Property> }) {
  const { t } = useTranslation();
  if (properties.length === 0) return null;
  return (
    <Stack gap={2} component="ul" m={0} pl="md">
      {properties.map((property) => (
        <Text key={property.name} component="li" size="xs">
          <Code>{property.name}</Code> <Text component="span" size="xs" c="dimmed">{t(TYPE_LABEL[property.type])}</Text>
          {property.description && ` ${property.description}`}
          {property.values && property.values.length > 0 && (
            <Text component="span" size="xs" c="dimmed">
              {` ${t("queries.reference.values", { values: valuesText(property.values) })}`}
            </Text>
          )}
        </Text>
      ))}
    </Stack>
  );
}

/** An example's title: its stable id translated when the UI knows it, else the id read as words. */
function exampleTitle(key: string, i18n: i18n): string {
  const name = `queries.example.${key}`;
  return i18n.exists(name) ? String(i18n.t(name as ParseKeys)) : key.replace(/[_.-]+/g, " ");
}

/**
 * The collapsible language reference: the labels with their properties, the relationship types and
 * examples that load into the editor when clicked. Built from the server's vocabulary so it never drifts.
 */
export default function QueryReference({ onUseExample }: { onUseExample: (query: string) => void }) {
  const { t, i18n } = useTranslation();
  const [open, { toggle }] = useDisclosure(false);
  const vocabulary = useQueryVocabulary();
  const data = vocabulary.data;

  return (
    <Stack gap="xs">
      <Group>
        <ToolbarToggle
          icon={<IconBook size={16} />}
          label={t("queries.reference.title")}
          open={open}
          onClick={toggle}
          controlsId={open ? "query-reference" : undefined}
        />
      </Group>
      <Collapse expanded={open} id="query-reference">
        {vocabulary.isLoading && <LoadingBlock />}
        {vocabulary.isError && (
          <Alert color="red" variant="light" title={t("queries.reference.loadFailed")}>
            {loadErrorMessage(vocabulary.error, t)}
          </Alert>
        )}
        {data && (
          <Stack gap="md">
            <Stack gap="xs">
              <Text fw={600} size="sm">{t("queries.reference.labels")}</Text>
              {data.labels.map((label) => (
                <Box key={label.name}>
                  <Text size="sm">
                    <Code>{label.name}</Code> <Text component="span" size="xs" c="dimmed">{t(`catalog.kind.${label.kind}`)}</Text>
                  </Text>
                  <Properties properties={label.properties} />
                </Box>
              ))}
            </Stack>
            <Stack gap="xs">
              <Text fw={600} size="sm">{t("queries.reference.relationships")}</Text>
              {data.relationships.map((relationship) => (
                <Box key={relationship.name}>
                  <Text size="sm">
                    <Code>{relationship.name}</Code> {relationship.description}
                  </Text>
                  <Properties properties={relationship.properties} />
                </Box>
              ))}
            </Stack>
            {data.examples.length > 0 && (
              <Stack gap="xs">
                <Text fw={600} size="sm">{t("queries.reference.examples")}</Text>
                {data.examples.map((example) => (
                  <UnstyledButton
                    key={example.key}
                    onClick={() => onUseExample(example.query)}
                  >
                    <Text size="xs" c="dimmed">{exampleTitle(example.key, i18n)}</Text>
                    <Text size="xs" ff="monospace" style={{ overflowWrap: "anywhere", textAlign: "left" }}>
                      {example.query}
                    </Text>
                  </UnstyledButton>
                ))}
              </Stack>
            )}
          </Stack>
        )}
      </Collapse>
    </Stack>
  );
}
