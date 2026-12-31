import { QueryClient } from "@tanstack/react-query";
import userEvent from "@testing-library/user-event";
import { useLocation } from "react-router-dom";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { SsoSettings, SsoTestProblem } from "../api/sso";
import i18n from "../i18n";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { NO_SSO, ssoSettings } from "../test/ssoFixtures";
import SsoSettingsCard from "./SsoSettingsCard";

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  sessionStorage.clear();
  await i18n.changeLanguage("en");
});

const PATH = "/api/v1/sso/settings";
const TEST_PATH = "/api/v1/sso/settings-test";
const PROVIDER = "https://id.example.test/authorize?state=abc";

function LocationProbe() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search + location.hash}</output>;
}

/** The server's state, which a save changes; `extra` routes come first. */
function setup(initial: Partial<SsoSettings> = {}, { extra = [] as MockRoute[], route = "/settings" } = {}) {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  localStorage.setItem("hypatia.auth.userId", "7");
  const state = { settings: ssoSettings(initial) };
  const fetchMock = mockFetch([
    ...extra,
    { match: PATH, respond: () => jsonResponse(200, state.settings) },
    {
      method: "PUT",
      match: PATH,
      respond: (_url, init) => {
        const sent = JSON.parse(String(init?.body)) as { enabled: boolean; revision: number };
        if (sent.revision !== state.settings.revision) {
          return jsonResponse(409, { status: 409, type: "urn:hypatia:sso-settings-changed" });
        }
        const inEffect = sent.enabled;
        state.settings = { ...state.settings, enabled: sent.enabled, inEffect, revision: state.settings.revision + 1 };
        return jsonResponse(200, state.settings);
      },
    },
    { method: "POST", match: TEST_PATH, respond: () => jsonResponse(200, { authorizationUrl: PROVIDER, problem: null }) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  const invalidate = vi.spyOn(queryClient, "invalidateQueries");
  const { unmount } = renderWithProviders(
    <>
      <SsoSettingsCard />
      <LocationProbe />
    </>,
    { queryClient, route },
  );
  const invalidated = () => invalidate.mock.calls.map(([filters]) => filters?.queryKey);
  return { fetchMock, state, queryClient, invalidated, unmount, user: userEvent.setup() };
}

/** What this tab remembers of a test that the signed-in administrator (7) started. */
const rememberTest = (userId = 7) => sessionStorage.setItem("hypatia.sso.test", JSON.stringify({ userId, at: Date.now() }));

/** Leaves the app's address where it is and takes what the card would have left it for. */
function stubAssign() {
  const assign = vi.fn();
  vi.stubGlobal("location", { ...window.location, origin: window.location.origin, assign });
  return assign;
}

type Fetch = ReturnType<typeof setup>["fetchMock"];
const bodies = (fetchMock: Fetch, method: string, path: string) =>
  fetchMock.mock.calls
    .filter(([url, init]) => url === path && (init?.method ?? "GET") === method)
    .map(([, init]) => JSON.parse(String(init?.body ?? "null")) as unknown);
const reads = (fetchMock: Fetch) => bodies(fetchMock, "GET", PATH).length;
const testAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "POST", match: TEST_PATH, respond });
const saveAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "PUT", match: PATH, respond });

const testButton = () => screen.findByRole("button", { name: "Test sign-in" });
const theSwitch = () => screen.findByRole("switch", { name: "Offer single sign-on" });
const alertTitled = (title: string) => screen.queryByRole("alert", { name: title });

describe("The card of single sign-on", () => {
  test("is for an administrator only, who alone asks", () => {
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<SsoSettingsCard />);
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("of a deployment nobody set up says that it is off, offers to set it up, and nothing else", async () => {
    setup(NO_SSO);
    expect(await screen.findByText("Single sign-on is off: people sign in with their password.")).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 3, name: "Single sign-on" })).toBeInTheDocument();
    expect(screen.getByText("Off")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Set up single sign-on" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Test sign-in" })).not.toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Offer single sign-on" })).toBeDisabled();
    expect(screen.getByRole("switch")).toHaveAccessibleDescription("It can be switched on after a test sign-in has passed.");
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByText(/Last saved|Name on the sign-in page|Provider/)).not.toBeInTheDocument();
  });

  test("says that it is on, under which name, with which provider, who tested it and who saved it", async () => {
    setup();
    expect(
      await screen.findByText("Single sign-on is on: the sign-in page offers “Sign in with Okta” beside the password."),
    ).toBeInTheDocument();
    expect(screen.getByText("On")).toBeInTheDocument();
    expect(screen.getByText("Name on the sign-in page: Okta")).toBeInTheDocument();
    const tested = screen.getByText(/^Provider id\.example\.test, tested by Anna Admin,/);
    expect(tested.querySelector("time")).toHaveAttribute("dateTime", "2026-12-31T00:00:00.000Z");
    const saved = screen.getByText(/^Last saved by Ben Admin,/);
    expect(saved.querySelector("time")).toHaveAttribute("dateTime", "2026-12-30T00:00:00.000Z");
    expect(screen.getByRole("button", { name: "Edit single sign-on" })).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Offer single sign-on" })).toBeChecked();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("names the provider that was entered while none is tested, and nobody who saved where nobody is known", async () => {
    setup({ enabled: false, inEffect: false, tested: false, inUse: null, updatedByName: null, issuer: "not a url" });
    expect(await screen.findByText("Provider not a url, not tested yet.")).toBeInTheDocument();
    expect(screen.getByText("Last saved", { exact: false })).not.toHaveTextContent("by");
  });

  type Words = [title: string, body: RegExp];
  test.each<[string, Partial<SsoSettings>, Words, Words]>([
    [
      "a secret that cannot be read",
      { clientSecretUnreadable: true, tested: false },
      ["The stored client secret cannot be read", /First check there that the issuer and client ID are the ones you expect/],
      ["Nie można odczytać zapisanego sekretu klienta", /Najpierw sprawdź tam, czy wydawca i identyfikator klienta/],
    ],
    [
      "a tested secret that cannot be read",
      { inEffect: false, tested: false, inUse: { ...ssoSettings().inUse!, unreadable: true } },
      ["The stored client secret cannot be read", /The client secret of the tested settings can no longer be read/],
      ["Nie można odczytać zapisanego sekretu klienta", /Sekretu klienta z przetestowanych ustawień/],
    ],
    [
      "tested settings that this mode does not allow",
      { inEffect: false },
      ["The tested settings cannot be used", /such as an http address outside development/],
      ["Nie można użyć przetestowanych ustawień", /adres http poza trybem deweloperskim/],
    ],
    [
      "changes that wait for a test while it is on",
      { tested: false },
      ["Changes wait for a test sign-in", /People go on signing in with the tested settings\./],
      ["Zmiany czekają na test logowania", /Ludzie nadal logują się z przetestowanymi ustawieniami\./],
    ],
    [
      "changes that wait for a test while it is off",
      { enabled: false, inEffect: false, tested: false },
      ["Changes wait for a test sign-in", /Switching single sign-on on would use the tested settings\./],
      ["Zmiany czekają na test logowania", /Po włączeniu logowania jednokrotnego działałyby przetestowane ustawienia\./],
    ],
    [
      "no public address",
      { redirectUri: null, postLogoutRedirectUri: null },
      ["No public address", /Without it single sign-on cannot be tested\./],
      ["Brak adresu publicznego", /Bez niego nie można przetestować logowania jednokrotnego\./],
    ],
    [
      "no administrator with a password",
      { passwordAdministrators: 0 },
      ["No administrator has a password", /Set one on the Users page\./],
      ["Żadne konto administratora nie ma hasła", /Ustaw hasło na stronie Użytkownicy\./],
    ],
    [
      "a start from another address than the redirect one",
      { redirectUri: "https://hypatia.example.test/api/v1/login/sso/callback" },
      ["Test from the public address", /A test started here cannot pass/],
      ["Testuj spod adresu publicznego", /Test rozpoczęty tutaj nie może się udać/],
    ],
  ])("warns about %s, in both languages", async (_what, overrides, [title, words], [polishTitle, polishWords]) => {
    setup(overrides);
    await waitFor(() => expect(alertTitled(title)).toBeInTheDocument());
    expect(alertTitled(title)).toHaveTextContent(words);
    await i18n.changeLanguage("pl");
    await waitFor(() => expect(alertTitled(polishTitle)).toBeInTheDocument());
    expect(alertTitled(polishTitle)).toHaveTextContent(polishWords);
  });

  test("tells a copy that this mode does not allow apart from one whose secret does not open", async () => {
    setup({ inEffect: false });
    expect(await screen.findByText(/^Single sign-on is switched on but not in effect/)).toBeInTheDocument();
    expect(screen.getByText("On, not in effect")).toBeInTheDocument();
    expect(alertTitled("The stored client secret cannot be read")).not.toBeInTheDocument();
    expect(alertTitled("Changes wait for a test sign-in")).not.toBeInTheDocument();
  });

  const IN_USE = ssoSettings().inUse!;
  const waitingAlert = () => alertTitled("Changes wait for a test sign-in");
  const differences = () => within(waitingAlert()!).getAllByRole("listitem").map((item) => item.textContent);

  test.each<[string, Partial<SsoSettings>, string[]]>([
    ["the issuer, by its host", { issuer: "https://other.example.test/realms/a" }, ["Issuer: other.example.test"]],
    ["the issuer, whole where the host is the same", { issuer: "https://id.example.test/realms/b" }, [
      "Issuer: https://id.example.test/realms/b",
    ]],
    ["the client ID", { clientId: "another" }, ["Client ID: another"]],
    ["an issuer and a client ID that were cleared", { issuer: null, clientId: null }, ["Issuer: none", "Client ID: none"]],
    ["the scopes", { scopes: "openid groups" }, ["Scopes: openid groups"]],
    ["the public address, which is gone", { redirectUri: null }, [
      "There is no public address now, so there is no redirect address.",
    ]],
    ["nothing that can be read, so the client secret", {}, ["The client secret."]],
  ])("names what waits for a test: %s", async (_what, overrides, expected) => {
    setup({ tested: false, ...overrides });
    await waitFor(() => expect(waitingAlert()).toBeInTheDocument());
    expect(waitingAlert()).toHaveTextContent("Different from the tested settings:");
    expect(differences()).toEqual(expected);
  });

  test("names what waits for a test in Polish", async () => {
    await i18n.changeLanguage("pl");
    setup({ tested: false, issuer: "https://other.example.test", clientId: "another", scopes: "openid", inUse: IN_USE });
    const alert = await screen.findByRole("alert", { name: "Zmiany czekają na test logowania" });
    expect(alert).toHaveTextContent("Inne niż w przetestowanych ustawieniach:");
    expect(within(alert).getAllByRole("listitem").map((item) => item.textContent)).toEqual([
      "Wydawca: other.example.test",
      "Identyfikator klienta: another",
      "Zakresy: openid",
    ]);
  });

  test.each<[string, Partial<SsoSettings>, string, string, string, string]>([
    [
      "some domains and no new accounts",
      { allowedEmailDomains: ["example.test", "example.org"], autoProvision: false },
      "Admitted e-mail domains: example.test, example.org",
      "No account is created at the first sign-in: only people who have an account can sign in.",
      "Dopuszczone domeny e-mail: example.test, example.org",
      "Przy pierwszym logowaniu konto nie powstaje: logują się tylko osoby, które mają konto.",
    ],
    [
      "every domain and new accounts",
      { allowedEmailDomains: [], autoProvision: true },
      "Every e-mail domain is admitted.",
      "An account is created at the first sign-in.",
      "Dopuszczona jest każda domena e-mail.",
      "Przy pierwszym logowaniu powstaje konto.",
    ],
  ])("says whom it admits: %s", async (_what, overrides, domains, accounts, polishDomains, polishAccounts) => {
    setup(overrides);
    expect(await screen.findByText(domains)).toBeInTheDocument();
    expect(screen.getByText(accounts)).toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByText(polishDomains)).toBeInTheDocument();
    expect(screen.getByText(polishAccounts)).toBeInTheDocument();
  });

  const EVERYONE = "whoever the provider authenticates gets an account";
  const EVERYONE_POLISH = "konto dostanie każdy, kogo uwierzytelni dostawca";

  test.each<[string, Partial<SsoSettings>, boolean]>([
    ["new accounts and every domain", { allowedEmailDomains: [], autoProvision: true }, true],
    ["new accounts for named domains", { autoProvision: true }, false],
    ["every domain without new accounts", { allowedEmailDomains: [] }, false],
  ])("warns on the card and in the question where anybody gets an account: %s", async (_what, overrides, warned) => {
    const { user } = setup({ enabled: false, inEffect: false, ...overrides });
    await user.click(await theSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Switch single sign-on on?" });
    expect(dialog.textContent.includes(EVERYONE)).toBe(warned);
    await i18n.changeLanguage("pl");
    await waitFor(() => expect(dialog).toHaveTextContent("Strona logowania zaoferuje"));
    expect(dialog.textContent.includes(EVERYONE_POLISH)).toBe(warned);
    await user.click(within(dialog).getByRole("button", { name: "Anuluj" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    const onCard = alertTitled("Dostęp jest otwarty dla wszystkich");
    expect(onCard !== null).toBe(warned);
    await i18n.changeLanguage("en");
    await waitFor(() => expect(alertTitled("Admission is open to everybody") !== null).toBe(warned));
    if (warned) expect(alertTitled("Admission is open to everybody")).toHaveTextContent(EVERYONE);
  });

  const HTTPS_CALLBACK = "https://hypatia.example.test/api/v1/login/sso/callback";

  test.each<[string, Partial<SsoSettings>]>([
    ["issuer", { inUse: { ...IN_USE, issuer: "http://id.example.test", redirectUri: HTTPS_CALLBACK } }],
    ["redirect address", { inUse: { ...IN_USE, redirectUri: "http://hypatia.example.test/api/v1/login/sso/callback" } }],
  ])("sees while it is off that the tested %s is an http one that is not allowed", async (_what, overrides) => {
    setup({ enabled: false, inEffect: false, tested: false, httpAllowed: false, ...overrides });
    await waitFor(() => expect(alertTitled("The tested settings cannot be used")).toBeInTheDocument());
    // Switching it on would use nothing, so nothing is said to wait.
    expect(waitingAlert()).not.toBeInTheDocument();
    expect(screen.getByRole("switch")).toBeDisabled();
    expect(screen.getByRole("switch")).toHaveAccessibleDescription(
      "The tested settings cannot be used. Single sign-on can be switched on after a new test sign-in has passed.",
    );
    await i18n.changeLanguage("pl");
    await waitFor(() =>
      expect(screen.getByRole("switch")).toHaveAccessibleDescription(
        "Nie można użyć przetestowanych ustawień. Logowanie jednokrotne można włączyć po nowym udanym teście logowania.",
      ),
    );
  });

  test.each<[string, Partial<SsoSettings>]>([
    ["an http one where that is allowed", { inUse: { ...IN_USE, issuer: "http://id.example.test" } }],
    ["https ones where it is not", { httpAllowed: false, inUse: { ...IN_USE, redirectUri: HTTPS_CALLBACK } }],
  ])("takes the addresses in use for usable: %s", async (_what, overrides) => {
    setup({ enabled: false, inEffect: false, ...overrides });
    expect(await theSwitch()).toBeEnabled();
    expect(alertTitled("The tested settings cannot be used")).not.toBeInTheDocument();
  });

  test("says which redirect address to register when the public address moved", async () => {
    setup({ tested: false, redirectUri: "https://new.example.test/api/v1/login/sso/callback" });
    await waitFor(() => expect(alertTitled("Changes wait for a test sign-in")).toBeInTheDocument());
    expect(alertTitled("Changes wait for a test sign-in")).toHaveTextContent(
      "The redirect address is now https://new.example.test/api/v1/login/sso/callback. Register it at the provider before the test.",
    );
  });

  test("leads to the users where no administrator has a password, and cannot be switched on", async () => {
    setup({ enabled: false, inEffect: false, passwordAdministrators: 0 });
    expect(await screen.findByRole("link", { name: "Go to Users" })).toHaveAttribute("href", "/users");
    expect(screen.getByRole("switch")).toBeDisabled();
    expect(screen.getByRole("switch")).toHaveAccessibleDescription(
      "It can be switched on only while an administrator has a password.",
    );
  });

  test("says that the settings could not be loaded, and offers nothing then", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    vi.stubGlobal("fetch", mockFetch([{ match: PATH, respond: () => jsonResponse(500, {}) }]));
    renderWithProviders(<SsoSettingsCard />);
    expect(await screen.findByRole("alert")).toHaveTextContent("The single sign-on settings could not be loaded");
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.queryByRole("switch")).not.toBeInTheDocument();
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    setup({ tested: false, passwordAdministrators: 0 });
    expect(await screen.findByRole("button", { name: "Edytuj logowanie jednokrotne" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Przetestuj logowanie" })).toBeInTheDocument();
    expect(screen.getByRole("switch", { name: "Oferuj logowanie jednokrotne" })).toBeInTheDocument();
    expect(screen.getByText(/^Logowanie jednokrotne jest włączone/)).toHaveTextContent("„Zaloguj przez Okta”");
    expect(screen.getByRole("alert", { name: "Zmiany czekają na test logowania" })).toBeInTheDocument();
    expect(screen.getByRole("alert", { name: "Żadne konto administratora nie ma hasła" })).toBeInTheDocument();
  });
});

describe("The test sign-in of the card", () => {
  test.each<[string, Partial<SsoSettings>]>([
    ["no issuer", { issuer: null }],
    ["no client ID", { clientId: null }],
    ["no client secret", { hasClientSecret: false }],
    ["a secret that cannot be read", { clientSecretUnreadable: true }],
    ["no public address", { redirectUri: null, postLogoutRedirectUri: null }],
  ])("is not offered with %s", async (_what, overrides) => {
    setup(overrides);
    await screen.findByRole("switch");
    expect(screen.queryByRole("button", { name: "Test sign-in" })).not.toBeInTheDocument();
  });

  const INCOMPLETE_WORDS = /^A test sign-in needs the issuer, the client ID and the client secret\./;

  test.each<[string, Partial<SsoSettings>]>([
    ["no issuer", { issuer: null }],
    ["no client ID", { clientId: null }],
    ["no client secret", { hasClientSecret: false }],
  ])("says why there is no button where saved settings have %s", async (_what, overrides) => {
    setup(overrides);
    expect(await screen.findByText(INCOMPLETE_WORDS)).toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByText(/^Test logowania wymaga wydawcy/)).toBeInTheDocument();
  });

  test.each<[string, Partial<SsoSettings>]>([
    ["nothing was saved", NO_SSO],
    ["all is there", {}],
    ["the secret cannot be read, which a warning says", { clientSecretUnreadable: true }],
  ])("says nothing of missing values where %s", async (_what, overrides) => {
    setup(overrides);
    await screen.findByRole("switch");
    expect(screen.queryByText(INCOMPLETE_WORDS)).not.toBeInTheDocument();
  });

  test("starts with the revision of the values that are shown, remembers the test and leaves for the provider", async () => {
    const assign = stubAssign();
    const { user, fetchMock, state } = setup();
    const button = await testButton();
    expect(button).toHaveAccessibleDescription(/A test creates no account and signs nobody in\.$/);
    // Somebody else saves meanwhile: the card has not read it, so its revision is not sent.
    state.settings = ssoSettings({ revision: 9 });
    await user.click(button);
    await waitFor(() => expect(assign).toHaveBeenCalledWith(PROVIDER));
    expect(bodies(fetchMock, "POST", TEST_PATH)).toEqual([{ revision: 5 }]);
    expect(JSON.parse(sessionStorage.getItem("hypatia.sso.test")!)).toMatchObject({ userId: 7 });
  });

  test("warns before the start when the app is not open at the origin of the redirect address", async () => {
    setup({ redirectUri: "https://hypatia.example.test/api/v1/login/sso/callback" });
    await testButton();
    expect(alertTitled("Test from the public address")).toHaveTextContent(
      `Hypatia is open at ${window.location.origin}, but the provider returns the browser to https://hypatia.example.test.`,
    );
  });

  test("says that a test cannot pass where only http against https keeps the two apart", async () => {
    setup({ redirectUri: `https://${window.location.host}/api/v1/login/sso/callback` });
    await testButton();
    expect(alertTitled("Test from the public address")).toHaveTextContent("A test started here cannot pass");
  });

  test("says of another port only that the browser comes back there, for cookies know no port", async () => {
    const there = `${window.location.protocol}//${window.location.hostname}:9999`;
    setup({ redirectUri: `${there}/api/v1/login/sso/callback` });
    await testButton();
    expect(alertTitled("The test returns to another address")).toHaveTextContent(
      `The test ends there, and you may have to sign in there first.`,
    );
    expect(alertTitled("Test from the public address")).not.toBeInTheDocument();
    expect(screen.queryByText(/cannot pass/)).not.toBeInTheDocument();
    await i18n.changeLanguage("pl");
    await waitFor(() => expect(alertTitled("Test wraca pod inny adres")).toBeInTheDocument());
    expect(alertTitled("Test wraca pod inny adres")).toHaveTextContent(`odsyła przeglądarkę na ${there}.`);
  });

  test("gives no such warning where the two are one", async () => {
    setup();
    await testButton();
    expect(alertTitled("Test from the public address")).not.toBeInTheDocument();
  });

  test.each(["javascript:alert(1)", "data:text/html,x", "/relative", ""])(
    "goes nowhere for the address %j, and says that the test did not start",
    async (authorizationUrl) => {
      const assign = stubAssign();
      const { user } = setup({}, { extra: [testAnswers({ status: 200, body: { authorizationUrl, problem: null } })] });
      await user.click(await testButton());
      await waitFor(() => expect(alertTitled("The test sign-in did not start")).toBeInTheDocument());
      expect(assign).not.toHaveBeenCalled();
      expect(sessionStorage.getItem("hypatia.sso.test")).toBeNull();
    },
  );

  const PROBLEMS: Array<[SsoTestProblem, RegExp, RegExp]> = [
    ["INCOMPLETE", /is missing, or a stored value cannot be used/, /^Brakuje wydawcy/],
    ["NO_PUBLIC_ADDRESS", /no public address to make the redirect address from/, /^Brak adresu publicznego/],
    ["SECRET_UNREADABLE", /stored client secret cannot be read/, /^Nie można odczytać zapisanego sekretu/],
    ["HOST_NOT_ALLOWED", /does not connect to an address/, /^Hypatia nie łączy się z adresem/],
    ["UNREACHABLE", /could not be reached/, /^Nie udało się połączyć/],
    ["TIMEOUT", /did not answer in time/, /nie odpowiedział na czas/],
    ["DISCOVERY_INVALID", /not a discovery document/, /dokumentem discovery/],
    ["INTERNAL_FAILURE", /Hypatia itself failed/, /^Sama Hypatia/],
  ];

  test.each(PROBLEMS)("says why the test did not start: %s, in both languages", async (problem, english, polish) => {
    const assign = stubAssign();
    const refusal = testAnswers({ status: 200, body: { authorizationUrl: null, problem } });
    const { user, fetchMock } = setup({}, { extra: [refusal] });
    await user.click(await testButton());
    await waitFor(() => expect(alertTitled("The test sign-in did not start")).toBeInTheDocument());
    expect(within(alertTitled("The test sign-in did not start")!).getByText(english)).toBeInTheDocument();
    expect(document.body).not.toHaveTextContent(problem);
    expect(assign).not.toHaveBeenCalled();
    // The settings are read again: what kept the test from starting may be in them.
    await waitFor(() => expect(reads(fetchMock)).toBe(2));
    await i18n.changeLanguage("pl");
    expect(await screen.findByText(polish)).toBeInTheDocument();
    expect(screen.getByRole("alert", { name: "Test logowania się nie rozpoczął" })).toBeInTheDocument();
  });

  test.each<[string, () => Response | Promise<Response>, RegExp]>([
    [
      "newer settings",
      () => jsonResponse(409, { status: 409, type: "urn:hypatia:sso-settings-changed" }),
      /The card now shows the latest/,
    ],
    [
      "a named wait",
      () => new Response("{}", { status: 429, headers: { "Retry-After": "42" } }),
      /Try again in 42 seconds\.$/,
    ],
    ["a wait without a time", () => jsonResponse(429, {}), /Another test sign-in is being started\. Try again shortly\.$/],
    ["no permission", () => jsonResponse(403, {}), /Only an administrator can do this\./],
    ["a failure", () => jsonResponse(500, {}), /500/],
    ["no answer", () => Promise.reject(new DOMException("late", "TimeoutError")), /The request timed out/],
  ])("says a start that was refused with %s, and reads the settings again", async (_what, respond, words) => {
    const { user, fetchMock } = setup({}, { extra: [testAnswers(respond)] });
    await user.click(await testButton());
    await waitFor(() => expect(alertTitled("The test sign-in did not start")).toBeInTheDocument());
    expect(alertTitled("The test sign-in did not start")).toHaveTextContent(words);
    await waitFor(() => expect(reads(fetchMock)).toBe(2));
  });

  test("forgets how the last test went once the settings are opened", async () => {
    const { user } = setup({}, { route: "/settings#sso_test=cancelled" });
    expect(await screen.findByText(/sign-in at the provider was cancelled/)).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Edit single sign-on" }));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));
    expect(screen.queryByText(/sign-in at the provider was cancelled/)).not.toBeInTheDocument();
  });
});

describe("The return of a test sign-in", () => {
  type Code = [code: string, english: RegExp, polish: RegExp];
  const DEFINITE: Code[] = [
    ["cancelled", /sign-in at the provider was cancelled/, /zostało anulowane/],
    ["provider_error", /provider answered with an error/, /Dostawca odpowiedział błędem/],
    ["token_refused", /refused to exchange the sign-in for a token/, /odmówił wymiany logowania na token/],
    ["token_invalid", /token did not pass the checks/, /nie przeszedł weryfikacji/],
    ["email_unverified", /did not say that your e-mail address is verified/, /nie potwierdził/],
    ["domain_not_admitted", /not among the admitted domains/, /nie należy do dopuszczonych domen/],
    ["unavailable", /could not be reached while the test was finishing/, /Pod koniec testu nie udało się połączyć/],
    ["not_administrator", /no longer an active administrator/, /nie jest już aktywnym kontem administratora/],
  ];
  const UNSURE: Code[] = [
    ["expired", /changed after the test started/, /Po rozpoczęciu testu zmieniły się/],
    ["failed", /could not finish handling this return/, /nie zdołała do końca obsłużyć powrotu/],
    ["not_returned", /ended at the sign-in page/, /skończył się na stronie logowania/],
    ["something_new", /could not finish handling this return/, /nie zdołała do końca obsłużyć powrotu/],
  ];

  async function comesBack(code: string, english: RegExp) {
    rememberTest();
    // Nothing tested, so that no code can be taken for a success.
    const { fetchMock, invalidated } = setup({ tested: false }, { route: `/settings#sso_test=${code}` });
    const said = await screen.findByText(english);
    expect(screen.queryByText("The test sign-in passed")).not.toBeInTheDocument();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/settings$/));
    // The state is read again after every code.
    expect(invalidated()).toContainEqual(["ssoSettings"]);
    expect(invalidated()).toContainEqual(["loginOptions"]);
    expect(reads(fetchMock)).toBeGreaterThanOrEqual(1);
    return said;
  }

  test.each(DEFINITE)("#sso_test=%s says what happened, in both languages, and leaves the address", async (code, english, polish) => {
    const said = await comesBack(code, english);
    expect(said).toHaveTextContent("What people sign in with did not change. Test again.");
    expect(screen.getByText("The test sign-in did not pass")).toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByText(polish)).toBeInTheDocument();
    expect(screen.getByText("Test logowania się nie udał")).toBeInTheDocument();
  });

  test.each(UNSURE)("#sso_test=%s does not claim that nothing changed, in both languages", async (code, english, polish) => {
    const said = await comesBack(code, english);
    expect(said).toHaveTextContent("It may still be finishing on the server: the card shows what counts, and reads it again shortly.");
    expect(said).not.toHaveTextContent("did not change");
    expect(screen.getByText("The test sign-in gave no clear result")).toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByText(polish)).toHaveTextContent("Serwer może go jeszcze kończyć");
    expect(screen.getByText("Test logowania nie dał jasnego wyniku")).toBeInTheDocument();
  });

  test.each(["expired", "failed", "not_returned"])(
    "#sso_test=%s of settings that have passed a test says that the result is not clear",
    async (code) => {
      rememberTest();
      setup({}, { route: `/settings#sso_test=${code}` });
      expect(await screen.findByText("The test sign-in gave no clear result")).toBeInTheDocument();
      expect(screen.getByText(/have passed a test sign-in all the same/)).toBeInTheDocument();
      expect(screen.queryByText("The test sign-in did not pass")).not.toBeInTheDocument();
    },
  );

  /** Where no test of this person is known to have been started here. */
  const UNKNOWN_HERE: [string, () => void][] = [
    ["nothing is remembered", () => {}],
    ["another account started one", () => rememberTest(8)],
    [
      "storage is blocked",
      () => {
        const blocked = () => {
          throw new DOMException("blocked", "SecurityError");
        };
        vi.stubGlobal("sessionStorage", { getItem: blocked, setItem: blocked, removeItem: blocked, clear: () => {} });
      },
    ],
  ];
  const REPORT = "No test sign-in is known to have been started in this tab, so this may come from an old link. The report: ";

  test.each(UNKNOWN_HERE)("only reports a pass, and loses none, where %s", async (_what, arrange) => {
    arrange();
    setup({}, { route: "/settings#sso_test=ok" });
    const note = await screen.findByRole("note", { name: "A report of a test sign-in" });
    expect(note).toHaveTextContent(
      `${REPORT}The test sign-in passed. The settings as saved are the tested ones. The card shows what counts.`,
    );
    expect(screen.queryByText("The test sign-in passed")).not.toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByRole("note", { name: "Informacja o teście logowania" })).toHaveTextContent(
      "Test logowania się udał. Zapisane ustawienia są tymi przetestowanymi.",
    );
  });

  test("reports a pass of a link beside what the settings say now", async () => {
    setup({ tested: false }, { route: "/settings#sso_test=ok" });
    const note = await screen.findByRole("note", { name: "A report of a test sign-in" });
    expect(note).toHaveTextContent(
      `${REPORT}The test sign-in passed. The settings as they are saved now have not passed a test sign-in.`,
    );
    await i18n.changeLanguage("pl");
    expect(await screen.findByRole("note", { name: "Informacja o teście logowania" })).toHaveTextContent(
      "Ustawienia zapisane teraz nie przeszły testu logowania.",
    );
  });

  test.each(UNKNOWN_HERE)("only reports a failure of a link, and loses none, where %s", async (_what, arrange) => {
    arrange();
    setup({ tested: false }, { route: "/settings#sso_test=token_refused" });
    const note = await screen.findByRole("note", { name: "A report of a test sign-in" });
    expect(note).toHaveTextContent(
      REPORT +
        "The provider refused to exchange the sign-in for a token. Check the client ID and the client secret. " +
        "The card shows what counts.",
    );
    expect(screen.queryByText(/did not pass|did not change/)).not.toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByRole("note", { name: "Informacja o teście logowania" })).toHaveTextContent(
      "Dostawca odmówił wymiany logowania na token.",
    );
  });

  test.each<[string, boolean]>([
    ["expired", true],
    ["failed", true],
    ["not_returned", true],
    ["something_new", true],
    ["cancelled", false],
    ["ok", false],
  ])("reads the settings once more some seconds after #sso_test=%s: %s", async (code, again) => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      rememberTest();
      const { fetchMock, state } = setup({ tested: false }, { route: `/settings#sso_test=${code}` });
      await screen.findByRole("note");
      await vi.advanceTimersByTimeAsync(1_000);
      const before = reads(fetchMock);
      // A first callback that was still finishing has recorded the pass by now.
      state.settings = ssoSettings();
      await vi.advanceTimersByTimeAsync(10_000);
      expect(reads(fetchMock)).toBe(before + (again ? 1 : 0));
      if (again) await waitFor(() => expect(screen.getByRole("note")).toHaveTextContent("have passed a test sign-in all the same"));
    } finally {
      vi.useRealTimers();
    }
  });

  test("does not read once more after the card is gone", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      rememberTest();
      const { invalidated, unmount } = setup({ tested: false }, { route: "/settings#sso_test=failed" });
      await screen.findByRole("note");
      const before = invalidated().length;
      unmount();
      await vi.advanceTimersByTimeAsync(20_000);
      expect(invalidated()).toHaveLength(before);
    } finally {
      vi.useRealTimers();
    }
  });

  test("a definite failure stays one for settings that were tested before", async () => {
    rememberTest();
    setup({}, { route: "/settings#sso_test=cancelled" });
    expect(await screen.findByText("The test sign-in did not pass")).toBeInTheDocument();
  });

  test("shows success only where the settings say that they are tested", async () => {
    rememberTest();
    setup({}, { route: "/settings#sso_test=ok" });
    expect(await screen.findByText("The test sign-in passed")).toBeInTheDocument();
    expect(screen.getByText("The settings as saved are the tested ones.")).toBeInTheDocument();
    // Said politely: the region is there, and the outcome is no alert that interrupts.
    expect(screen.getByRole("note")).toHaveTextContent("The test sign-in passed");
    await i18n.changeLanguage("pl");
    expect(await screen.findByText("Test logowania się udał")).toBeInTheDocument();
  });

  test("does not take the word of the address for a success", async () => {
    rememberTest();
    setup({ tested: false }, { route: "/settings#sso_test=ok" });
    expect(await screen.findByText("No passed test of these settings")).toBeInTheDocument();
    expect(screen.queryByText("The test sign-in passed")).not.toBeInTheDocument();
    await i18n.changeLanguage("pl");
    expect(await screen.findByText("Brak udanego testu tych ustawień")).toBeInTheDocument();
  });

  test("has its region on the card before the settings are read, so that the outcome is announced", async () => {
    setup({}, { route: "/settings#sso_test=ok" });
    // The other status without a name is the `output` of this test's own address probe.
    const region = screen.getAllByRole("status", { name: "" }).find((element) => element.tagName === "DIV")!;
    expect(region).toBeEmptyDOMElement();
    await waitFor(() => expect(region).toHaveTextContent("The test sign-in passed"));
  });

  test("forgets the remembered test", async () => {
    sessionStorage.setItem("hypatia.sso.test", JSON.stringify({ userId: 7, at: Date.now() }));
    setup({}, { route: "/settings#sso_test=ok" });
    await waitFor(() => expect(sessionStorage.getItem("hypatia.sso.test")).toBeNull());
  });

  test("says nothing and remembers the test where the address has no code", async () => {
    sessionStorage.setItem("hypatia.sso.test", JSON.stringify({ userId: 7, at: Date.now() }));
    const { invalidated } = setup();
    await testButton();
    expect(screen.queryByText(/The test sign-in/)).not.toBeInTheDocument();
    expect(invalidated()).toEqual([]);
    expect(sessionStorage.getItem("hypatia.sso.test")).not.toBeNull();
  });
});

describe("The switch of single sign-on", () => {
  const OFF_STATE: Partial<SsoSettings> = { enabled: false, inEffect: false };

  test("asks before it switches on, says how many administrators have a password, and sends what is stored", async () => {
    const { user, fetchMock, invalidated } = setup(OFF_STATE);
    await user.click(await theSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Switch single sign-on on?" });
    expect(dialog).toHaveTextContent("The sign-in page will offer “Sign in with Okta” beside the password.");
    expect(dialog).toHaveTextContent("2 administrators have a password and can sign in without single sign-on.");
    expect(dialog).not.toHaveTextContent("tested settings");
    expect(bodies(fetchMock, "PUT", PATH)).toEqual([]);
    // The question has its name, and the keyboard is inside it.
    await waitFor(() => expect(dialog).toContainElement(document.activeElement as HTMLElement));
    await user.click(within(dialog).getByRole("button", { name: "Switch on" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    // No secret: the stored one is kept.
    expect(bodies(fetchMock, "PUT", PATH)).toEqual([
      {
        label: "Okta",
        issuer: "https://id.example.test",
        clientId: "hypatia",
        scopes: "openid email profile",
        allowedEmailDomains: ["example.test"],
        autoProvision: false,
        enabled: true,
        revision: 5,
      },
    ]);
    expect(screen.getByRole("switch")).toBeChecked();
    expect(invalidated()).toContainEqual(["loginOptions"]);
  });

  test("says that people will sign in with the tested settings where changes wait", async () => {
    const { user } = setup({ ...OFF_STATE, tested: false, passwordAdministrators: 1 });
    await user.click(await theSwitch());
    const dialog = await screen.findByRole("dialog");
    expect(dialog).toHaveTextContent("1 administrator has a password and can sign in without single sign-on.");
    expect(dialog).toHaveTextContent("People will sign in with the tested settings, not with the changes saved since.");
  });

  test.each([
    [0, "Every account has a password, so nobody is kept out."],
    [1, "1 account has no password and cannot sign in until single sign-on is on again."],
    [3, "3 accounts have no password and cannot sign in until single sign-on is on again."],
  ])("asks before it switches off with %i accounts without a password", async (passwordlessAccounts, words) => {
    const { user, fetchMock, invalidated } = setup({ passwordlessAccounts });
    await user.click(await theSwitch());
    const dialog = await screen.findByRole("dialog", { name: "Switch single sign-on off?" });
    expect(dialog).toHaveTextContent("Whoever is signed in now stays signed in.");
    expect(dialog).toHaveTextContent(words);
    await user.click(within(dialog).getByRole("button", { name: "Switch off" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bodies(fetchMock, "PUT", PATH)).toEqual([expect.objectContaining({ enabled: false, revision: 5 })]);
    expect(invalidated()).toContainEqual(["loginOptions"]);
  });

  test("reads the counts anew for the question", async () => {
    const { user, state } = setup();
    await theSwitch();
    state.settings = ssoSettings({ passwordlessAccounts: 8 });
    await user.click(screen.getByRole("switch"));
    await waitFor(() => expect(screen.getByRole("dialog")).toHaveTextContent("8 accounts have no password"));
  });

  test("switches what was shown when the question opened, never what was saved meanwhile", async () => {
    const { user, fetchMock, state } = setup(OFF_STATE);
    await theSwitch();
    // Another administrator saves before the question opens: the card has not read it.
    const meanwhile = { label: "Another", issuer: "https://other.example.test", revision: 6, passwordAdministrators: 7 };
    state.settings = ssoSettings({ ...OFF_STATE, ...meanwhile });
    await user.click(screen.getByRole("switch"));
    const dialog = await screen.findByRole("dialog");
    // The counts are of the fresh read; the words about the settings are of those that were looked at.
    await waitFor(() => expect(dialog).toHaveTextContent("7 administrators have a password"));
    expect(dialog).toHaveTextContent("Sign in with Okta");
    await user.click(within(dialog).getByRole("button", { name: "Switch on" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("so nothing was switched");
    expect(bodies(fetchMock, "PUT", PATH)).toEqual([
      expect.objectContaining({ label: "Okta", issuer: "https://id.example.test", revision: 5 }),
    ]);
    expect(state.settings.enabled).toBe(false);
    // Asked again, after looking at the card, it is the new one that is switched on.
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await user.click(screen.getByRole("switch"));
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Switch on" }));
    await waitFor(() => expect(screen.getByRole("switch")).toBeChecked());
    expect(bodies(fetchMock, "PUT", PATH).at(-1)).toEqual(expect.objectContaining({ label: "Another", revision: 6 }));
  });

  test("keeps the keyboard at the reason when switching off leaves the switch disabled", async () => {
    const { user } = setup({ passwordAdministrators: 0 });
    await user.click(await theSwitch());
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Switch off" }));
    await waitFor(() => expect(screen.getByRole("switch")).toBeDisabled());
    const reason = screen.getByText("It can be switched on only while an administrator has a password.");
    await waitFor(() => expect(reason).toHaveFocus());
    // Past the moment in which the closed dialog hands the keyboard back.
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(reason).toHaveFocus();
  });

  test("leaves the keyboard on a switch that can be used again", async () => {
    const { user } = setup();
    await user.click(await theSwitch());
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Switch off" }));
    await waitFor(() => expect(screen.getByRole("switch")).not.toBeChecked());
    await waitFor(() => expect(screen.getByRole("switch")).toHaveFocus());
  });

  test("changes nothing when the question is answered with Cancel", async () => {
    const { user, fetchMock } = setup();
    await user.click(await theSwitch());
    await user.click(within(await screen.findByRole("dialog")).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(bodies(fetchMock, "PUT", PATH)).toEqual([]);
    expect(screen.getByRole("switch")).toBeChecked();
  });

  test.each<[string, number, string, RegExp, boolean]>([
    ["newer settings", 409, "urn:hypatia:sso-settings-changed", /so nothing was switched/, false],
    ["nothing tested", 409, "urn:hypatia:sso-not-tested", /after a test sign-in has passed/, false],
    ["no administrator", 409, "urn:hypatia:sso-needs-password-administrator", /while an administrator has a password/, false],
    ["a busy database", 409, "urn:hypatia:database-busy", /were being written by somebody else/, true],
    ["a failure", 500, "about:blank", /500/, true],
  ])("says a switch that was refused with %s", async (_what, status, type, words, again) => {
    const { user, fetchMock } = setup(OFF_STATE, {
      extra: [saveAnswers({ status, body: { status, type, databases: [] } })],
    });
    await user.click(await theSwitch());
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("button", { name: "Switch on" }));
    const refusal = await within(dialog).findByRole("alert");
    expect(refusal).toHaveTextContent("Single sign-on was not switched on");
    expect(refusal).toHaveTextContent(words);
    const confirm = within(dialog).getByRole("button", { name: "Switch on" });
    if (again) expect(confirm).toBeEnabled();
    else expect(confirm).toBeDisabled();
    // Read at the start, for the question and after the refusal.
    await waitFor(() => expect(reads(fetchMock)).toBeGreaterThanOrEqual(3));
  });

  test("asks in Polish, with its numbers", async () => {
    await i18n.changeLanguage("pl");
    const { user } = setup({ passwordlessAccounts: 5 });
    await user.click(await screen.findByRole("switch", { name: "Oferuj logowanie jednokrotne" }));
    const dialog = await screen.findByRole("dialog", { name: "Wyłączyć logowanie jednokrotne?" });
    expect(dialog).toHaveTextContent("5 kont nie ma hasła");
    for (const [count, words] of [
      [0, "Żadne konto administratora nie ma hasła."],
      [1, "1 konto administratora ma hasło"],
      [3, "3 konta administratorów mają hasło"],
      [12, "12 kont administratorów ma hasło"],
    ] as const) {
      expect(i18n.t("settings.sso.switch.confirmOn.administrators", { count })).toContain(words);
    }
    for (const [count, words] of [
      [1, "1 sekundę"],
      [3, "3 sekundy"],
      [12, "12 sekund."],
    ] as const) {
      expect(i18n.t("settings.sso.test.tooSoon", { count })).toContain(words);
    }
  });
});
