import { Paper, Stack, Table, Text, Title } from "@mantine/core";
import type { ParseKeys } from "i18next";
import { useTranslation } from "react-i18next";
import type { KeyKind } from "../api/assets";
import type { components } from "../api/schema";
import { keyboardScroll } from "../utils/keyboardScroll";
import DataTable from "./DataTable";

type TableKey = components["schemas"]["TableKey"];

const KIND_LABELS: Record<KeyKind, ParseKeys> = {
  PRIMARY_KEY: "assets.keyKind.PRIMARY_KEY",
  UNIQUE: "assets.keyKind.UNIQUE",
  CHECK: "assets.keyKind.CHECK",
  INDEX: "assets.keyKind.INDEX",
  SORTING_KEY: "assets.keyKind.SORTING_KEY",
  PARTITION_KEY: "assets.keyKind.PARTITION_KEY",
};

/** A table's keys and indexes as the database declares them. */
export default function AssetKeys({ keys }: { keys: ReadonlyArray<TableKey> }) {
  const { t } = useTranslation();
  if (keys.length === 0) return null;
  const title = t("assets.page.keys");
  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Title order={3} size="h4">
          {title}
        </Title>
        <Table.ScrollContainer minWidth={500} scrollAreaProps={keyboardScroll(title)}>
          <DataTable label={title}>
            <Table.Thead>
              <Table.Tr>
                <Table.Th>{t("common.field.name")}</Table.Th>
                <Table.Th>{t("assets.field.keyKind")}</Table.Th>
                <Table.Th>{t("assets.page.keyColumns")}</Table.Th>
                <Table.Th>{t("assets.page.keyDefinition")}</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {keys.map((key) => (
                <Table.Tr key={`${key.kind}:${key.name}`}>
                  <Table.Td>
                    <Text size="sm" fw={500}>
                      {key.name}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm">{t(KIND_LABELS[key.kind])}</Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" ff="monospace">
                      {key.columns.join(", ")}
                    </Text>
                  </Table.Td>
                  <Table.Td>
                    <Text size="sm" c="dimmed" ff="monospace">
                      {key.definition ?? ""}
                    </Text>
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </DataTable>
        </Table.ScrollContainer>
      </Stack>
    </Paper>
  );
}
