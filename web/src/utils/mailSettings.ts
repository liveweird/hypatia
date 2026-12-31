// What the form of the mail settings judges while it is typed, what it sends, and what it makes of a refusal. The server is the
// authority (`MailSettingsService.kt`); this says at the field what it would refuse.

import { ApiError } from "../api/http";
import type { MailEncryption, MailSettings, MailSettingsRequest, MailTestRequest, MailTransport } from "../api/mail";
import { MAIL_PORT_MAX } from "./limits";

/** What the form holds while the settings are edited. */
export type MailDraft = {
  transport: MailTransport;
  host: string;
  port: number | string;
  /** Whether the port is one a person chose: choosing an encryption then leaves it alone. */
  portByHand: boolean;
  /** Empty while none was chosen. */
  encryption: MailEncryption | "";
  username: string;
  password: string;
  from: string;
  publicUrl: string;
};

/** The button of the card "Outgoing mail": another card of the Settings page takes the keyboard there. */
export const MAIL_SETTINGS_BUTTON_ID = "mail-settings-open";

export const USUAL_PORTS: Record<MailEncryption, number> = { NONE: 25, STARTTLS: 587, TLS: 465 };

export function draftOf(stored: MailSettings): MailDraft {
  return {
    transport: stored.transport,
    host: stored.host ?? "",
    port: stored.port ?? "",
    portByHand: stored.port !== null && (stored.encryption === null || USUAL_PORTS[stored.encryption] !== stored.port),
    encryption: stored.encryption ?? "",
    username: stored.username ?? "",
    password: "",
    from: stored.from ?? "",
    publicUrl: stored.publicUrl ?? "",
  };
}

/** What the stored password belongs to, as the server compares it: the host without case. */
function signInAt(host: string | null, port: number | string | null, encryption: string | null, username: string | null): string {
  return JSON.stringify([
    (host ?? "").trim().toLowerCase(),
    String(port ?? ""),
    encryption ?? "",
    (username ?? "").trim(),
  ]);
}

const signInOf = (draft: MailDraft) => signInAt(draft.host, draft.port, draft.encryption, draft.username);

export function judgeMail(draft: MailDraft, stored: MailSettings) {
  const smtp = draft.transport === "SMTP";
  const signsIn = draft.username.trim() !== "";
  const sameServer = signInOf(draft) === signInAt(stored.host, stored.port, stored.encryption, stored.username);
  /** A stored password would be kept by leaving the field blank. */
  const storedUsable = sameServer && stored.hasPassword && !stored.passwordUnreadable;
  const passwordRequired = smtp && signsIn && !storedUsable;
  const passwordMissing = passwordRequired && draft.password.trim() === "";
  const inTheClear = smtp && signsIn && draft.encryption === "NONE" && !stored.logAllowed;
  const port = draft.port;
  const portValid = typeof port === "number" && Number.isInteger(port) && port >= 1 && port <= MAIL_PORT_MAX;
  const complete = draft.host.trim() !== "" && portValid && draft.encryption !== "" && draft.from.trim() !== "";
  const sendable = complete && !passwordMissing && !inTheClear;
  return {
    signsIn,
    sameServer,
    storedUsable,
    passwordRequired,
    inTheClear,
    portProblem: port !== "" && !portValid,
    canTest: smtp && sendable,
    valid: !smtp || sendable,
  };
}

/** Whether mail goes out as it does now: the same mail server, sign-in and sender, and no new password. */
function sendsAsBefore(draft: MailDraft, stored: MailSettings): boolean {
  if (stored.transport !== "SMTP" || stored.unusable) return false;
  return signInOf(draft) === signInAt(stored.host, stored.port, stored.encryption, stored.username) &&
    draft.password.trim() === "" && draft.from.trim() === stored.from;
}

/** Why a save is to be confirmed: it switches mail off, or brings a mail server or a sender that was not tested as it is now. */
export type MailDoubt = "off" | "untested" | null;

export function doubtOf(draft: MailDraft, stored: MailSettings, tested: boolean): MailDoubt {
  if (draft.transport === "OFF") return stored.transport === "OFF" ? null : "off";
  return draft.transport === "SMTP" && !tested && !sendsAsBefore(draft, stored) ? "untested" : null;
}

const orNull = (value: string) => value.trim() || null;

/** A password as typed, never trimmed; absent where there is nothing but blanks, or no sign-in. */
const passwordOf = (draft: MailDraft) =>
  draft.username.trim() === "" || draft.password.trim() === "" ? {} : { password: draft.password };

/** What is not on screen is not changed: the mail server's fields are sent as stored unless a mail server is chosen. */
export function mailRequest(draft: MailDraft, stored: MailSettings): MailSettingsRequest {
  const server =
    draft.transport === "SMTP"
      ? {
          host: orNull(draft.host),
          port: draft.port === "" ? null : Number(draft.port),
          encryption: draft.encryption || null,
          username: orNull(draft.username),
          from: orNull(draft.from),
          ...passwordOf(draft),
        }
      : {
          host: stored.host,
          port: stored.port,
          encryption: stored.encryption,
          username: stored.username,
          from: stored.from,
        };
  return { transport: draft.transport, ...server, publicUrl: orNull(draft.publicUrl), revision: stored.revision };
}

/** Only for a draft that `judgeMail` says can be tested. */
export function mailTestRequest(draft: MailDraft): MailTestRequest {
  return {
    host: draft.host.trim(),
    port: Number(draft.port),
    encryption: draft.encryption as MailEncryption,
    username: orNull(draft.username),
    from: draft.from.trim(),
    ...passwordOf(draft),
  };
}

/** The fields that a test tries: a change of any makes a test count no longer. */
export const TESTED_FIELDS: ReadonlyArray<keyof MailDraft> = ["host", "port", "encryption", "username", "password", "from"];

/**
 * The draft on top of a newer state of the settings: a field the person changed keeps what they typed, every other takes the newer
 * value. A typed password is kept only beside the server and username it was typed beside: it is never carried to another.
 */
export function rebaseMail(
  draft: MailDraft,
  loaded: MailSettings,
  fresh: MailSettings,
): { draft: MailDraft; passwordCleared: boolean } {
  const before = draftOf(loaded);
  const now = draftOf(fresh);
  const pick = <K extends keyof MailDraft>(field: K) => (draft[field] !== before[field] ? draft[field] : now[field]);
  const rebased: MailDraft = {
    transport: pick("transport"),
    host: pick("host"),
    port: pick("port"),
    portByHand: draft.port !== before.port ? draft.portByHand : now.portByHand,
    encryption: pick("encryption"),
    username: pick("username"),
    password: draft.password,
    from: pick("from"),
    publicUrl: pick("publicUrl"),
  };
  const passwordCleared = draft.password !== "" && signInOf(draft) !== signInOf(rebased);
  return { draft: passwordCleared ? { ...rebased, password: "" } : rebased, passwordCleared };
}

/** The field a `400` is about, told by the member its `detail` starts with; nothing else of the server's words is read or shown. */
export type RefusedMailField =
  "transport" | "host" | "port" | "encryption" | "username" | "password" | "passwordRequired" | "from" | "publicUrl";

const MEMBERS = ["transport", "host", "port", "encryption", "username", "password", "from", "publicUrl"] as const;

export function refusedMailField(error: unknown): RefusedMailField | null {
  if (!(error instanceof ApiError) || error.status !== 400) return null;
  const detail = error.detail ?? "";
  if (detail.startsWith("password is required")) return "passwordRequired";
  return MEMBERS.find((member) => detail.startsWith(`${member} `)) ?? null;
}

/** Whether the form, as it is, has the field on screen to say the refusal at. */
export function saidAtField(field: RefusedMailField | null, transport: MailTransport): boolean {
  if (field === null || field === "transport") return false;
  return field === "publicUrl" || transport === "SMTP";
}

/** A host and its port as one is written: an IPv6 address stands in brackets. */
export function serverName(host: string, port: number | null): string {
  const named = host.includes(":") ? `[${host}]` : host;
  return port === null ? named : `${named}:${port}`;
}
