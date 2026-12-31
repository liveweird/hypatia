// What the form of the single sign-on settings judges while it is typed, what it sends, and what it makes of a refusal. The server
// is the authority (`SsoSettingsService.kt`); this says at the field what it would refuse.

import { ApiError } from "../api/http";
import type { SsoSettings, SsoSettingsRequest } from "../api/sso";
import { SSO_EMAIL_DOMAIN_MAX, SSO_EMAIL_DOMAINS_MAX } from "./limits";

/** What the form holds while the settings are edited. */
export type SsoDraft = {
  label: string;
  issuer: string;
  clientId: string;
  clientSecret: string;
  scopes: string;
  /** The admitted domains as typed: one to a line, or separated by commas or spaces. */
  domains: string;
  autoProvision: boolean;
};

export function draftOf(stored: SsoSettings): SsoDraft {
  return {
    label: stored.label,
    issuer: stored.issuer ?? "",
    clientId: stored.clientId ?? "",
    clientSecret: "",
    scopes: stored.scopes,
    domains: stored.allowedEmailDomains.join("\n"),
    autoProvision: stored.autoProvision,
  };
}

/** The domains of what was typed, as the server stores them: without a leading `@`, in lower case, no blanks, no repeats. */
function domainsOf(text: string): string[] {
  const entries = text.split(/[\s,;]+/).map((entry) => entry.replace(/^@/, "").toLowerCase());
  return [...new Set(entries.filter((entry) => entry !== ""))];
}

// The expressions of the server: a domain, and a scope token of RFC 6749 section 3.3.
const EMAIL_DOMAIN = /^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$/;
const SCOPE_TOKEN = /^[\x21\x23-\x5B\x5D-\x7E]+$/;

export type DomainsProblem = { kind: "tooMany" } | { kind: "invalid"; domain: string } | null;

function domainsProblemOf(domains: string[]): DomainsProblem {
  if (domains.length > SSO_EMAIL_DOMAINS_MAX) return { kind: "tooMany" };
  const domain = domains.find((entry) => entry.length > SSO_EMAIL_DOMAIN_MAX || !EMAIL_DOMAIN.test(entry));
  return domain === undefined ? null : { kind: "invalid", domain };
}

/** Blank stands for the default scopes. */
function scopesValid(scopes: string): boolean {
  const tokens = scopes.split(/\s+/).filter((token) => token !== "");
  return tokens.length === 0 || (tokens.includes("openid") && tokens.every((token) => SCOPE_TOKEN.test(token)));
}

/** The issuer and client ID that the stored client secret belongs to, compared as the server does: byte for byte. */
const clientOf = (issuer: string, clientId: string) => JSON.stringify([issuer.trim(), clientId.trim()]);

export function judgeSso(draft: SsoDraft, stored: SsoSettings) {
  /** A secret belongs to an issuer and a client ID: without both, none is taken. */
  const takesSecret = draft.issuer.trim() !== "" && draft.clientId.trim() !== "";
  const sameClient = clientOf(draft.issuer, draft.clientId) === clientOf(stored.issuer ?? "", stored.clientId ?? "");
  const secretRequired = takesSecret && stored.hasClientSecret && !sameClient;
  const domainsProblem = domainsProblemOf(domainsOf(draft.domains));
  const scopesProblem = !scopesValid(draft.scopes);
  const secretMissing = secretRequired && draft.clientSecret.trim() === "";
  return {
    takesSecret,
    sameClient,
    secretRequired,
    domainsProblem,
    scopesProblem,
    valid: !secretMissing && domainsProblem === null && !scopesProblem,
  };
}

const orNull = (value: string) => value.trim() || null;

/** The form's save: it never switches. A secret is sent only where one was typed and there is something for it to belong to. */
export function ssoRequest(draft: SsoDraft, stored: SsoSettings): SsoSettingsRequest {
  const takesSecret = draft.issuer.trim() !== "" && draft.clientId.trim() !== "";
  return {
    label: orNull(draft.label),
    issuer: orNull(draft.issuer),
    clientId: orNull(draft.clientId),
    ...(takesSecret && draft.clientSecret.trim() !== "" ? { clientSecret: draft.clientSecret } : {}),
    scopes: orNull(draft.scopes),
    allowedEmailDomains: domainsOf(draft.domains),
    autoProvision: draft.autoProvision,
    enabled: stored.enabled,
    revision: stored.revision,
  };
}

/** The switch's save: everything as stored, without a secret, which keeps the stored one. */
export function ssoSwitchRequest(stored: SsoSettings, enabled: boolean): SsoSettingsRequest {
  return {
    label: stored.label,
    issuer: stored.issuer,
    clientId: stored.clientId,
    scopes: stored.scopes,
    allowedEmailDomains: stored.allowedEmailDomains,
    autoProvision: stored.autoProvision,
    enabled,
    revision: stored.revision,
  };
}

/**
 * The draft on top of a newer state of the settings: a field the person changed keeps what they typed, every other takes the newer
 * value. A typed secret is kept only beside the issuer and client ID it was typed beside: it is never carried to another.
 */
export function rebaseSso(draft: SsoDraft, loaded: SsoSettings, fresh: SsoSettings): { draft: SsoDraft; secretCleared: boolean } {
  const before = draftOf(loaded);
  const now = draftOf(fresh);
  const pick = <K extends keyof SsoDraft>(field: K) => (draft[field] !== before[field] ? draft[field] : now[field]);
  const rebased: SsoDraft = {
    label: pick("label"),
    issuer: pick("issuer"),
    clientId: pick("clientId"),
    clientSecret: draft.clientSecret,
    scopes: pick("scopes"),
    domains: pick("domains"),
    autoProvision: pick("autoProvision"),
  };
  const secretCleared =
    draft.clientSecret !== "" && clientOf(draft.issuer, draft.clientId) !== clientOf(rebased.issuer, rebased.clientId);
  return { draft: secretCleared ? { ...rebased, clientSecret: "" } : rebased, secretCleared };
}

/** The field a `400` is about, told by the member its `detail` starts with; nothing else of the server's words is read or shown. */
export type RefusedSsoField =
  "label" | "issuer" | "clientId" | "clientSecret" | "clientSecretRequired" | "scopes" | "allowedEmailDomains";

const MEMBERS = ["label", "issuer", "clientId", "clientSecret", "scopes", "allowedEmailDomains"] as const;

export function refusedSsoField(error: unknown): RefusedSsoField | null {
  if (!(error instanceof ApiError) || error.status !== 400) return null;
  const detail = error.detail ?? "";
  if (detail.startsWith("clientSecret is required")) return "clientSecretRequired";
  return MEMBERS.find((member) => detail.startsWith(`${member} `)) ?? null;
}

/** Whether whoever the provider authenticates gets an account: accounts are created at a first sign-in and no domain is named. */
export function admitsEveryone({ autoProvision, allowedEmailDomains }: SsoSettings): boolean {
  return autoProvision && allowedEmailDomains.length === 0;
}

/** The host of an issuer, with its port; a text that is no URL is shown as it is. */
export function issuerHost(issuer: string): string {
  try {
    return new URL(issuer).host || issuer;
  } catch {
    return issuer;
  }
}

/** The origin of an address, or null for a text that is no URL. */
export function originOf(address: string): string | null {
  try {
    return new URL(address).origin;
  } catch {
    return null;
  }
}

/** Whether the copy in use holds an `http` address where this installation does not allow one: nobody can sign in with it. */
export function inUseForbidden({ inUse, httpAllowed }: SsoSettings): boolean {
  if (httpAllowed || inUse === null) return false;
  return [inUse.issuer, inUse.redirectUri].some((address) => address.toLowerCase().startsWith("http:"));
}

/**
 * Whether the browser keeps a cookie that was set at [here] from [address]: another host name, or http against https. Another
 * port does not, for cookies know none.
 */
export function cookieKeptFrom(address: string, here: { hostname: string; protocol: string }): boolean {
  const there = new URL(address);
  return there.hostname !== here.hostname || there.protocol !== here.protocol;
}

/** The host of [issuer], or all of it where [other] has the same host: enough to tell it from that one. */
export function issuerApartFrom(issuer: string, other: string): string {
  const host = issuerHost(issuer);
  return host === issuerHost(other) ? issuer : host;
}
