import { type ReactNode } from "react";
import { Paper, SimpleGrid, Stack, Text, Title } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { Asset } from "../api/assets";
import KeyMarks from "./KeyMarks";

function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <Stack gap={0}>
      <Text size="xs" c="dimmed">
        {label}
      </Text>
      <Text size="sm" component="div">
        {children}
      </Text>
    </Stack>
  );
}

/** The structure the database itself reports about an asset; people never edit these. */
export default function AssetFacts({ asset }: { asset: Asset }) {
  const { t, i18n } = useTranslation();
  const number = (value: number | null) => (value === null ? "—" : value.toLocaleString(i18n.language));
  return (
    <Paper withBorder radius="md" p="md">
      <Stack gap="sm">
        <Title order={3} size="h4">
          {t("assets.page.facts")}
        </Title>
        <SimpleGrid cols={{ base: 1, xs: 2, md: 4 }} spacing="md">
          <Fact label={t("assets.field.kind")}>{t(`catalog.kind.${asset.kind}`)}</Fact>
          <Fact label={t("assets.field.engine")}>{t(`catalog.engine.${asset.engine}`)}</Fact>
          {asset.kind === "TABLE" && (
            <>
              <Fact label={t("assets.field.tableType")}>{asset.tableType ? t(`catalog.tableType.${asset.tableType}`) : "—"}</Fact>
              <Fact label={t("assets.field.columnCount")}>{number(asset.childCount)}</Fact>
              <Fact label={t("assets.field.rowEstimate")}>{number(asset.rowEstimate)}</Fact>
            </>
          )}
          {asset.kind === "COLUMN" && (
            <>
              <Fact label={t("assets.field.dataType")}>
                <Text span ff="monospace" size="sm">
                  {asset.dataType ?? "—"}
                </Text>
              </Fact>
              <Fact label={t("assets.field.byteLength")}>{number(asset.byteLength)}</Fact>
              <Fact label={t("assets.field.nullable")}>
                {asset.nullable === null ? "—" : asset.nullable ? t("assets.cell.yes") : t("assets.cell.no")}
              </Fact>
              <Fact label={t("assets.field.keys")}>
                <KeyMarks column={asset} />
                {!(asset.inPrimaryKey || asset.inForeignKey || asset.inUnique || asset.inIndex) && "—"}
              </Fact>
              <Fact label={t("assets.field.defaultExpression")}>
                {asset.defaultExpression ? (
                  <Text span ff="monospace" size="sm">
                    {asset.defaultExpression}
                  </Text>
                ) : (
                  "—"
                )}
              </Fact>
              <Fact label={t("assets.field.generated")}>{asset.generated ? t("assets.cell.yes") : t("assets.cell.no")}</Fact>
            </>
          )}
        </SimpleGrid>
      </Stack>
    </Paper>
  );
}
