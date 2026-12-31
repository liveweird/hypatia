// How a test sign-in of single sign-on comes back: the code of `/settings#sso_test=`, and the memory of a test that was started,
// for one that ends at the sign-in page instead. The server knows a test by its cookie alone, so a callback that is throttled or
// comes after the cookie has expired ends as a failed sign-in does, at `/login#sso_error=`.

import { getUserId } from "../api/session";

/** The codes of the server (`documentation.yaml`, the callback), and `not_returned`, which only this app makes. */
const SSO_TEST_CODES = [
  "ok",
  "cancelled",
  "expired",
  "provider_error",
  "token_refused",
  "token_invalid",
  "email_unverified",
  "domain_not_admitted",
  "unavailable",
  "not_administrator",
  "failed",
  "not_returned",
] as const;
export type SsoTestCode = (typeof SSO_TEST_CODES)[number];

/** The ends that do not prove that nothing was recorded, or will be: a test may still be finishing on the server. */
const UNSURE: ReadonlyArray<SsoTestCode> = ["expired", "failed", "not_returned"];

export const isUnsureSsoTest = (code: SsoTestCode): boolean => UNSURE.includes(code);

/** The code of a fragment; an absent one is null, one that is not known reads as `failed`. */
export function ssoTestCodeFromHash(hash: string): SsoTestCode | null {
  const code = new URLSearchParams(hash.slice(1)).get("sso_test");
  if (code === null) return null;
  return SSO_TEST_CODES.find((known) => known === code) ?? "failed";
}

/** The round trip to the provider stays in one tab, so its memory does too. */
const STORAGE_KEY = "hypatia.sso.test";
/** Longer than the attempt cookie lives, for that is a case to report; not so long that another day's failure is taken for it. */
const REMEMBERED_MILLIS = 60 * 60 * 1000;

export function rememberSsoTest(): void {
  try {
    sessionStorage.setItem(STORAGE_KEY, JSON.stringify({ userId: getUserId(), at: Date.now() }));
  } catch {
    // Storage blocked: only the report of a test that ends at the sign-in page is lost.
  }
}

export function forgetSsoTest(): void {
  try {
    sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    // Storage blocked: nothing was remembered.
  }
}

/** Whether this person is known to have started a test in this tab. Not known where storage is blocked. */
export function hasStartedSsoTest(): boolean {
  try {
    const stored = JSON.parse(sessionStorage.getItem(STORAGE_KEY) ?? "null") as { userId?: unknown; at?: unknown } | null;
    return stored !== null && stored.userId === getUserId() && Date.now() - Number(stored.at) < REMEMBERED_MILLIS;
  } catch {
    return false;
  }
}

/**
 * Where a signed-in browser that lands on the sign-in page with a failure goes, when it is this person's test sign-in that did not
 * come back; null otherwise. Only reads, so it may be asked while rendering: the card that reports it forgets the memory.
 */
export function lostSsoTestAddress(hash: string): string | null {
  const failed = new URLSearchParams(hash.slice(1)).has("sso_error");
  return failed && hasStartedSsoTest() ? "/settings#sso_test=not_returned" : null;
}
