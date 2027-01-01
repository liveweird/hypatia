import { QueryClient } from "@tanstack/react-query";
import userEvent, { type UserEvent } from "@testing-library/user-event";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { MailProblem, MailSettings } from "../api/mail";
import i18n from "../i18n";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { NEVER_SET_UP, mailSettings } from "../test/mailFixtures";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import MailSettingsCard from "./MailSettingsCard";

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

const SECRET = "correct-horse-battery";

/** The server's state, which a save changes; `extra` routes come first. */
function setup(initial: Partial<MailSettings> = {}, extra: MockRoute[] = []) {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  const state = { settings: mailSettings(initial) };
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/mail/settings", respond: () => jsonResponse(200, state.settings) },
    {
      method: "PUT",
      match: "/api/v1/mail/settings",
      respond: (_url, init) => {
        const sent = JSON.parse(String(init?.body)) as Record<string, unknown>;
        delete sent.password;
        state.settings = { ...state.settings, ...sent, revision: state.settings.revision + 1 };
        return jsonResponse(200, state.settings);
      },
    },
    { method: "POST", match: "/api/v1/mail/settings-test", respond: () => jsonResponse(200, { ok: true, problem: null }) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  renderWithProviders(<MailSettingsCard />, { queryClient });
  return { fetchMock, state, queryClient, user: userEvent.setup() };
}

type Fetch = ReturnType<typeof setup>["fetchMock"];
const bodies = (fetchMock: Fetch, method: string, path: string) =>
  fetchMock.mock.calls
    .filter(([url, init]) => url === path && (init?.method ?? "GET") === method)
    .map(([, init]) => JSON.parse(String(init?.body ?? "null")) as unknown);
const saves = (fetchMock: Fetch) => bodies(fetchMock, "PUT", "/api/v1/mail/settings");
const tests = (fetchMock: Fetch) => bodies(fetchMock, "POST", "/api/v1/mail/settings-test");
const testAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "POST", match: "/api/v1/mail/settings-test", respond });
const saveAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "PUT", match: "/api/v1/mail/settings", respond });

async function open(user: UserEvent, button = "Edit mail settings") {
  await user.click(await screen.findByRole("button", { name: button }));
  const dialog = await screen.findByRole("dialog", { name: "Mail settings" });
  const inside = within(dialog);
  return {
    dialog,
    inside,
    transport: (name: string) => inside.getByRole("radio", { name }),
    host: () => inside.getByRole("textbox", { name: "Host" }),
    port: () => inside.getByRole("textbox", { name: "Port" }),
    encryption: (name: string) => inside.getByRole("radio", { name }),
    username: () => inside.getByRole("textbox", { name: "Username" }),
    password: () => inside.getByLabelText(/^Password/, { selector: "input" }),
    from: () => inside.getByRole("textbox", { name: "From address" }),
    publicUrl: () => inside.getByRole("textbox", { name: "Public address" }),
    test: () => inside.getByRole("button", { name: "Send a test mail" }),
    save: () => inside.getByRole("button", { name: "Save" }),
    cancel: () => inside.getByRole("button", { name: "Cancel" }),
    question: (name: string) => inside.queryByRole("alertdialog", { name }),
  };
}

const UNTESTED = "Save without a successful test?";
const OFF = "Switch mail off?";

async function retype(user: UserEvent, field: HTMLElement, text: string) {
  await user.clear(field);
  if (text !== "") await user.type(field, text);
}

/** Nothing of the client holds the password: neither a query, nor a mutation's variables or answer. */
function cached(queryClient: QueryClient): string {
  return JSON.stringify([
    queryClient.getQueryCache().getAll().map((query) => query.state.data),
    queryClient.getMutationCache().getAll().map((mutation) => [mutation.state.variables, mutation.state.data]),
  ]);
}

describe("The dialog of the mail settings", () => {
  test("is set up from nothing: the port follows the encryption until one is typed", async () => {
    const { user } = setup(NEVER_SET_UP);
    const form = await open(user, "Set up mail");
    expect(form.transport("Off")).toBeChecked();
    expect(form.inside.queryByRole("textbox", { name: "Host" })).not.toBeInTheDocument();
    expect(form.inside.queryByRole("button", { name: "Send a test mail" })).not.toBeInTheDocument();
    expect(form.inside.queryByRole("radio", { name: "Application log (development only)" })).not.toBeInTheDocument();

    await user.click(form.transport("Mail server"));
    expect(form.inside.getByRole("radiogroup", { name: "How mail leaves" })).toBeInTheDocument();
    expect(form.inside.getByRole("radiogroup", { name: /^Encryption/ })).toBeInTheDocument();
    expect(form.port()).toHaveValue("");
    await user.click(form.encryption("STARTTLS"));
    expect(form.port()).toHaveValue("587");
    await user.click(form.encryption("TLS"));
    expect(form.port()).toHaveValue("465");
    await user.click(form.encryption("None"));
    expect(form.port()).toHaveValue("25");
    await retype(user, form.port(), "2525");
    await user.click(form.encryption("TLS"));
    expect(form.port()).toHaveValue("2525");
    await user.clear(form.port());
    await user.click(form.encryption("STARTTLS"));
    expect(form.port()).toHaveValue("587");

    await retype(user, form.port(), "70000");
    expect(form.port()).toHaveAccessibleDescription("Enter a port from 1 to 65535.");
    expect(form.save()).toBeDisabled();
  });

  test("keeps a stored port that is not the usual one, and moves a usual one", async () => {
    const { user } = setup({ port: 2525 });
    const form = await open(user);
    await user.click(form.encryption("TLS"));
    expect(form.port()).toHaveValue("2525");
  });

  test("keeps the stored password for the stored server, and asks for it as soon as one of the four differs", async () => {
    const { user } = setup();
    const form = await open(user);
    expect(form.password()).toHaveValue("");
    expect(form.password()).toHaveAccessibleDescription("Leave empty to keep the stored one.");
    expect(form.password()).not.toBeRequired();
    expect(form.save()).toBeEnabled();

    // The host is compared without case.
    await retype(user, form.host(), "SMTP.example.test");
    expect(form.password()).not.toBeRequired();
    for (const change of [
      () => retype(user, form.host(), "other.example.test"),
      () => retype(user, form.port(), "25"),
      () => user.click(form.encryption("TLS")),
      () => retype(user, form.username(), "another"),
    ]) {
      await retype(user, form.host(), "smtp.example.test");
      await retype(user, form.username(), "hypatia");
      await user.click(form.encryption("STARTTLS"));
      await retype(user, form.port(), "587");
      expect(form.password()).not.toBeRequired();
      await change();
      expect(form.password()).toBeRequired();
      expect(form.password()).toHaveAccessibleDescription(/^Enter the password again/);
      expect(form.save()).toBeDisabled();
      expect(form.test()).toBeDisabled();
    }
    await user.clear(form.username());
    expect(form.password()).toBeDisabled();
    expect(form.password()).toHaveAccessibleDescription("There is no password without a username.");
    expect(form.save()).toBeEnabled();
  });

  test("asks for a password that can no longer be read", async () => {
    const { user } = setup({ passwordUnreadable: true, unusable: true });
    const form = await open(user);
    expect(form.password()).toBeRequired();
    expect(form.password()).toHaveAccessibleDescription("The stored password can no longer be read. Enter it again.");
    expect(within(form.dialog).getByRole("alert")).toHaveTextContent("The stored mail settings cannot be read");
  });

  test("warns that without encryption codes cross readable, and refuses a sign-in so outside development", async () => {
    const { user } = setup({ username: null, hasPassword: false });
    const form = await open(user);
    await user.click(form.encryption("None"));
    expect(within(form.dialog).getByText(/sign-in codes and password reset links cross the network readable/)).toBeInTheDocument();
    expect(form.save()).toBeEnabled();
    await user.type(form.username(), "hypatia");
    await user.type(form.password(), SECRET);
    expect(form.inside.getByRole("radiogroup", { name: /^Encryption/ })).toHaveAccessibleDescription(
      /With a username, choose STARTTLS or TLS\./,
    );
    expect(form.save()).toBeDisabled();
    expect(form.test()).toBeDisabled();
  });

  test("allows a sign-in without encryption, and the application log, in development", async () => {
    const { user, fetchMock } = setup({ logAllowed: true });
    const form = await open(user);
    await user.click(form.encryption("None"));
    await user.type(form.password(), SECRET);
    expect(form.save()).toBeEnabled();
    await user.click(form.transport("Application log (development only)"));
    expect(form.inside.queryByRole("textbox", { name: "Host" })).not.toBeInTheDocument();
    await user.click(form.save());
    // What is not on screen is not changed: the server's fields go as stored, without a password, and nothing is asked.
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toEqual([
      {
        transport: "LOG",
        host: "smtp.example.test",
        port: 587,
        encryption: "STARTTLS",
        username: "hypatia",
        from: "hypatia@example.test",
        publicUrl: "https://hypatia.example.test",
        revision: 4,
      },
    ]);
  });

  test("tests the typed values without saving, then saves them with no question", async () => {
    const { user, fetchMock, queryClient } = setup(NEVER_SET_UP);
    const invalidate = vi.spyOn(queryClient, "invalidateQueries");
    const form = await open(user, "Set up mail");
    await user.click(form.transport("Mail server"));
    await user.type(form.host(), " mail.example.test ");
    await user.click(form.encryption("STARTTLS"));
    await user.type(form.username(), "hypatia");
    await user.type(form.password(), SECRET);
    expect(form.test()).toBeDisabled();
    await user.type(form.from(), "hypatia@example.test");
    await user.type(form.publicUrl(), "https://hypatia.example.test");
    expect(form.test()).toHaveAccessibleDescription(
      "The test mail goes to your own address, with the values as typed above. Nothing is saved. It can take up to 30 seconds.",
    );
    await user.click(form.test());
    expect(await form.inside.findByText("The mail server took the test mail")).toBeInTheDocument();
    expect(saves(fetchMock)).toEqual([]);
    const server = {
      host: "mail.example.test",
      port: 587,
      encryption: "STARTTLS",
      username: "hypatia",
      from: "hypatia@example.test",
      password: SECRET,
    };
    expect(tests(fetchMock)).toEqual([server]);

    // The public address is no part of a test.
    await user.type(form.publicUrl(), "/");
    await user.click(form.save());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toEqual([
      { transport: "SMTP", ...server, publicUrl: "https://hypatia.example.test/", revision: 0 },
    ]);
    await waitFor(() => expect(invalidate.mock.calls.map(([filters]) => filters?.queryKey)).toContainEqual(["loginOptions"]));
    // The same button, now under its other words, has the keyboard back.
    const edit = await screen.findByRole("button", { name: "Edit mail settings" });
    await waitFor(() => expect(edit).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(SECRET);
    await waitFor(() => expect(cached(queryClient)).not.toContain(SECRET));
  });

  test("asks before it saves a server that was not tested, naming who could be kept out, and never blocks", async () => {
    const { user, fetchMock } = setup();
    const form = await open(user);
    await user.type(form.from(), "x");
    await user.click(form.save());
    const question = form.question(UNTESTED)!;
    expect(question).toHaveTextContent("These settings have not been tested successfully as they are now.");
    expect(question).toHaveTextContent(
      "3 people sign in with a code sent by mail and could not sign in if something here is wrong. That includes 1 administrator.",
    );
    expect(saves(fetchMock)).toEqual([]);
    const back = within(question).getByRole("button", { name: "Go back" });
    await waitFor(() => expect(back).toHaveFocus());
    await user.click(back);
    expect(form.question(UNTESTED)).not.toBeInTheDocument();
    await waitFor(() => expect(form.save()).toHaveFocus());

    await user.click(form.save());
    await user.click(within(form.question(UNTESTED)!).getByRole("button", { name: "Save anyway" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toHaveLength(1);
    await waitFor(() => expect(screen.getByRole("button", { name: "Edit mail settings" })).toHaveFocus());
  });

  test("counts a test only while nothing that it tried has changed", async () => {
    const { user } = setup();
    const form = await open(user);
    for (const change of [
      () => user.type(form.host(), "x"),
      () => retype(user, form.port(), "2525"),
      () => user.click(form.encryption("TLS")),
      () => user.type(form.username(), "x"),
      () => user.type(form.password(), "x"),
      () => user.type(form.from(), "x"),
    ]) {
      if ((form.password() as HTMLInputElement).value === "") await user.type(form.password(), SECRET);
      await user.click(form.test());
      await form.inside.findByText("The mail server took the test mail");
      await change();
      expect(form.inside.queryByText("The mail server took the test mail")).not.toBeInTheDocument();
      await user.click(form.save());
      expect(form.question(UNTESTED)).toBeInTheDocument();
    }
    // Changing a field takes the question back too.
    await user.type(form.host(), "y");
    expect(form.question(UNTESTED)).not.toBeInTheDocument();
  });

  test("asks before it saves a server whose test did not come through", async () => {
    const { user } = setup({}, [testAnswers({ status: 200, body: { ok: false, problem: "NOT_CONFIRMED" } })]);
    const form = await open(user);
    await user.type(form.from(), "x");
    await user.click(form.test());
    await form.inside.findByText("The test mail did not go");
    await user.click(form.save());
    expect(form.question(UNTESTED)).toBeInTheDocument();
  });

  test("asks before it switches mail off, and sends the server as stored", async () => {
    const { user, fetchMock } = setup({ codeByMail: { people: 5, administrators: 0 } });
    const form = await open(user);
    await user.type(form.host(), "typed-and-left");
    await user.click(form.transport("Off"));
    await user.click(form.save());
    const question = form.question(OFF)!;
    expect(question).toHaveTextContent(
      "5 people sign in with a code sent by mail and will not be able to sign in. No administrator is among them.",
    );
    await user.click(within(question).getByRole("button", { name: "Switch off" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toEqual([
      expect.objectContaining({ transport: "OFF", host: "smtp.example.test", username: "hypatia", revision: 4 }),
    ]);
  });

  test("asks in fewer words when nobody signs in with a mailed code", async () => {
    const { user } = setup({ codeByMail: { people: 0, administrators: 0 } });
    const form = await open(user);
    await user.type(form.from(), "x");
    await user.click(form.save());
    expect(form.question(UNTESTED)).not.toHaveTextContent("sign");
    await user.click(form.transport("Off"));
    await user.click(form.save());
    expect(form.question(OFF)).toHaveTextContent("Hypatia will send nothing, and password reset by mail stops working.");
    expect(form.question(OFF)).not.toHaveTextContent("code");
  });

  test("asks nothing where mail goes on leaving as it did", async () => {
    const { user, fetchMock } = setup();
    const form = await open(user);
    await user.type(form.publicUrl(), "x");
    await user.click(form.save());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toHaveLength(1);
  });

  test("another sender and public address need no password", async () => {
    const { user, fetchMock } = setup();
    const form = await open(user);
    await user.clear(form.from());
    await user.type(form.from(), "other@example.test");
    await user.type(form.publicUrl(), "x");
    await user.click(form.save());
    await user.click(screen.getByRole("button", { name: "Save anyway" }));
    await waitFor(() => expect(saves(fetchMock)).toHaveLength(1));
  });

  test("asks before it saves a server as stored that sends nothing now", async () => {
    const { user } = setup({ unusable: true });
    const form = await open(user);
    await user.click(form.save());
    expect(form.question(UNTESTED)).toBeInTheDocument();
  });

  test("asks nothing where mail was off and stays off", async () => {
    const { user, fetchMock } = setup(NEVER_SET_UP);
    const form = await open(user, "Set up mail");
    await user.type(form.publicUrl(), "https://hypatia.example.test");
    await user.click(form.save());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock)).toHaveLength(1);
  });

  test.each<[MailProblem, RegExp]>([
    ["HOST_NOT_ALLOWED", /^Hypatia does not connect to this address/],
    ["UNREACHABLE", /could not be reached/],
    ["TIMEOUT", /did not answer in time/],
    ["TLS_FAILED", /^The protected connection failed/],
    ["SIGN_IN_REFUSED", /refused the sign-in/],
    ["SENDER_REFUSED", /refused the from address/],
    ["RECIPIENT_REFUSED", /refused to deliver to your address/],
    ["MESSAGE_REFUSED", /refused the message itself/],
    ["NOT_CONFIRMED", /did not confirm it/],
    ["INTERNAL_FAILURE", /^Hypatia itself failed/],
  ])("says what to do about %s", async (problem, words) => {
    const { user } = setup({}, [testAnswers({ status: 200, body: { ok: false, problem } })]);
    const form = await open(user);
    await user.click(form.test());
    expect(await form.inside.findByText(words)).toBeInTheDocument();
    expect(form.dialog).not.toHaveTextContent(problem);
  });

  test("says when a test may be tried again", async () => {
    const { user } = setup({}, [
      testAnswers(() => new Response("{}", { status: 429, headers: { "Retry-After": "42" } })),
    ]);
    const form = await open(user);
    await user.click(form.test());
    expect(await form.inside.findByText(/Try again in 42 seconds\.$/)).toBeInTheDocument();
  });

  test("says that a test is running where the server names no time", async () => {
    const { user } = setup({}, [testAnswers({ status: 429, body: {} })]);
    const form = await open(user);
    await user.click(form.test());
    expect(await form.inside.findByText("Another test is running. Try again shortly.")).toBeInTheDocument();
  });

  test("says that it is not known whether the mail went when no answer came in time", async () => {
    const { user } = setup({}, [testAnswers(() => Promise.reject(new DOMException("late", "TimeoutError")))]);
    const form = await open(user);
    await user.click(form.test());
    expect(await form.inside.findByText(/it is not known whether the mail went/)).toBeInTheDocument();
  });

  test("shows a refusal of a test at its field, until that field changes", async () => {
    const detail = "from must be one e-mail address of ASCII characters without a name, at most 254 characters";
    const { user } = setup({}, [testAnswers({ status: 400, body: { status: 400, detail } })]);
    const form = await open(user);
    await user.click(form.test());
    await waitFor(() => expect(form.from()).toHaveAccessibleDescription(/^The server refused this address\./));
    expect(form.dialog).not.toHaveTextContent("ASCII");
    await user.type(form.from(), "x");
    expect(form.from()).not.toHaveAccessibleDescription(/refused/);
  });

  test.each([
    ["host must be a host name", "host", /^The server refused this host/],
    ["port must be between 1 and 65535", "port", /^The server refused this port/],
    ["username must be at most 320 characters", "username", /refused this username/],
    ["password must be at most 1000 characters", "password", /refused this password/],
    ["password is required: there is no stored one that can be read", "password", /^Enter the password/],
    ["publicUrl must be an https address", "publicUrl", /Give an https address/],
  ] as const)("shows the refusal \"%s\" at the field it names", async (detail, field, words) => {
    const { user } = setup({}, [saveAnswers({ status: 400, body: { status: 400, detail } })]);
    const form = await open(user);
    await user.click(form.save());
    await waitFor(() => expect(form[field]()).toHaveAccessibleDescription(words));
    expect(form.inside.queryByText("The mail settings were not saved")).not.toBeInTheDocument();
    await waitFor(() => expect(form.save()).toHaveFocus());
  });

  test("says a refusal of a field that is not on screen above the buttons", async () => {
    const { user } = setup({}, [saveAnswers({ status: 400, body: { status: 400, detail: "from must be one e-mail address" } })]);
    const form = await open(user);
    await user.click(form.transport("Off"));
    await user.click(form.save());
    await user.click(form.inside.getByRole("button", { name: "Switch off" }));
    expect(await form.inside.findByText("The server refused these values. Check the fields.")).toBeInTheDocument();
  });

  test("says that the settings were being written, and keeps what was typed", async () => {
    const busy = { status: 409, type: "urn:hypatia:database-busy", databases: [] };
    const { user } = setup({}, [saveAnswers({ status: 409, body: busy })]);
    const form = await open(user);
    await user.type(form.from(), "x");
    await user.click(form.save());
    await user.click(form.inside.getByRole("button", { name: "Save anyway" }));
    expect(await form.inside.findByText(/were being written by somebody else/)).toBeInTheDocument();
    expect(form.from()).toHaveValue("hypatia@example.testx");
  });

  test("after somebody else saved, loads theirs, keeps what was typed and drops a password typed for another server", async () => {
    let conflicts = 1;
    const { user, fetchMock, state } = setup({}, [
      saveAnswers((_url, init) => {
        if (conflicts-- > 0) return jsonResponse(409, { status: 409, type: "urn:hypatia:mail-settings-changed" });
        const sent = JSON.parse(String(init?.body)) as { revision: number };
        return jsonResponse(200, mailSettings({ revision: sent.revision + 1 }));
      }),
    ]);
    const form = await open(user);
    await user.type(form.from(), ".pl");
    await user.type(form.password(), SECRET);
    state.settings = mailSettings({ host: "relay.example.test", publicUrl: "https://new.example.test", revision: 9 });
    await user.click(form.save());
    await user.click(form.inside.getByRole("button", { name: "Save anyway" }));
    const load = await form.inside.findByRole("button", { name: "Load the latest version" });
    await waitFor(() => expect(load).toHaveFocus());
    await user.click(load);

    expect(await form.inside.findByText("Host: relay.example.test:587")).toBeInTheDocument();
    expect(form.inside.getByText(/so the password was cleared\./)).toBeInTheDocument();
    expect(form.host()).toHaveValue("relay.example.test");
    expect(form.publicUrl()).toHaveValue("https://new.example.test");
    expect(form.from()).toHaveValue("hypatia@example.test.pl");
    expect(form.password()).toHaveValue("");
    await waitFor(() => expect(form.transport("Mail server")).toHaveFocus());

    await user.click(form.save());
    await user.click(form.inside.getByRole("button", { name: "Save anyway" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(saves(fetchMock).at(-1)).toMatchObject({ host: "relay.example.test", from: "hypatia@example.test.pl", revision: 9 });
    expect(saves(fetchMock).at(-1)).not.toHaveProperty("password");
  });

  test("starts anew each time, and keeps nothing of a typed password", async () => {
    const { user, queryClient } = setup();
    const form = await open(user);
    await user.type(form.password(), SECRET);
    await user.click(form.test());
    await form.inside.findByText("The mail server took the test mail");
    await user.click(form.cancel());
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("button", { name: "Edit mail settings" })).toHaveFocus());
    expect(document.body.innerHTML).not.toContain(SECRET);
    await waitFor(() => expect(queryClient.getMutationCache().getAll()).toHaveLength(0));
    expect(cached(queryClient)).not.toContain(SECRET);
    const again = await open(user);
    expect(again.password()).toHaveValue("");
    expect(again.inside.queryByText("The mail server took the test mail")).not.toBeInTheDocument();
  });

  test.each([
    [1, 1, "1 osoba loguje się", "W tym 1 konto administratora."],
    [3, 2, "3 osoby logują się", "W tym 2 konta administratorów."],
    [12, 5, "12 osób loguje się", "W tym 5 kont administratorów."],
    [22, 0, "22 osoby logują się", "Nie ma wśród nich żadnego konta administratora."],
  ])("counts %i people and %i administrators in Polish", async (people, administrators, who, whom) => {
    await i18n.changeLanguage("pl");
    for (const key of ["settings.mail.confirm.offPeople", "settings.mail.confirm.untestedPeople"] as const) {
      expect(i18n.t(key, { count: people })).toContain(who);
    }
    expect(i18n.t("settings.mail.confirm.administrators", { count: administrators })).toBe(whom);
  });
});
