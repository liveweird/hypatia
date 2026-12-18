import { useTranslation } from "react-i18next";
import { Badge, Stack, Text } from "@mantine/core";
import type { TelemetryCurrent, TelemetryProcess, TelemetryRange } from "../api/telemetry";
import { formatCount } from "../utils/telemetryFormat";
import { processName, usageOf } from "../utils/telemetryNames";
import { oneSet, pressureColumns } from "../utils/telemetryTrend";
import { FirstSampleNote } from "./TelemetryMemorySection";
import TelemetryProcessHeader from "./TelemetryProcessHeader";
import TelemetryTrend from "./TelemetryTrend";
import TelemetryValueTable from "./TelemetryValueTable";

/** A refusal count: the bare number at zero, a red badge above it (the number is the text; the row's label says what was refused). */
function Refusals({ count }: { count: number | null }) {
  if (count == null || count === 0) return <>{formatCount(count)}</>;
  return (
    <Badge color="red" variant="light">
      {formatCount(count)}
    </Badge>
  );
}

function ProcessPressure({ process, current }: { process: TelemetryProcess; current: TelemetryCurrent }) {
  const { t, i18n } = useTranslation();
  const p = process.pressure;
  const { limits } = current;
  const integration = limits.integrationEnabled && limits.integrationPermits != null;
  return (
    <Stack gap="xs">
      <TelemetryProcessHeader process={process} />
      {process.sampledAt == null ? (
        <FirstSampleNote />
      ) : (
        <>
          <TelemetryValueTable
            label={t("telemetry.pressure.tableAria", { process: processName(process, t, i18n.language) })}
            rows={[
              { label: t("telemetry.pressure.importRunning"), value: usageOf(t, p.importRunning, limits.importPermits) },
              { label: t("telemetry.pressure.importRefusals"), value: <Refusals count={p.importRefusals} /> },
              { label: t("telemetry.pressure.connectorActive"), value: usageOf(t, p.connectorActive, limits.connectorWorkers) },
              { label: t("telemetry.pressure.connectorQueued"), value: usageOf(t, p.connectorQueued, limits.connectorQueueCapacity) },
              ...(integration
                ? [
                    { label: t("telemetry.pressure.integrationInUse"), value: usageOf(t, p.integrationInUse, limits.integrationPermits ?? 0) },
                    { label: t("telemetry.pressure.integrationRefusals"), value: <Refusals count={p.integrationRefusals} /> },
                  ]
                : []),
            ]}
          />
          {!integration && (
            <Text size="xs" c="dimmed">
              {t("telemetry.pressure.integrationOff")}
            </Text>
          )}
        </>
      )}
    </Stack>
  );
}

/** Pressure: how close each bounded thing is to its limit - "n of N" rows per process, refusal counts of the latest interval - and the refusals' trend. */
export default function TelemetryPressureSection({ current, range, active }: { current: TelemetryCurrent; range: TelemetryRange; active: boolean }) {
  const { t } = useTranslation();
  return (
    <Stack gap="md">
      {current.processes.length === 0 ? (
        <FirstSampleNote />
      ) : (
        current.processes.map((process) => <ProcessPressure key={process.id} process={process} current={current} />)
      )}
      <TelemetryTrend group="pressure" range={range} sets={(series, tr) => oneSet(pressureColumns(series, tr))} label={t("telemetry.section.pressure")} active={active} />
    </Stack>
  );
}
