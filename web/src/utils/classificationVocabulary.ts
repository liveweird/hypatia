import type { ParseKeys } from "i18next";
import type { ClassificationCategory } from "../api/classifications";

export const CATEGORY_KEYS: Record<ClassificationCategory, ParseKeys> = {
  CONFIDENTIALITY: "classifications.category.CONFIDENTIALITY",
  REGULATION: "classifications.category.REGULATION",
  OTHER: "classifications.category.OTHER",
};
