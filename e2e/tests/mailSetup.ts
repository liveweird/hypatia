import type { APIRequestContext } from "@playwright/test";
import { BASE_URL } from "../playwright.config";
import { bearer, withOwnApi } from "./catalog";
import { expect, MAILPIT } from "./helpers";

// Hypatia's mail settings, which are set in the app (compose gives the app no setting for them).

/** The bundled Mailpit as the app reaches it: its service name, and the SMTP port that stays inside the compose network. */
export const MAILPIT_HOST = "mailpit";
const MAILPIT_SMTP_PORT = 1025;
const FROM = "hypatia@localhost";

/** `GET /api/v1/mail/settings`, as far as the suite reads it. */
export interface MailSettings {
  transport: "OFF" | "SMTP" | "LOG";
  host: string | null;
  port: number | null;
  encryption: "NONE" | "STARTTLS" | "TLS" | null;
  username: string | null;
  from: string | null;
  publicUrl: string | null;
  /** A mail server is chosen and nothing can be sent by it, as after an upgrade to a version that seals the settings anew. */
  unusable: boolean;
  revision: number;
}

export function mailpitAnswers(request: APIRequestContext): Promise<boolean> {
  return request.get(`${MAILPIT}/api/v1/messages`).then(
    (response) => response.ok(),
    () => false,
  );
}

export async function settingsOf(request: APIRequestContext, token: string): Promise<MailSettings> {
  const response = await request.get("/api/v1/mail/settings", { headers: bearer(token) });
  expect(response.status(), "the mail settings").toBe(200);
  return (await response.json()) as MailSettings;
}

/**
 * Saves [wanted] over whatever revision the settings are at, where they differ from it or send nothing. No password goes along, so
 * the stored one stays, which only holds for the same host, port, encryption and username.
 */
async function saveOver(
  api: APIRequestContext,
  token: string,
  wanted: Omit<MailSettings, "revision" | "unusable">,
  refuse: (now: MailSettings) => void = () => {},
): Promise<void> {
  const save = async () => {
    const now = await settingsOf(api, token);
    refuse(now);
    const asWanted = (Object.keys(wanted) as (keyof typeof wanted)[]).every((member) => now[member] === wanted[member]);
    if (asWanted && !now.unusable) return undefined;
    return api.put("/api/v1/mail/settings", { headers: bearer(token), data: { ...wanted, revision: now.revision } });
  };
  let response = await save();
  // Once more after a `409`: a save that somebody made can land between the read and this one.
  if (response?.status() === 409) response = await save();
  if (response) expect(response.status(), `save the mail settings: ${await response.text()}`).toBe(200);
}

/** A journey's cleanup: the settings as it found them, with an API client of its own. */
export async function putBackMail(before: MailSettings): Promise<void> {
  const { transport, host, port, encryption, username, from, publicUrl } = before;
  await withOwnApi((api, token) => saveOver(api, token, { transport, host, port, encryption, username, from, publicUrl }));
}

/**
 * The global setup's, for a stack that is the suite's to set: has the app send its mail to Mailpit, with links to the address the
 * suite opens it at. Nothing is saved where the settings are so already, or where no Mailpit answers. Another mail server is never
 * replaced: its password could not be put back.
 */
export async function connectMail(): Promise<void> {
  await withOwnApi(async (api, token) => {
    if (!(await mailpitAnswers(api))) return;
    const wanted = {
      transport: "SMTP",
      host: MAILPIT_HOST,
      port: MAILPIT_SMTP_PORT,
      encryption: "NONE",
      username: null,
      from: FROM,
      publicUrl: new URL(BASE_URL).origin,
    } as const;
    await saveOver(api, token, wanted, (now) => {
      if (now.host !== null && now.host !== MAILPIT_HOST) {
        throw new Error("this stack has another mail server in its mail settings. Run the suite on a stack of its own.");
      }
    });
  });
}
