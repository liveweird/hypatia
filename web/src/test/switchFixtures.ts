import type { components } from "../api/schema";

type Schemas = components["schemas"];

/** `GET /switches` as the server answers it: both on and never changed, unless said otherwise. */
export function switches(
  enabled: Partial<Record<Schemas["AppSwitchName"], boolean>> = {},
  change: Partial<Pick<Schemas["AppSwitchState"], "updatedAt" | "updatedByName">> = {},
): Schemas["AppSwitchList"] {
  const names: Schemas["AppSwitchName"][] = ["AGENT_ACCESS", "TELEMETRY"];
  return {
    items: names.map((name) => ({ name, enabled: enabled[name] ?? true, updatedAt: null, updatedByName: null, ...change })),
  };
}
