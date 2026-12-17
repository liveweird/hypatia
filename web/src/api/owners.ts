// The administrator-kept list of owners: the teams that answer for a database, schema or table.

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Owner = Schemas["OwnerResponse"];
export type OwnerRequest = Schemas["OwnerRequest"];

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
