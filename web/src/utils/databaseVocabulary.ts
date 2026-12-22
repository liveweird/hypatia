import type { ParseKeys, TFunction } from "i18next";
import type { ConnectionProblem, SyncChange, SyncRun, TlsMode } from "../api/databases";

/** Plain-language reasons a database could not be read; the driver's own text never reaches the page. */
export const PROBLEM_KEYS: Record<ConnectionProblem, ParseKeys> = {
  UNREACHABLE: "databases.problem.UNREACHABLE",
  TLS_FAILED: "databases.problem.TLS_FAILED",
  CERTIFICATE_NOT_TRUSTED: "databases.problem.CERTIFICATE_NOT_TRUSTED",
  CERTIFICATE_OTHER_HOST: "databases.problem.CERTIFICATE_OTHER_HOST",
  CERTIFICATE_EXPIRED: "databases.problem.CERTIFICATE_EXPIRED",
  PASSWORD_WITHHELD: "databases.problem.PASSWORD_WITHHELD",
  PASSWORD_UNREADABLE: "databases.problem.PASSWORD_UNREADABLE",
  PASSWORD_REQUIRED: "databases.problem.PASSWORD_REQUIRED",
  PASSWORD_NOT_SET: "databases.problem.PASSWORD_NOT_SET",
  AUTHENTICATION_FAILED: "databases.problem.AUTHENTICATION_FAILED",
  DATABASE_NOT_FOUND: "databases.problem.DATABASE_NOT_FOUND",
  PERMISSION_DENIED: "databases.problem.PERMISSION_DENIED",
  TIMED_OUT: "databases.problem.TIMED_OUT",
  TOO_LARGE: "databases.problem.TOO_LARGE",
  INVALID_DOCUMENT: "databases.problem.INVALID_DOCUMENT",
  UNEXPECTED_SERVER: "databases.problem.UNEXPECTED_SERVER",
  INTERRUPTED: "databases.problem.INTERRUPTED",
  FAILED: "databases.problem.FAILED",
};

export const SYNC_STATUS: Record<SyncRun["status"], { label: ParseKeys; color: string }> = {
  RUNNING: { label: "databases.status.RUNNING", color: "gray" },
  SUCCEEDED: { label: "databases.status.SUCCEEDED", color: "teal" },
  FAILED: { label: "databases.status.FAILED", color: "red" },
};

export const SYNC_SOURCE_KEYS: Record<SyncRun["source"], ParseKeys> = {
  CONNECTION: "databases.source.CONNECTION",
  DOCUMENT: "databases.source.DOCUMENT",
};

export const TLS_KEYS: Record<TlsMode, ParseKeys> = {
  DISABLED: "databases.tls.DISABLED",
  REQUIRED: "databases.tls.REQUIRED",
  VERIFIED: "databases.tls.VERIFIED",
};

export const CHANGE_ACTIONS: Record<SyncChange["action"], { label: ParseKeys; color: string }> = {
  ADDED: { label: "databases.change.ADDED", color: "teal" },
  RESTORED: { label: "databases.change.RESTORED", color: "teal" },
  REMOVED: { label: "databases.change.REMOVED", color: "orange" },
  RENAMED: { label: "databases.change.RENAMED", color: "gray" },
  CHANGED: { label: "databases.change.CHANGED", color: "gray" },
};

/** The fields a `CHANGED` change can name; an unknown future field falls back to its raw name. */
export const CHANGED_FIELD_KEYS: Record<string, ParseKeys> = {
  name: "databases.field.name",
  comment: "databases.field.comment",
  tableType: "databases.field.tableType",
  dataType: "databases.field.dataType",
  nullable: "databases.field.nullable",
  defaultExpression: "databases.field.defaultExpression",
  allowedValues: "databases.field.allowedValues",
  generated: "databases.field.generated",
  keys: "databases.field.keys",
  references: "databases.field.references",
  derivedFrom: "databases.field.derivedFrom",
};

export type DetailEntry =
  | { type: "change"; field: string; from?: string; to?: string }
  | { type: "list"; field: string; added: string[]; removed: string[] }
  // A field listed as changed whose values are too long to carry.
  | { type: "named"; field: string };

const splitList = (value: string | undefined) => (value ? value.split(",").map((part) => part.trim()).filter((part) => part !== "") : []);

/**
 * What a `RENAMED` or `CHANGED` change holds: `changed` lists the field names, and each field has `.from`/`.to`
 * (or `.added`/`.removed` for `keys`, `references` and `derivedFrom`). A rename has no `changed`, only `name.from`/`name.to`.
 */
export function changeDetails(details: Record<string, string>): DetailEntry[] {
  const fields =
    details.changed !== undefined
      ? splitList(details.changed)
      : [...new Set(Object.keys(details).flatMap((key) => (/^(.+)\.(from|to)$/.exec(key) ?? []).slice(1, 2)))];
  return fields.map((field): DetailEntry => {
    if (`${field}.added` in details || `${field}.removed` in details) {
      return {
        type: "list",
        field,
        added: splitList(details[`${field}.added`]),
        removed: splitList(details[`${field}.removed`]),
      };
    }
    if (`${field}.from` in details || `${field}.to` in details) {
      return { type: "change", field, from: details[`${field}.from`], to: details[`${field}.to`] };
    }
    return { type: "named", field };
  });
}

/** Hours between scheduled imports, as the form offers them. */
export const IMPORT_INTERVALS: ReadonlyArray<number> = [1, 6, 12, 24, 168];

const INTERVAL_KEYS: Record<number, ParseKeys> = {
  1: "databases.schedule.hour",
  6: "databases.schedule.sixHours",
  12: "databases.schedule.twelveHours",
  24: "databases.schedule.day",
  168: "databases.schedule.week",
};

export function intervalLabel(hours: number, t: TFunction): string {
  const key = INTERVAL_KEYS[hours];
  return key ? t(key) : t("databases.schedule.other", { hours });
}
