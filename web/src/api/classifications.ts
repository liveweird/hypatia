// The administrator-curated classification registry.

import { jsonRequest, voidRequest } from "./http";
import type { components } from "./schema";

type Schemas = components["schemas"];
export type Classification = Schemas["ClassificationResponse"];
export type ClassificationRequest = Schemas["ClassificationRequest"];
export type ClassificationCategory = Schemas["ClassificationCategory"];
export type ClassificationColor = Schemas["ClassificationColor"];

export const CLASSIFICATION_CATEGORIES: ReadonlyArray<ClassificationCategory> = [
  "CONFIDENTIALITY",
  "REGULATION",
  "OTHER",
];
export const CLASSIFICATION_COLORS: ReadonlyArray<ClassificationColor> = [
  "gray",
  "red",
  "pink",
  "grape",
  "violet",
  "indigo",
  "blue",
  "cyan",
  "teal",
  "green",
  "lime",
  "yellow",
  "orange",
  "dark",
];

/** The one query key of the registry: every picker, filter and the admin page read the same cache entry. */
export const CLASSIFICATIONS_KEY = ["classifications"] as const;

export async function listClassifications(): Promise<Classification[]> {
  const list = await jsonRequest<Schemas["ClassificationList"]>("/api/v1/classifications");
  return list.items;
}

export function createClassification(body: ClassificationRequest): Promise<Classification> {
  return jsonRequest("/api/v1/classifications", { method: "POST", body: JSON.stringify(body) });
}

export function updateClassification(id: number, body: ClassificationRequest): Promise<void> {
  return voidRequest(`/api/v1/classifications/${id}`, { method: "PUT", body: JSON.stringify(body) });
}

export function deleteClassification(id: number): Promise<void> {
  return voidRequest(`/api/v1/classifications/${id}`, { method: "DELETE" });
}
