// The administrator-kept list of owners: the teams that answer for a database, schema or table.

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Owner = Schemas["OwnerResponse"];
export type OwnerRequest = Schemas["OwnerRequest"];
export type OwnerTeam = Schemas["OwnerToadieTeam"];

/** The problem types of a `409` about an owner and its team (`documentation.yaml`); not enabled is `TOADIE_NOT_ENABLED`. */
export const OWNER_TIED = "urn:hypatia:owner-tied";
export const TOADIE_TEAM_TAKEN = "urn:hypatia:toadie-team-taken";
export const TOADIE_NOT_READY = "urn:hypatia:toadie-not-ready";

/** The one query key of the list: every picker and the admin page read the same cache entry. */
export const OWNERS_KEY = ["owners"] as const;

export async function listOwners(): Promise<Owner[]> {
  const list = await jsonRequest<Schemas["OwnerList"]>("/api/v1/owners");
  return list.items;
}

export function createOwner(body: OwnerRequest): Promise<Owner> {
  return jsonRequest("/api/v1/owners", { method: "POST", body: JSON.stringify(body) });
}

export function updateOwner(id: number, body: OwnerRequest): Promise<void> {
  return voidRequest(`/api/v1/owners/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteOwner(id: number): Promise<void> {
  return voidRequest(`/api/v1/owners/${id}`, { method: "DELETE" });
}

/** ADMIN: ties the owner to the `_team` entity of `identifier`; repeating it changes nothing, another one replaces the tie. */
export function tieOwnerToTeam(id: number, identifier: string): Promise<void> {
  const body: Schemas["OwnerTeamRequest"] = { identifier };
  return voidRequest(`/api/v1/owners/${id}/toadie-team`, { method: "PUT", body: JSON.stringify(body) });
}

/** ADMIN: takes the tie off, also where Toadie is not read; `404` where there is none. */
export function untieOwnerFromTeam(id: number): Promise<void> {
  return voidRequest(`/api/v1/owners/${id}/toadie-team`, { method: "DELETE" });
}
