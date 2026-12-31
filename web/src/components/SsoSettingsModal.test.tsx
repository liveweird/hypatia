import { QueryClient } from "@tanstack/react-query";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { SsoSettings } from "../api/sso";
import i18n from "../i18n";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { NO_SSO, REDIRECT_URI, ssoSettings } from "../test/ssoFixtures";
import SsoSettingsCard from "./SsoSettingsCard";

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

const PATH = "/api/v1/sso/settings";
const SECRET = "correct-horse-battery";
const LINKED = "Linked accounts may be kept out";

/** The server's state, which a save changes; `extra` routes come first. */
function setup(initial: Partial<SsoSettings> = {}, extra: MockRoute[] = []) {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  const state = { settings: ssoSettings(initial) };
  const fetchMock = mockFetch([
    ...extra,
    { match: PATH, respond: () => jsonResponse(200, state.settings) },
    {
      method: "PUT",
      match: PATH,
      respond: (_url, init) => {
        const sent = JSON.parse(String(init?.body)) as Record<string, unknown>;
        delete sent.clientSecret;
        state.settings = { ...state.settings, ...sent, revision: state.settings.revision + 1 };
        return jsonResponse(200, state.settings);
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  renderWithProviders(<SsoSettingsCard />, { queryClient });
  return { fetchMock, state, queryClient, user: userEvent.setup() };
}

type Fetch = ReturnType<typeof setup>["fetchMock"];
const saves = (fetchMock: Fetch) =>
  fetchMock.mock.calls
    .filter(([url, init]) => url === PATH && init?.method === "PUT")
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);
const saveAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "PUT", match: PATH, respond });

async function open(user: UserEvent, button = "Edit single sign-on") {
  await user.click(await screen.findByRole("button", { name: button }));
  const dialog = await screen.findByRole("dialog", { name: "Single sign-on settings" });
  const inside = within(dialog);
  return {
    dialog,
    inside,
    label: () => inside.getByRole("textbox", { name: "Name on the sign-in page" }),
    issuer: () => inside.getByRole("textbox", { name: "Issuer" }),
    clientId: () => inside.getByRole("textbox", { name: "Client ID" }),
    secret: () => inside.getByLabelText(/^Client secret/, { selector: "input" }),
    scopes: () => inside.getByRole("textbox", { name: "Scopes" }),
    domains: () => inside.getByRole("textbox", { name: "Admitted e-mail domains" }),
    autoProvision: () => inside.getByRole("switch", { name: "Create an account at the first sign-in" }),
    save: () => inside.getByRole("button", { name: "Save" }),
    cancel: () => inside.getByRole("button", { name: "Cancel" }),
  };
}

async function retype(user: UserEvent, field: HTMLElement, text: string) {
  await user.clear(field);
  if (text !== "") await user.type(field, text);
}

const closed = () => waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

/** Nothing of the client holds the secret: neither a query, nor a mutation's variables or answer. */
function cached(queryClient: QueryClient): string {
  return JSON.stringify([
    queryClient.getQueryCache().getAll().map((query) => query.state.data),
    queryClient.getMutationCache().getAll().map((mutation) => [mutation.state.variables, mutation.state.data]),
  ]);
}

describe("The dialog of single sign-on", () => {
  test("is set up from nothing, sends the typed values, and keeps the secret nowhere", async () => {
    const { user, fetchMock, queryClient } = setup({ ...NO_SSO, scopes: "openid email profile" });
    const invalidate = vi.spyOn(queryClient, "invalidateQueries");
    const form = await open(user, "Set up single sign-on");
    expect(form.label()).toHaveValue("Okta");
    expect(form.label()).toHaveAccessibleDescription("The button there reads “Sign in with” and this name. Empty means Okta.");
    expect(form.secret()).toBeDisabled();
    expect(form.secret()).toHaveAccessibleDescription("Enter the issuer and the client ID first.");
    await user.type(form.issuer(), " https://id.example.test ");
    await user.type(form.clientId(), "hypatia");
    expect(form.secret()).toBeEnabled();
    expect(form.secret()).not.toBeRequired();
    expect(form.secret()).toHaveAccessibleDescription(
      "The secret of this client at the provider. Without it single sign-on cannot be tested.",
    );
    await user.type(form.secret(), SECRET);
    await retype(user, form.scopes(), "openid  groups");
    await user.type(form.domains(), "@Example.COM, example.org{enter}xn--bcher-kva.example");
    expect(form.autoProvision()).not.toBeChecked();
    expect(form.autoProvision()).toHaveAccessibleDescription(/^Without it, only people who have an account can sign in\./);
    await user.click(form.autoProvision());
    await user.click(form.save());
    await closed();

    expect(saves(fetchMock)).toEqual([
      {
        label: "Okta",
        issuer: "https://id.example.test",
        clientId: "hypatia",
        clientSecret: SECRET,
        scopes: "openid  groups",
        allowedEmailDomains: ["example.com", "example.org", "xn--bcher-kva.example"],
        autoProvision: true,
        enabled: false,
        revision: 0,
      },
    ]);
    await waitFor(() => expect(invalidate.mock.calls.map(([filters]) => filters?.queryKey)).toContainEqual(["loginOptions"]));
    // The same button, now under its other words, has the keyboard back.
    const edit = await screen.findByRole("button", { name: "Edit single sign-on" });
    await waitFor(() => expect(edit).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(SECRET);
    await waitFor(() => expect(cached(queryClient)).not.toContain(SECRET));
  });

  test("keeps the stored secret while the issuer and client ID stay, and asks for it again for another", async () => {
    const { user, fetchMock } = setup();
    const form = await open(user);
    expect(form.secret()).toHaveValue("");
    expect(form.secret()).not.toBeRequired();
    expect(form.secret()).toHaveAccessibleDescription("Leave empty to keep the stored one.");
    for (const field of [form.issuer, form.clientId]) {
      await user.type(field(), "x");
      expect(form.secret()).toBeRequired();
      expect(form.secret()).toHaveAccessibleDescription(/^Enter the client secret again/);
      expect(form.save()).toBeDisabled();
      await user.type(field(), "{backspace}");
      expect(form.secret()).not.toBeRequired();
      expect(form.save()).toBeEnabled();
    }
    // With no issuer there is nothing a secret could belong to: what was typed is not sent.
    await user.type(form.secret(), SECRET);
    await user.clear(form.issuer());
    expect(form.secret()).toBeDisabled();
    await user.click(form.save());
    await closed();
    expect(saves(fetchMock)).toEqual([expect.objectContaining({ issuer: null, enabled: true, revision: 5 })]);
    expect(saves(fetchMock)[0]).not.toHaveProperty("clientSecret");
  });

  test("sends nothing for the fields that are left empty", async () => {
    const { user, fetchMock } = setup({ enabled: false, inEffect: false });
    const form = await open(user);
    for (const field of [form.label, form.issuer, form.clientId, form.scopes, form.domains]) await user.clear(field());
    await user.click(form.save());
    await closed();
    expect(saves(fetchMock)).toEqual([
      { label: null, issuer: null, clientId: null, scopes: null, allowedEmailDomains: [], autoProvision: false, enabled: false, revision: 5 },
    ]);
  });

  test("asks for a secret that can no longer be read", async () => {
    const { user } = setup({ clientSecretUnreadable: true, tested: false });
    const form = await open(user);
    expect(form.secret()).toHaveAccessibleDescription("The stored client secret can no longer be read. Enter it again.");
    expect(within(form.dialog).getByRole("alert", { name: "The stored client secret cannot be read" })).toBeInTheDocument();
    expect(form.save()).toBeEnabled();
  });

  test.each([
    ["groups", false],
    ["openid groups\"", false],
    ["openid groups", true],
    ["   ", true],
  ])("judges the scopes %j", async (scopes, valid) => {
    const { user } = setup();
    const form = await open(user);
    await retype(user, form.scopes(), scopes);
    if (valid) {
      expect(form.save()).toBeEnabled();
    } else {
      expect(form.save()).toBeDisabled();
      expect(form.scopes()).toHaveAccessibleDescription(/Include openid, and separate the scopes by spaces\./);
    }
  });

  test.each(["-example.com", "example.com-", "exa_mple.com", "bücher.example", "a/b", `${"a".repeat(250)}.com`])(
    "refuses the domain %j at its field",
    async (domain) => {
      const { user } = setup();
      const form = await open(user);
      await retype(user, form.domains(), domain);
      expect(form.domains()).toHaveAccessibleDescription(/cannot be admitted\. Use the letters a to z/);
      expect(form.save()).toBeDisabled();
    },
  );

  test("takes at most 100 domains, each counted once", async () => {
    const domains = Array.from({ length: 100 }, (_, index) => `d${index}.example`);
    const { user } = setup({ allowedEmailDomains: domains });
    const form = await open(user);
    await user.type(form.domains(), "{enter}D0.example");
    expect(form.save()).toBeEnabled();
    await user.type(form.domains(), "{enter}one.more");
    expect(form.domains()).toHaveAccessibleDescription(/Give at most 100 domains\./);
    expect(form.save()).toBeDisabled();
  });

  test.each([
    [1, "1 account is linked to a single sign-on identity. If that identity is of another issuer than this one,"],
    [4, "4 accounts are linked to single sign-on identities. The owners of those linked at another issuer than this one"],
  ])("warns that another issuer may keep %i linked accounts out, claiming nothing about where they are linked", async (linkedAccounts, words) => {
    const { user } = setup({ linkedAccounts });
    const form = await open(user);
    expect(form.inside.queryByText(LINKED)).not.toBeInTheDocument();
    await user.type(form.issuer(), "/realm");
    expect(form.inside.getByRole("note", { name: LINKED })).toHaveTextContent(words);
    expect(form.inside.getByRole("note", { name: LINKED })).not.toHaveTextContent("id.example.test");
    await retype(user, form.issuer(), "https://id.example.test");
    expect(form.inside.queryByText(LINKED)).not.toBeInTheDocument();
  });

  test("does not warn about another issuer where no account is linked", async () => {
    const { user } = setup({ linkedAccounts: 0 });
    const form = await open(user);
    await retype(user, form.issuer(), "https://other.example.test");
    expect(form.inside.queryByText(LINKED)).not.toBeInTheDocument();
  });

  test("warns where no issuer is in use yet: after the update from the variables accounts are linked already", async () => {
    const { user } = setup({ issuer: null, enabled: false, inEffect: false, tested: false, inUse: null, linkedAccounts: 4 });
    const form = await open(user);
    expect(form.inside.queryByText(LINKED)).not.toBeInTheDocument();
    await user.type(form.issuer(), "https://id.example.test");
    expect(form.inside.getByRole("note", { name: LINKED })).toHaveTextContent("4 accounts are linked");
  });

  test("warns about another issuer that was saved and not tested yet", async () => {
    const { user } = setup({ issuer: "https://other.example.test", tested: false });
    const form = await open(user);
    expect(form.inside.getByText(LINKED)).toBeInTheDocument();
  });

  test("shows the two addresses to register, each with its own copy button", async () => {
    const { user } = setup();
    const form = await open(user);
    const writeText = vi.spyOn(navigator.clipboard, "writeText").mockResolvedValue(undefined);
    expect(form.inside.getByText(REDIRECT_URI)).toBeInTheDocument();
    expect(form.inside.getByText(`${window.location.origin}/login`)).toBeInTheDocument();
    const redirect = form.inside.getByRole("button", { name: "Copy the redirect address" });
    expect(redirect).toHaveTextContent("Copy");
    await user.click(redirect);
    expect(writeText).toHaveBeenLastCalledWith(REDIRECT_URI);
    expect(redirect).toHaveAccessibleName("Copied");
    await user.click(form.inside.getByRole("button", { name: "Copy the sign-out address" }));
    expect(writeText).toHaveBeenLastCalledWith(`${window.location.origin}/login`);
  });

  test("says where the two addresses come from while there is no public address", async () => {
    const { user } = setup({ redirectUri: null, postLogoutRedirectUri: null, httpAllowed: true });
    const form = await open(user);
    expect(form.inside.getByText(/Set it in the mail settings\.$/)).toBeInTheDocument();
    expect(form.inside.queryByRole("button", { name: "Copy the redirect address" })).not.toBeInTheDocument();
    expect(form.issuer()).toHaveAccessibleDescription(/Development also allows http:\/\/\./);
  });

  test.each([
    ["label must be at most 50 characters without control characters", "label", /refused this name/],
    ["issuer must be an https URL", "issuer", /refused this issuer\. Give an https address/],
    ["clientId must be at most 255 characters without control characters", "clientId", /refused this client ID/],
    ["clientSecret must be at most 1000 characters without control characters", "secret", /refused this client secret/],
    [
      "clientSecret is required for another issuer or clientId: the stored secret is never sent to another one",
      "secret",
      /Enter the client secret: the stored one is never sent/,
    ],
    ["scopes must be space-separated scope tokens including openid", "scopes", /refused these scopes/],
    ["allowedEmailDomains has an invalid domain entry", "domains", /refused these domains/],
  ] as const)("shows the refusal \"%s\" at the field it names, until that field changes", async (detail, field, words) => {
    // Not a development installation, where the refusal of an issuer speaks of https alone.
    const { user } = setup({ httpAllowed: false }, [saveAnswers({ status: 400, body: { status: 400, detail } })]);
    const form = await open(user);
    await user.click(form.save());
    await waitFor(() => expect(form[field]()).toHaveAccessibleDescription(words));
    expect(form.inside.queryByText("The single sign-on settings were not saved")).not.toBeInTheDocument();
    await waitFor(() => expect(form.save()).toHaveFocus());
    await user.type(form[field](), "x");
    expect(form[field]()).not.toHaveAccessibleDescription(words);
  });

  test("says an http issuer is allowed where it is, when the issuer is refused", async () => {
    const detail = "issuer must be an https URL (http is allowed in development)";
    const { user } = setup({ httpAllowed: true }, [saveAnswers({ status: 400, body: { status: 400, detail } })]);
    const form = await open(user);
    await user.click(form.save());
    await waitFor(() => expect(form.issuer()).toHaveAccessibleDescription(/Give an http or https address/));
  });

  test("tells the address rule of a refused issuer, in both languages", async () => {
    const detail = "issuer must not be a link-local, unspecified, multicast or cloud metadata address";
    const { user } = setup({}, [saveAnswers({ status: 400, body: { status: 400, detail } })]);
    const form = await open(user);
    await user.click(form.save());
    await waitFor(() =>
      expect(form.issuer()).toHaveAccessibleDescription(
        /Link-local, unspecified, multicast and cloud metadata addresses are not admitted, and an IPv4 address is written as four decimal numbers\./,
      ),
    );
    for (const key of ["settings.sso.refused.issuer", "settings.sso.refused.issuerHttp"] as const) {
      expect(i18n.getFixedT("pl")(key)).toContain("metadanych chmury");
      expect(i18n.getFixedT("pl")(key)).toContain("cztery liczby");
    }
  });

  test.each<[string, number, object, RegExp]>([
    ["a refusal of no field", 400, { status: 400, detail: "Failed to convert request body" }, /refused these values/],
    ["no permission", 403, {}, /Only an administrator can do this\./],
    ["a busy database", 409, { status: 409, type: "urn:hypatia:database-busy", databases: [] }, /being written by somebody else/],
    ["a failure", 500, {}, /500/],
  ])("says %s above the buttons, and keeps what was typed", async (_what, status, body, words) => {
    const { user } = setup({}, [saveAnswers({ status, body })]);
    const form = await open(user);
    await user.type(form.label(), " ID");
    await user.click(form.save());
    const failed = await form.inside.findByRole("alert", { name: "The single sign-on settings were not saved" });
    expect(failed).toHaveTextContent(words);
    expect(form.label()).toHaveValue("Okta ID");
  });

  const CHANGED = { status: 409, type: "urn:hypatia:sso-settings-changed" };

  test("after somebody else saved, loads theirs, keeps what was typed and drops a secret typed for another client", async () => {
    let conflicts = 1;
    const { user, fetchMock, state } = setup({}, [
      saveAnswers((_url, init) => {
        if (conflicts-- > 0) return jsonResponse(409, CHANGED);
        const sent = JSON.parse(String(init?.body)) as { revision: number };
        return jsonResponse(200, ssoSettings({ revision: sent.revision + 1 }));
      }),
    ]);
    const form = await open(user);
    await user.type(form.label(), " ID");
    await user.type(form.secret(), SECRET);
    state.settings = ssoSettings({ clientId: "another", allowedEmailDomains: [], autoProvision: true, revision: 9 });
    await user.click(form.save());
    const load = await form.inside.findByRole("button", { name: "Load the latest version" });
    await waitFor(() => expect(load).toHaveFocus());
    await user.click(load);

    expect(await form.inside.findByText("Client ID: another")).toBeInTheDocument();
    expect(form.inside.getByText("Admitted e-mail domains: any")).toBeInTheDocument();
    expect(form.inside.getByText("Create an account at the first sign-in: On")).toBeInTheDocument();
    expect(form.inside.getByText(/so the secret was cleared\./)).toBeInTheDocument();
    expect(form.clientId()).toHaveValue("another");
    expect(form.domains()).toHaveValue("");
    expect(form.autoProvision()).toBeChecked();
    expect(form.label()).toHaveValue("Okta ID");
    expect(form.secret()).toHaveValue("");
    await waitFor(() => expect(form.label()).toHaveFocus());

    await user.click(form.save());
    await closed();
    expect(saves(fetchMock).at(-1)).toMatchObject({ clientId: "another", label: "Okta ID", revision: 9 });
    expect(saves(fetchMock).at(-1)).not.toHaveProperty("clientSecret");
  });

  test("keeps a typed secret where the issuer and client ID are still those it was typed beside", async () => {
    let conflicts = 1;
    const { user, state } = setup({}, [
      saveAnswers(() => (conflicts-- > 0 ? jsonResponse(409, CHANGED) : jsonResponse(500, {}))),
    ]);
    const form = await open(user);
    await user.type(form.secret(), SECRET);
    state.settings = ssoSettings({ label: "Keycloak", revision: 9 });
    await user.click(form.save());
    await user.click(await form.inside.findByRole("button", { name: "Load the latest version" }));
    await waitFor(() => expect(form.label()).toHaveValue("Keycloak"));
    expect(form.secret()).toHaveValue(SECRET);
    expect(form.inside.queryByText(/so the secret was cleared\./)).not.toBeInTheDocument();
  });

  test("starts anew each time, and keeps nothing of a typed secret", async () => {
    const { user, queryClient } = setup({}, [saveAnswers({ status: 500, body: {} })]);
    const form = await open(user);
    await user.type(form.secret(), SECRET);
    await user.click(form.save());
    await form.inside.findByRole("alert", { name: "The single sign-on settings were not saved" });
    await user.click(form.cancel());
    await closed();
    await waitFor(() => expect(screen.getByRole("button", { name: "Edit single sign-on" })).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(SECRET);
    await waitFor(() => expect(queryClient.getMutationCache().getAll()).toHaveLength(0));
    expect(cached(queryClient)).not.toContain(SECRET);
    const again = await open(user);
    expect(again.secret()).toHaveValue("");
    expect(again.inside.queryByText("The single sign-on settings were not saved")).not.toBeInTheDocument();
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    const { user } = setup();
    await user.click(await screen.findByRole("button", { name: "Edytuj logowanie jednokrotne" }));
    const form = within(await screen.findByRole("dialog", { name: "Ustawienia logowania jednokrotnego" }));
    await user.type(form.getByRole("textbox", { name: "Wydawca" }), "/x");
    expect(form.getByRole("note", { name: "Połączone konta mogą stracić dostęp" })).toHaveTextContent("4 konta są połączone");
    expect(form.getByRole("switch", { name: "Twórz konto przy pierwszym logowaniu" })).toBeInTheDocument();
    expect(form.getByRole("button", { name: "Kopiuj adres przekierowania" })).toHaveTextContent("Kopiuj");
    for (const [count, words] of [
      [1, "1 konto jest połączone"],
      [5, "5 kont jest połączonych"],
    ] as const) {
      expect(i18n.t("settings.sso.form.linked", { count })).toContain(words);
    }
  });
});
