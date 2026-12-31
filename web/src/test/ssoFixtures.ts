import type { SsoSettings } from "../api/sso";

/** The redirect address of an installation that is opened where the tests run, so that a test sign-in can come back. */
export const REDIRECT_URI = `${window.location.origin}/api/v1/login/sso/callback`;

/**
 * Single sign-on set up, tested and on. The redirect address is an `http` one where the tests run, which only an installation in
 * development mode has, so it is one.
 */
export function ssoSettings(overrides: Partial<SsoSettings> = {}): SsoSettings {
  return {
    enabled: true,
    inEffect: true,
    label: "Okta",
    issuer: "https://id.example.test",
    clientId: "hypatia",
    hasClientSecret: true,
    clientSecretUnreadable: false,
    scopes: "openid email profile",
    allowedEmailDomains: ["example.test"],
    autoProvision: false,
    redirectUri: REDIRECT_URI,
    postLogoutRedirectUri: `${window.location.origin}/login`,
    httpAllowed: true,
    tested: true,
    inUse: {
      issuer: "https://id.example.test",
      clientId: "hypatia",
      scopes: "openid email profile",
      redirectUri: REDIRECT_URI,
      testedAt: Date.UTC(2026, 11, 31),
      testedByName: "Anna Admin",
      unreadable: false,
    },
    passwordAdministrators: 2,
    passwordlessAccounts: 3,
    linkedAccounts: 4,
    revision: 5,
    updatedAt: Date.UTC(2026, 11, 30),
    updatedByName: "Ben Admin",
    ...overrides,
  };
}

/** What a deployment answers that nobody has set up. */
export const NO_SSO: Partial<SsoSettings> = {
  enabled: false,
  inEffect: false,
  issuer: null,
  clientId: null,
  hasClientSecret: false,
  allowedEmailDomains: [],
  tested: false,
  inUse: null,
  linkedAccounts: 0,
  passwordlessAccounts: 0,
  revision: 0,
  updatedAt: null,
  updatedByName: null,
};
