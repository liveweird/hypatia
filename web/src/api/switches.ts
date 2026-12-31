// What an administrator turns on and off for the whole installation: the access of agents and the telemetry.

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type AppSwitchName = Schemas["AppSwitchName"];

/** Every switch, which only an administrator is told. */
export const SWITCHES_KEY = ["switches"] as const;

/** ADMIN: every switch, with who changed it last. */
export function listSwitches(): Promise<Schemas["AppSwitchList"]> {
  return jsonRequest("/api/v1/switches");
}

/** ADMIN: turns a switch on or off. The answer says nothing: read the switches again. */
export async function setSwitch(name: AppSwitchName, enabled: boolean): Promise<void> {
  const body: Schemas["AppSwitchRequest"] = { enabled };
  await voidRequest(`/api/v1/switches/${name}`, { method: "PUT", body: JSON.stringify(body) });
}
