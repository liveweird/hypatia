import type { MailSettings } from "../api/mail";

/** A mail server that is set up, with a sign-in, in a deployment that is not in development mode. */
export function mailSettings(overrides: Partial<MailSettings> = {}): MailSettings {
  return {
    transport: "SMTP",
    host: "smtp.example.test",
    port: 587,
    encryption: "STARTTLS",
    username: "hypatia",
    hasPassword: true,
    passwordUnreadable: false,
    unusable: false,
    from: "hypatia@example.test",
    publicUrl: "https://hypatia.example.test",
    logAllowed: false,
    codeByMail: { people: 3, administrators: 1 },
    revision: 4,
    updatedAt: Date.UTC(2026, 11, 30),
    updatedByName: "Anna Admin",
    ...overrides,
  };
}

/** What a deployment answers that nobody has set up. */
export const NEVER_SET_UP: Partial<MailSettings> = {
  transport: "OFF",
  host: null,
  port: null,
  encryption: null,
  username: null,
  hasPassword: false,
  from: null,
  publicUrl: null,
  revision: 0,
  updatedAt: null,
  updatedByName: null,
};
