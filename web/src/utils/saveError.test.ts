import { describe, expect, test } from "vitest";
import i18n from "../i18n";
import { ApiError } from "../api/http";
import { busyDatabases, isDatabaseBusy, loadErrorMessage, saveErrorMessage, unreadableConnectionKey } from "./saveError";

const t = i18n.t;

const KEYS = {
  forbidden: "users.loadFailed",
  notFound: "users.userGone",
  conflict: "users.lastAdminError",
  invalid: "users.emailAlreadyInUse",
  failedStatus: "common.error.createFailedStatus",
  failed: "common.error.createFailedNetwork",
} as const;

const timeout = new DOMException("timed out", "TimeoutError");

describe("saveErrorMessage", () => {
  test("maps each status to its key and falls back per class", () => {
    expect(saveErrorMessage(new ApiError(403, null), t, KEYS)).toBe(t(KEYS.forbidden));
    expect(saveErrorMessage(new ApiError(404, null), t, KEYS)).toBe(t(KEYS.notFound));
    expect(saveErrorMessage(new ApiError(409, null), t, KEYS)).toBe(t(KEYS.conflict));
    expect(saveErrorMessage(new ApiError(400, null), t, KEYS)).toBe(t(KEYS.invalid));
    expect(saveErrorMessage(new ApiError(500, null), t, KEYS)).toBe("Create failed (500)");
    expect(saveErrorMessage(timeout, t, KEYS)).toBe(t("common.error.timeout"));
    expect(saveErrorMessage(new Error("net"), t, KEYS)).toBe(t(KEYS.failed));
  });

  test("an unmapped status routes through the generic fallbacks when keys are omitted", () => {
    const minimal = { failed: KEYS.failed } as const;
    expect(saveErrorMessage(new ApiError(404, null), t, minimal)).toBe(t(KEYS.failed));
  });
});

describe("a database that is being imported or changed", () => {
  const busy = (databases: unknown) => new ApiError(409, { type: "urn:hypatia:database-busy", databases, detail: "server words" });

  test("is named, whatever the page has for a 409, and says that the request changed nothing", () => {
    expect(saveErrorMessage(busy(["billing"]), t, KEYS)).toBe(
      "The database “billing” is being imported or changed, so this request changed nothing. Try again shortly.",
    );
    expect(saveErrorMessage(busy([]), t, { failed: KEYS.failed })).toBe(
      "A database this is about is being imported or changed, so this request changed nothing. Try again shortly.",
    );
  });

  test("is told by the type and never by the words", () => {
    expect(isDatabaseBusy(busy([]))).toBe(true);
    expect(busyDatabases(busy(["billing", 7, "ledger"]))).toEqual(["billing", "ledger"]);
    expect(busyDatabases(busy(undefined))).toEqual([]);
    expect(isDatabaseBusy(new ApiError(409, { detail: "The database is being imported or changed" }))).toBe(false);
    expect(isDatabaseBusy(new Error("urn:hypatia:database-busy"))).toBe(false);
  });
});

describe("unreadableConnectionKey", () => {
  const refusal = (status: number, body: unknown) => new ApiError(status, body);

  test("tells a password and certificates that can no longer be read by the type of a 409", () => {
    expect(unreadableConnectionKey(refusal(409, { type: "urn:hypatia:connection-password-unreadable" }))).toBe("databases.error.passwordUnreadable");
    expect(unreadableConnectionKey(refusal(409, { type: "urn:hypatia:trusted-certificates-unreadable" }))).toBe("databases.error.certificatesUnreadable");
  });

  test("never reads the words: another 409, the same words without the type, another status and a plain error are none", () => {
    expect(unreadableConnectionKey(refusal(409, { detail: "The stored password can no longer be read: enter it again" }))).toBeNull();
    expect(unreadableConnectionKey(refusal(409, { type: "urn:hypatia:password-not-set" }))).toBeNull();
    expect(unreadableConnectionKey(refusal(400, { type: "urn:hypatia:connection-password-unreadable" }))).toBeNull();
    expect(unreadableConnectionKey(refusal(409, null))).toBeNull();
    expect(unreadableConnectionKey(new Error("urn:hypatia:connection-password-unreadable"))).toBeNull();
  });
});

describe("loadErrorMessage", () => {
  test("tags ApiErrors with the status and falls back per class", () => {
    expect(loadErrorMessage(new ApiError(502, null), t)).toBe("Load failed (502)");
    expect(loadErrorMessage(timeout, t)).toBe(t("common.error.timeout"));
    expect(loadErrorMessage(new Error("net"), t)).toBe(t("common.error.network"));
  });
});
