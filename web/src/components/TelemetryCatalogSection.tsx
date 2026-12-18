import { useTranslation } from "react-i18next";
import { Stack, Text } from "@mantine/core";
import type { TelemetryCurrent, TelemetryRange } from "../api/telemetry";
import { formatDateTime } from "../utils/relativeTime";
import { formatBytes, formatCount } from "../utils/telemetryFormat";
import { catalogGroupName, catalogKindName } from "../utils/telemetryNames";
import { catalogSets } from "../utils/telemetryTrend";
import TelemetryTrend from "./TelemetryTrend";
import TelemetryValueTable from "./TelemetryValueTable";

/** Catalog: what Hypatia itself takes in its database (measured hourly) - the database and each table group - and how many of each counted kind the catalog holds; two trends (bytes, counts). Sizes and counts only, never the catalogued data. */
export default function TelemetryCatalogSection({ current, range, active }: { current: TelemetryCurrent; range: TelemetryRange; active: boolean }) {
  const { t, i18n } = useTranslation();
  const { catalog } = current;
  return (
    <Stack gap="md">
      {catalog == null ? (
        <Text size="sm" c="dimmed">
          {t("telemetry.catalog.notYet")}
        </Text>
      ) : (
        <Stack gap="xs">
          <Text size="xs" c="dimmed">
            {t("telemetry.catalog.measuredAt", { time: formatDateTime(catalog.measuredAt, i18n.language) })}
          </Text>
          <TelemetryValueTable
            label={t("telemetry.catalog.sizeAria")}
            rows={[
              { label: t("telemetry.catalog.database"), value: formatBytes(catalog.databaseBytes) },
              ...catalog.groups.map((group) => ({ label: catalogGroupName(group.name, t), value: formatBytes(group.bytes) })),
            ]}
          />
          <TelemetryValueTable
            label={t("telemetry.catalog.rowsAria")}
            rows={catalog.rows.map((row) => ({ label: catalogKindName(row.name, t), value: formatCount(row.count) }))}
          />
        </Stack>
      )}
      <TelemetryTrend group="catalog" range={range} sets={catalogSets} label={t("telemetry.section.catalog")} active={active} />
    </Stack>
  );
}
