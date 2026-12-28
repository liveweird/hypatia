import { QueryClient } from "@tanstack/react-query";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, test, vi } from "vitest";
import type { ToadieProblem, ToadieReading } from "../api/toadie";
import i18n from "../i18n";
import { useToadieAddress } from "../hooks/useToadieAddress";
import { toadieSettings } from "../test/assetFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { act, renderWithProviders, screen, waitFor, within } from "../test/render";
import { formatDateTime } from "../utils/relativeTime";
import ToadieReadingStatus from "./ToadieReadingStatus";

afterEach(async () => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

const AT = Date.UTC(2026, 11, 28, 13, 5);
const asOf = () => `Toadie as of ${formatDateTime(AT, "en")}`;
const signIn = (role: "ADMIN" | "USER") => localStorage.setItem("hypatia.auth.roles", JSON.stringify([role]));

/** The server's state, which a test changes under the screen as time would. */
function setup(initial: Partial<ToadieReading> = {}, { role = "USER" as "ADMIN" | "USER", extra = [] as MockRoute[] } = {}) {
  signIn(role);
  const state = { reading: { enabled: true, lastSuccessAt: AT, lastAttemptAt: AT, ...initial } as Partial<ToadieReading> };
  const fetchMock = mockFetch([
    ...extra,
    { match: "/api/v1/toadie", respond: () => jsonResponse(200, toadieSettings("https://toadie.example.test", state.reading)) },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  return { fetchMock, state };
}

const reads = (fetchMock: ReturnType<typeof setup>["fetchMock"]) => fetchMock.mock.calls.filter(([url]) => url === "/api/v1/toadie");
const asks = (fetchMock: ReturnType<typeof setup>["fetchMock"]) =>
  fetchMock.mock.calls.filter(([url]) => url === "/api/v1/toadie/refresh").map(([, init]) => init);

const show = () => renderWithProviders(<ToadieReadingStatus />);
const status = () => screen.findByRole("status");

const refreshAnswers = (respond: MockRoute["respond"]): MockRoute => ({ method: "POST", match: "/api/v1/toadie/refresh", respond });
const running = (reading: Partial<ToadieReading>) =>
  refreshAnswers(() => jsonResponse(202, toadieSettings(null, { enabled: true, lastSuccessAt: AT, ...reading, running: true })));

const PROBLEMS: ReadonlyArray<[ToadieProblem, RegExp]> = [
  ["AUTHENTICATION_FAILED", /Toadie refused Hypatia's key/],
  ["RATE_LIMITED", /had too many requests/],
  ["UPSTREAM_UNAVAILABLE", /could not be reached/],
  ["TIMEOUT", /took too long to answer/],
  ["GRAPHQL_ERROR", /answered with an error/],
  ["INVALID_RESPONSE", /could not make sense/],
  ["SOURCE_CHANGED", /kept changing/],
  ["LIMIT_EXCEEDED", /more than Hypatia can read/],
  ["REVISION_WENT_BACK", /older than Hypatia's copy/],
  ["SOURCE_IS_ANOTHER", /different Toadie/],
  ["INTERNAL_FAILURE", /inside Hypatia itself/],
];

describe("The state of reading Toadie", () => {
  test("is nothing at all while reading Toadie is switched off, and is not polled", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { fetchMock } = setup({ enabled: false, lastSuccessAt: null }, { role: "ADMIN" });
    const { container } = renderWithProviders(<ToadieReadingStatus />);
    await waitFor(() => expect(reads(fetchMock)).toHaveLength(1));
    await act(() => vi.advanceTimersByTimeAsync(120_000));
    expect(reads(fetchMock)).toHaveLength(1);
    expect(container.querySelector("[role]")).toBeNull();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.queryByText(/Toadie/)).not.toBeInTheDocument();
  });

  test("says how old the copy is, to everybody, and offers a user nothing to press", async () => {
    setup();
    show();
    expect(await status()).toHaveTextContent(asOf());
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("says that nothing has been read yet, and gives an administrator Read now", async () => {
    setup({ lastSuccessAt: null, lastAttemptAt: null }, { role: "ADMIN" });
    show();
    expect(await status()).toHaveTextContent("Nothing has been read from Toadie yet.");
    expect(screen.getByRole("button", { name: "Read now" })).toBeEnabled();
  });

  test.each(PROBLEMS)("says %s in plain words, and that the last good reading is shown", async (problem, words) => {
    setup({ problem });
    show();
    const region = await status();
    expect(region).toHaveTextContent("The last attempt to read Toadie failed.");
    expect(region).toHaveTextContent(words);
    expect(region).toHaveTextContent("Hypatia still shows the last good reading.");
    expect(region).toHaveTextContent(asOf());
    expect(region).not.toHaveTextContent(problem);
  });

  test("a failure before the first good reading promises none", async () => {
    setup({ problem: "UPSTREAM_UNAVAILABLE", lastSuccessAt: null });
    show();
    const region = await status();
    expect(region).toHaveTextContent("Nothing has been read from Toadie yet.");
    expect(region).toHaveTextContent("could not be reached");
    expect(region).not.toHaveTextContent("last good reading");
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    setup({ problem: "AUTHENTICATION_FAILED" }, { role: "ADMIN" });
    show();
    expect(await status()).toHaveTextContent("Toadie odrzuciło klucz Hypatii.");
    expect(screen.getByRole("button", { name: "Odczytaj teraz" })).toBeInTheDocument();
  });

  test("asks often while a reading runs, hides the failure of the one before, and slows down once it is over", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { fetchMock, state } = setup({ running: true, problem: "TIMEOUT" });
    show();
    expect(await status()).toHaveTextContent("Reading Toadie now…");
    expect(await status()).not.toHaveTextContent("took too long");
    await act(() => vi.advanceTimersByTimeAsync(4_100));
    expect(reads(fetchMock).length).toBeGreaterThanOrEqual(3);

    state.reading = { ...state.reading, running: false, problem: null };
    await act(() => vi.advanceTimersByTimeAsync(2_100));
    await waitFor(() => expect(screen.getByRole("status")).not.toHaveTextContent("Reading Toadie now…"));
    const settled = reads(fetchMock).length;
    await act(() => vi.advanceTimersByTimeAsync(10_000));
    expect(reads(fetchMock)).toHaveLength(settled);
    // At the modest pace it still looks.
    await act(() => vi.advanceTimersByTimeAsync(25_000));
    expect(reads(fetchMock)).toHaveLength(settled + 1);
  });

  test("stops asking once the screen is left", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { fetchMock } = setup({ running: true });
    const view = show();
    await status();
    view.unmount();
    const before = reads(fetchMock).length;
    await act(() => vi.advanceTimersByTimeAsync(120_000));
    expect(reads(fetchMock)).toHaveLength(before);
  });

  test("one request answers both the address and the state", async () => {
    const { fetchMock } = setup();
    function Both() {
      const address = useToadieAddress();
      return (
        <>
          <p>{address}</p>
          <ToadieReadingStatus />
        </>
      );
    }
    renderWithProviders(<Both />);
    expect(await screen.findByText("https://toadie.example.test")).toBeInTheDocument();
    expect(await status()).toHaveTextContent(asOf());
    expect(reads(fetchMock)).toHaveLength(1);
  });

  test("Read now sends no body, shows the running reading at once and keeps the keyboard on the button", async () => {
    const { fetchMock, state } = setup({}, { role: "ADMIN", extra: [running({})] });
    const user = userEvent.setup();
    show();
    const button = await screen.findByRole("button", { name: "Read now" });
    state.reading = { ...state.reading, running: true };
    await user.click(button);
    await waitFor(() => expect(screen.getByRole("status")).toHaveTextContent("Reading Toadie now…"));
    expect(button).toHaveFocus();
    expect(button).toHaveAttribute("aria-disabled", "true");
    await user.click(button);
    expect(asks(fetchMock)).toHaveLength(1);
    expect(asks(fetchMock)[0]?.body).toBeUndefined();
  });

  test.each([
    [429, { "Retry-After": "7" }, "A reading of Toadie was asked for a moment ago. Try again in 7 seconds."],
    [429, {}, "A reading of Toadie was asked for a moment ago. Try again in 10 seconds."],
    [503, {}, "Action failed (503)"],
    [409, {}, "The state has changed since you saw it, so nothing was done."],
    [500, {}, "Action failed (500)"],
  ] as ReadonlyArray<[number, Record<string, string>, string]>)("a refused Read now (%i) is said in words", async (code, headers, words) => {
    const answer = () => new Response(JSON.stringify({ detail: "from the server" }), { status: code, headers });
    setup({}, { role: "ADMIN", extra: [refreshAnswers(answer)] });
    const user = userEvent.setup();
    show();
    await user.click(await screen.findByRole("button", { name: "Read now" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Toadie was not read");
    expect(alert).toHaveTextContent(words);
    expect(alert).not.toHaveTextContent("from the server");
  });

  test.each([
    ["urn:hypatia:toadie-not-enabled", "Reading Toadie is switched off, so nothing was read."],
    ["urn:hypatia:toadie-connection-unusable", "The stored connection cannot be used, so nothing was read."],
  ])("a Read now refused with %s is said in words of its own", async (type, words) => {
    setup({}, { role: "ADMIN", extra: [refreshAnswers({ status: 409, body: { type, detail: "from the server" } })] });
    const user = userEvent.setup();
    show();
    await user.click(await screen.findByRole("button", { name: "Read now" }));
    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent(words);
    expect(alert).not.toHaveTextContent("from the server");
  });

  test.each([
    ["REVISION_WENT_BACK", /older than Hypatia's copy/],
    ["SOURCE_IS_ANOTHER", /different Toadie from the one the copy came from/],
  ] as const)("a reading held back (%s) says to everybody that the copy stays, and why", async (hold, why) => {
    setup({ heldBack: hold, problem: hold });
    show();
    const region = await status();
    expect(within(region).getByRole("note", { name: "Hypatia keeps its last copy of Toadie" })).toHaveTextContent(why);
    // Said once, not as a failure as well.
    expect(region).not.toHaveTextContent("The last attempt to read Toadie failed.");
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  test("a failure of another kind while a reading is held back is said beside the hold", async () => {
    setup({ heldBack: "REVISION_WENT_BACK", problem: "INTERNAL_FAILURE" });
    show();
    expect(await status()).toHaveTextContent("inside Hypatia itself");
    expect(screen.getByRole("note")).toBeInTheDocument();
  });

  async function openDialog(extra: MockRoute[]) {
    const context = setup({ heldBack: "REVISION_WENT_BACK", problem: "REVISION_WENT_BACK" }, { role: "ADMIN", extra });
    const user = userEvent.setup();
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<ToadieReadingStatus />, { queryClient });
    const opener = await screen.findByRole("button", { name: "Accept Toadie's data" });
    expect(screen.queryByRole("button", { name: "Read now" })).not.toBeInTheDocument();
    await user.click(opener);
    const dialog = await screen.findByRole("dialog", { name: "Take this Toadie's data?" });
    return { ...context, user, opener, dialog, queryClient };
  }

  test("accepting is confirmed in a dialog that says what it does, and sends the hold and the connection that were seen", async () => {
    const { fetchMock, state, user, dialog, queryClient } = await openDialog([running({ heldBack: "REVISION_WENT_BACK" })]);
    expect(dialog).toHaveTextContent("looks for every reference to Toadie again by what it last knew of it");
    expect(dialog).toHaveTextContent("no longer in Toadie");
    // The state moves on under the open dialog: what is sent is still what was seen.
    state.reading = { ...state.reading, heldBack: "SOURCE_IS_ANOTHER", problem: "SOURCE_IS_ANOTHER", connectionRevision: 5 };
    await act(() => queryClient.invalidateQueries());
    await waitFor(() => expect(screen.getByRole("note", { hidden: true })).toHaveTextContent("different Toadie"));
    await user.click(within(dialog).getByRole("button", { name: "Accept" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    expect(asks(fetchMock).map((init) => init?.body)).toEqual([
      JSON.stringify({ accept: "REVISION_WENT_BACK", connectionRevision: 4 }),
    ]);
  });

  test("cancelling sends nothing and gives the keyboard back to the button", async () => {
    const { fetchMock, user, opener, dialog } = await openDialog([]);
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(opener).toHaveFocus());
    expect(asks(fetchMock)).toHaveLength(0);
  });

  test("once the hold is gone, the keyboard is left on the state rather than nowhere", async () => {
    const { state, user, dialog } = await openDialog([
      refreshAnswers(() => jsonResponse(202, toadieSettings(null, { enabled: true, lastSuccessAt: AT, running: true }))),
    ]);
    state.reading = { ...state.reading, heldBack: null, problem: null };
    await user.click(within(dialog).getByRole("button", { name: "Accept" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(screen.getByRole("group", { name: "State of reading Toadie" })).toHaveFocus());
  });

  test("a 409 says that the state has changed, reads it again, and offers no second try", async () => {
    const { fetchMock, user, dialog } = await openDialog([refreshAnswers({ status: 409, body: {} })]);
    const before = reads(fetchMock).length;
    await user.click(within(dialog).getByRole("button", { name: "Accept" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("The state has changed since you saw it");
    expect(within(dialog).getByRole("button", { name: "Accept" })).toBeDisabled();
    await waitFor(() => expect(reads(fetchMock).length).toBeGreaterThan(before));
  });

  test("after a 409 the dialog opened anew sends the connection that is on screen by then", async () => {
    const { fetchMock, state, user, opener, dialog } = await openDialog([refreshAnswers({ status: 409, body: {} })]);
    // The connection was saved while the dialog was open.
    state.reading = { ...state.reading, connectionRevision: 5 };
    const before = reads(fetchMock).length;
    await user.click(within(dialog).getByRole("button", { name: "Accept" }));
    await within(dialog).findByRole("alert");
    await waitFor(() => expect(reads(fetchMock).length).toBeGreaterThan(before));
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());

    await user.click(opener);
    const again = await screen.findByRole("dialog", { name: "Take this Toadie's data?" });
    await user.click(within(again).getByRole("button", { name: "Accept" }));
    await waitFor(() => expect(asks(fetchMock)).toHaveLength(2));
    expect(asks(fetchMock).map((init) => JSON.parse(String(init?.body)) as unknown)).toEqual([
      { accept: "REVISION_WENT_BACK", connectionRevision: 4 },
      { accept: "REVISION_WENT_BACK", connectionRevision: 5 },
    ]);
  });

  test("a 429 says how long to wait and lets the accept be tried again", async () => {
    const answer = () => new Response("{}", { status: 429, headers: { "Retry-After": "1" } });
    const { user, dialog } = await openDialog([refreshAnswers(answer)]);
    await user.click(within(dialog).getByRole("button", { name: "Accept" }));
    expect(await within(dialog).findByRole("alert")).toHaveTextContent("Try again in 1 second.");
    expect(within(dialog).getByRole("button", { name: "Accept" })).toBeEnabled();
  });

  test("a hold met while a reading runs cannot be accepted yet", async () => {
    setup({ heldBack: "SOURCE_IS_ANOTHER", running: true }, { role: "ADMIN" });
    const user = userEvent.setup();
    show();
    const button = await screen.findByRole("button", { name: "Accept Toadie's data" });
    expect(button).toHaveAttribute("aria-disabled", "true");
    await user.click(button);
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("a hold found while an administrator's Read now ran takes that button and leaves the keyboard on the state", async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    const { state } = setup({}, { role: "ADMIN", extra: [running({})] });
    const user = userEvent.setup({ advanceTimers: vi.advanceTimersByTime });
    show();
    const button = await screen.findByRole("button", { name: "Read now" });
    state.reading = { ...state.reading, running: true };
    await user.click(button);
    await waitFor(() => expect(screen.getByRole("status")).toHaveTextContent("Reading Toadie now…"));
    state.reading = { ...state.reading, running: false, heldBack: "REVISION_WENT_BACK", problem: "REVISION_WENT_BACK" };
    await act(() => vi.advanceTimersByTimeAsync(2_100));
    await waitFor(() => expect(screen.getByRole("group", { name: "State of reading Toadie" })).toHaveFocus());
    expect(screen.queryByRole("button", { name: "Read now" })).not.toBeInTheDocument();
  });
});
