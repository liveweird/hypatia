import { Group, NumberInput } from "@mantine/core";
import { useTranslation } from "react-i18next";
import type { DatabaseEngine } from "../api/databases";
import { SCAN_DEFAULT_KEYS, SCAN_DEFAULT_SECONDS, SCAN_MAX_KEYS, SCAN_MAX_SECONDS } from "../utils/limits";

/**
 * How much of a Redis one import reads: the most keys and the most seconds. Empty means the default. A scan that stops at either says
 * so in its import (it was "sampled") and leaves what it did not reach as it was.
 */
export default function RedisScanFields(props: {
  /** Only a Redis has them; for any other engine nothing is drawn. */
  engine: DatabaseEngine;
  keys: number | string;
  seconds: number | string;
  onKeys: (value: number | string) => void;
  onSeconds: (value: number | string) => void;
  keysValid: boolean;
  secondsValid: boolean;
}) {
  const { t, i18n } = useTranslation();
  const number = (value: number) => value.toLocaleString(i18n.language);
  if (props.engine !== "REDIS") return null;
  return (
    <Group align="flex-start" grow wrap="wrap">
      <NumberInput
        label={t("databases.form.scanMaxKeys")}
        description={t("databases.form.scanMaxKeysHint", { max: number(SCAN_MAX_KEYS), standard: number(SCAN_DEFAULT_KEYS) })}
        placeholder={number(SCAN_DEFAULT_KEYS)}
        value={props.keys}
        onChange={props.onKeys}
        min={1}
        max={SCAN_MAX_KEYS}
        allowDecimal={false}
        allowNegative={false}
        hideControls
        error={!props.keysValid && t("databases.form.scanLimitInvalid")}
      />
      <NumberInput
        label={t("databases.form.scanMaxSeconds")}
        description={t("databases.form.scanMaxSecondsHint", { max: number(SCAN_MAX_SECONDS), standard: number(SCAN_DEFAULT_SECONDS) })}
        placeholder={number(SCAN_DEFAULT_SECONDS)}
        value={props.seconds}
        onChange={props.onSeconds}
        min={1}
        max={SCAN_MAX_SECONDS}
        allowDecimal={false}
        allowNegative={false}
        hideControls
        error={!props.secondsValid && t("databases.form.scanLimitInvalid")}
      />
    </Group>
  );
}
