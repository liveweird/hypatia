import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { database, syncRunDetail } from "../test/databaseFixtures";
import { mockFetch, type MockRoute } from "../test/http";
import { renderPage, routes, signIn } from "../test/databasePageHarness";

beforeEach(() => signIn(true));
afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

describe("what is stored with a connection and can no longer be read", () => {
  const PASSWORD_TYPE = "urn:hypatia:connection-password-unreadable";
  const CERTIFICATES_TYPE = "urn:hypatia:trusted-certificates-unreadable";
  const unreadable = (flags: {
    passwordUnreadable?: boolean;
    trustedCertificatesUnreadable?: boolean;
  }) => {
    const stored = database();
    return { ...stored, connection: { ...stored.connection!, ...flags } };
  };
  const refusing = (
    path: string,
    body: Record<string, unknown>,
  ): MockRoute => ({
    method: "POST",
    match: path,
    respond: { status: 409, body: { title: "Conflict", status: 409, ...body } },
  });

  test("a password that cannot be opened is a red badge in the place of 'Stored', and nothing else says the password is fine", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([], unreadable({ passwordUnreadable: true }))),
    );
    renderPage();
    const badge = await screen.findByText("Has to be entered again");
    expect(badge.closest("[data-unreadable]")).toHaveAttribute(
      "data-unreadable",
      "password",
    );
    expect(screen.queryByText("Stored")).not.toBeInTheDocument();
    // The card says what to do before the password is typed again: it may have been put there by anybody.
    expect(
      screen.getByText(
        /Check the engine, server, port, user, protection and certificates before you enter it again/,
      ),
    ).toBeInTheDocument();
  });

  test("a password that opens is just stored, and a database with no flag shows no warning", async () => {
    vi.stubGlobal("fetch", mockFetch(routes()));
    renderPage();
    await screen.findByText("Stored");
    expect(
      screen.queryByText("Has to be entered again"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText(/Check the server, port, user/),
    ).not.toBeInTheDocument();
    expect(screen.queryByText(/Cannot be read/)).not.toBeInTheDocument();
  });

  test.each([
    [
      "a connection test",
      "Test connection",
      "/api/v1/databases/1/connection-test",
    ],
    ["an import", "Import now", "/api/v1/databases/1/sync-runs"],
  ])(
    "%s refused for the password says so, by the type of the refusal and not by its words",
    async (_what, button, path) => {
      vi.stubGlobal(
        "fetch",
        mockFetch(
          routes(
            [
              refusing(path, {
                type: PASSWORD_TYPE,
                detail: "any words at all",
              }),
            ],
            unreadable({ passwordUnreadable: true }),
          ),
        ),
      );
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: button }));
      expect(
        await screen.findByText(
          /Hypatia can no longer read the stored password of this connection/,
        ),
      ).toBeInTheDocument();
      expect(screen.queryByText(/has no connection/)).not.toBeInTheDocument();
    },
  );

  test.each([
    [
      "a connection test",
      "Test connection",
      "/api/v1/databases/1/connection-test",
    ],
    ["an import", "Import now", "/api/v1/databases/1/sync-runs"],
  ])(
    "%s refused for the certificates says so, by the type",
    async (_what, button, path) => {
      vi.stubGlobal(
        "fetch",
        mockFetch(
          routes(
            [refusing(path, { type: CERTIFICATES_TYPE })],
            unreadable({ trustedCertificatesUnreadable: true }),
          ),
        ),
      );
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: button }));
      expect(
        await screen.findByText(
          /Hypatia can no longer read the certificates stored with this connection, so it does not know whom to trust/,
        ),
      ).toBeInTheDocument();
    },
  );

  test("a refusal that has the words of the password in them but not its type is not taken for it", async () => {
    const words = "The stored password can no longer be read: enter it again";
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          refusing("/api/v1/databases/1/connection-test", { detail: words }),
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(
      await screen.findByRole("button", { name: "Test connection" }),
    );
    expect(
      await screen.findByText("This database has no connection."),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/Hypatia can no longer read/),
    ).not.toBeInTheDocument();
  });

  test("an import that ended as PASSWORD_UNREADABLE says it in plain words, with no detail of the server", async () => {
    const failed = syncRunDetail({
      id: 7,
      status: "FAILED",
      problem: "PASSWORD_UNREADABLE",
      problemDetail: null,
    });
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes(
          [
            {
              match: "/api/v1/databases/1/sync-runs/7",
              respond: { status: 200, body: failed },
            },
          ],
          unreadable({ passwordUnreadable: true }),
          [failed.run],
        ),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(
      await screen.findByRole("button", { name: "Details of import 7" }),
    );
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(
      await within(drawer).findByText(
        /Hypatia can no longer read the stored password: it was stored by an older version of Hypatia, for another server/,
      ),
    ).toBeInTheDocument();
  });

  test("certificates that cannot be read are not an empty list that the installation's own decide: the page says that nothing is trusted", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([], unreadable({ trustedCertificatesUnreadable: true })),
      ),
    );
    renderPage();
    const note = await screen.findByText(
      /Cannot be read\. This connection was meant to trust certificates of its own/,
    );
    expect(note).toHaveAttribute("data-unreadable", "certificates");
    expect(
      screen.queryByText(/this installation trusts by default decide/),
    ).not.toBeInTheDocument();
    expect(
      screen.getByText("Stored"),
      "the password is another thing",
    ).toBeInTheDocument();
  });

  test("the flags of a regular user's view do not exist: they see no connection at all", async () => {
    signIn(false);
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([], { ...database(), connection: null })),
    );
    renderPage();
    await screen.findByRole("heading", { name: "billing" });
    expect(
      screen.queryByText("Has to be entered again"),
    ).not.toBeInTheDocument();
    expect(screen.queryByText(/Cannot be read/)).not.toBeInTheDocument();
  });
});

test("closing the edit dialog returns the focus to the button that opened it", async () => {
  vi.stubGlobal("fetch", mockFetch(routes()));
  const user = userEvent.setup();
  renderPage();
  const edit = await screen.findByRole("button", { name: "Edit" });
  await user.click(edit);
  const dialog = await screen.findByRole("dialog", { name: "Edit database" });
  await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
  await waitFor(() =>
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
  );
  await waitFor(() => expect(edit).toHaveFocus());
});

test("an empty history says so", async () => {
  vi.stubGlobal(
    "fetch",
    mockFetch(routes([], database({ lastSync: null }), [])),
  );
  renderPage();
  await waitFor(() =>
    expect(screen.getByText("No imports yet")).toBeInTheDocument(),
  );
});
