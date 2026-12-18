import { useState } from "react";
import type { Database } from "../api/databases";
import { SCAN_DEFAULT_KEYS, SCAN_DEFAULT_SECONDS, SCAN_MAX_KEYS, SCAN_MAX_SECONDS } from "../utils/limits";
import { scanLimit, scanLimitStart } from "../utils/scanLimits";

/** The two limits a Redis import is held to, as the form has them: what stands in the fields, whether it can be sent, and what is. */
export function useScanLimits(stored: Database["connection"], redis: boolean) {
  const [keys, setKeys] = useState<number | string>(scanLimitStart(stored?.scanMaxKeys, SCAN_DEFAULT_KEYS));
  const [seconds, setSeconds] = useState<number | string>(scanLimitStart(stored?.scanMaxSeconds, SCAN_DEFAULT_SECONDS));
  const keysLimit = scanLimit(keys, SCAN_MAX_KEYS, SCAN_DEFAULT_KEYS);
  const secondsLimit = scanLimit(seconds, SCAN_MAX_SECONDS, SCAN_DEFAULT_SECONDS);
  return {
    keys,
    seconds,
    setKeys,
    setSeconds,
    keysValid: keysLimit.valid,
    secondsValid: secondsLimit.valid,
    /** Anything but Redis has no limits, and the server refuses them there. */
    valid: !redis || (keysLimit.valid && secondsLimit.valid),
    body: redis ? { scanMaxKeys: keysLimit.send, scanMaxSeconds: secondsLimit.send } : {},
  };
}
