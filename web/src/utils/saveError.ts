import type { ParseKeys, TFunction } from "i18next";
import { ApiError, isTimeoutError } from "../api/http";

export interface SaveErrorKeys {
  /** 401 — omit to route it through the generic fallbacks (the login page's wrong-credentials). */
  unauthorized?: ParseKeys;
  /** 429 — omit to route it through the generic fallbacks (the login page's account lockout). */
  tooManyRequests?: ParseKeys;
  /** 403. Omit only when the page routes a 403 through the generic fallbacks. */
  forbidden?: ParseKeys;
  /** 404 — omit to route it through the generic fallbacks. */
  notFound?: ParseKeys;
  /** 409 — omit to route it through the generic fallbacks. */
  conflict?: ParseKeys;
  /** 400 — omit to route it through the generic fallbacks. */
  invalid?: ParseKeys;
  /** 503 — omit to route it through the generic fallbacks (mail-less deployments answer 503). */
  unavailable?: ParseKeys;
  /** Any otherwise-unmatched ApiError status; interpolates {{status}}. */
  failedStatus?: ParseKeys;
  /** Generic + network fallback. */
  failed: ParseKeys;
}

const DATABASE_BUSY_TYPE = "urn:hypatia:database-busy";

/**
 * The databases a `409` says are being imported or changed, none where a key's databases were free again by the time the server
 * looked; null for any other failure.
 */
export function busyDatabases(err: unknown): string[] | null {
  if (!(err instanceof ApiError) || err.type !== DATABASE_BUSY_TYPE) return null;
  const names = (err.body as { databases?: unknown }).databases;
  return Array.isArray(names) ? names.filter((name): name is string => typeof name === "string") : [];
}

/**
 * Whether this request changed nothing because a database is being imported or changed. That `409` is no conflict with what is there:
 * what is on screen stays, nothing is read again for it, and the same request may succeed a moment later.
 */
export function isDatabaseBusy(err: unknown): boolean {
  return busyDatabases(err) !== null;
}

/**
 * Maps a mutation failure to the page's fixed vocabulary — never render error.message. A busy database is said the same wherever
 * it is met, before anything a page has for the status. The words are of this one request: a run may have saved others before it.
 */
export function saveErrorMessage(err: unknown, t: TFunction, keys: SaveErrorKeys): string {
  const busy = busyDatabases(err);
  if (busy) return busy.length > 0 ? t("common.error.databaseBusy", { name: busy[0] }) : t("common.error.databaseBusyUnnamed");
  if (err instanceof ApiError) {
    if (err.status === 401 && keys.unauthorized) return t(keys.unauthorized);
    if (err.status === 429 && keys.tooManyRequests) return t(keys.tooManyRequests);
    if (err.status === 403 && keys.forbidden) return t(keys.forbidden);
    if (err.status === 404 && keys.notFound) return t(keys.notFound);
    if (err.status === 409 && keys.conflict) return t(keys.conflict);
    if (err.status === 400 && keys.invalid) return t(keys.invalid);
    if (err.status === 503 && keys.unavailable) return t(keys.unavailable);
    if (keys.failedStatus) return t(keys.failedStatus, { status: err.status });
  }
  if (isTimeoutError(err)) return t("common.error.timeout");
  return t(keys.failed);
}

const LAST_PASSWORD_ADMIN_TYPE = "urn:hypatia:last-password-administrator";

/** The `409` that keeps the last administrator who has a password, told by its type; its words name an administrator too. */
export function isLastPasswordAdminConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 && err.type === LAST_PASSWORD_ADMIN_TYPE;
}

/** The user-save 409 disambiguator: last-admin demotion vs an email already in use. */
export function isLastAdminConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 &&
    (err.detail?.toLowerCase().includes("administrator") ?? false);
}

/** The database-save 409 disambiguator: an import that is running vs a name already in use. */
export function isImportRunningConflict(err: unknown): boolean {
  return err instanceof ApiError && err.status === 409 && (err.detail?.toLowerCase().includes("import") ?? false);
}

const PASSWORD_UNREADABLE_TYPE = "urn:hypatia:connection-password-unreadable";
const CERTIFICATES_UNREADABLE_TYPE = "urn:hypatia:trusted-certificates-unreadable";

/** The sentence for a `409` that says that what is stored with a connection can no longer be read, told by its type and not by its words; null for any other. */
export function unreadableConnectionKey(err: unknown): ParseKeys | null {
  if (!(err instanceof ApiError) || err.status !== 409) return null;
  if (err.type === PASSWORD_UNREADABLE_TYPE) return "databases.error.passwordUnreadable";
  if (err.type === CERTIFICATES_UNREADABLE_TYPE) return "databases.error.certificatesUnreadable";
  return null;
}

/** The list-load counterpart: status-tagged for ApiErrors, generic otherwise. */
export function loadErrorMessage(err: unknown, t: TFunction): string {
  if (err instanceof ApiError) return t("common.error.loadFailedStatus", { status: err.status });
  if (isTimeoutError(err)) return t("common.error.timeout");
  return t("common.error.network");
}
