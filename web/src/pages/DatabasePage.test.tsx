import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import DatabasePage from "./DatabasePage";
import { classificationRef, database, syncRun, syncRunDetail, trustedCertificate } from "../test/databaseFixtures";
import { jsonResponse, mockFetch, type MockRoute } from "../test/http";
import { renderWithProviders } from "../test/render";
import { formatDateTime } from "../utils/relativeTime";
import { QueryClient } from "@tanstack/react-query";

const TOKEN_KEY = "hypatia.auth.token";
const ROLES_KEY = "hypatia.auth.roles";

const ASSET = {
  asset: { id: 100, description: "Invoices and payments.", classifications: [classificationRef()] },
  keys: [],
  linkCounts: {},
};

function runsPage(items: unknown[]) {
  return { status: 200, body: { items, page: 1, pageSize: 10, total: items.length } };
}

function routes(extra: MockRoute[] = [], db = database(), runs: unknown[] = [syncRun()]): MockRoute[] {
  return [
    ...extra,
    { match: "/api/v1/databases/1", respond: { status: 200, body: db } },
    { match: "/api/v1/assets/100", respond: { status: 200, body: ASSET } },
    { match: "/api/v1/databases/1/sync-runs", respond: runsPage(runs) },
  ];
}

function renderPage(state?: unknown) {
  return renderWithProviders(
    <Routes>
      <Route path="/databases/:id" element={<DatabasePage />} />
    </Routes>,
    { route: { pathname: "/databases/1", state } as never },
  );
}

function signIn(admin: boolean) {
  localStorage.setItem(TOKEN_KEY, "fake-token");
  localStorage.setItem(ROLES_KEY, JSON.stringify(admin ? ["ADMIN"] : []));
}

describe("Database page", () => {
  beforeEach(() => signIn(true));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows the header, the description, the connection without a password, and the history", async () => {
    vi.stubGlobal("fetch", mockFetch(routes()));
    renderPage();

    expect(await screen.findByRole("heading", { name: "billing", level: 2 })).toBeInTheDocument();
    expect(screen.getByText("PostgreSQL")).toBeInTheDocument();
    expect(await screen.findByText("Invoices and payments.")).toBeInTheDocument();
    expect(screen.getByText("GDPR")).toBeInTheDocument();
    expect(screen.getByText("db.internal")).toBeInTheDocument();
    expect(screen.getByText("hypatia_ro")).toBeInTheDocument();
    expect(screen.getByText("Stored")).toBeInTheDocument();
    expect(screen.getByText("Encrypted, certificate and host name checked")).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Open in explorer" })).toHaveAttribute("href", "/explorer");
    expect(screen.getByRole("link", { name: "Description and classifications" })).toHaveAttribute("href", "/assets/100");
    const history = await screen.findByRole("table", { name: "Import history" });
    expect(within(history).getByText("Connection")).toBeInTheDocument();
    expect(within(history).getByText("Succeeded")).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: "Rows per page" })).toHaveValue("10 / page");
  });

  test("shows when the next import runs and which imports were scheduled", async () => {
    const stored = database();
    const schedule = { everyHours: 24, mail: true, setByName: "Bob", nextAt: Date.UTC(2026, 11, 17, 9), timeZone: "UTC" };
    const db = { ...stored, connection: { ...stored.connection!, schedule } };
    vi.stubGlobal("fetch", mockFetch(routes([], db, [syncRun({ scheduled: true })])));
    renderPage();
    expect(await screen.findByText(/^Every day, next on .*2026.*, scheduled by Bob$/)).toBeInTheDocument();
    expect(await screen.findByText("Alice Admin (scheduled)")).toBeInTheDocument();
  });

  test("a regular user sees the page without actions or connection details", async () => {
    signIn(false);
    vi.stubGlobal("fetch", mockFetch(routes([], database({ connection: null }))));
    renderPage();
    await screen.findByRole("heading", { name: "billing" });
    expect(screen.getByText(/Only administrators see its details/)).toBeInTheDocument();
    for (const name of ["Edit", "Test connection", "Preview changes", "Import now", "Import a schema document"]) {
      expect(screen.queryByRole("button", { name })).not.toBeInTheDocument();
    }
    expect(screen.getByRole("table", { name: "Import history" })).toBeInTheDocument();
  });

  test("a database without a connection offers only the document import", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([], database({ hasConnection: false, connection: null }))));
    renderPage();
    await screen.findByRole("heading", { name: "billing" });
    expect(screen.getByRole("button", { name: "Import a schema document" })).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Import now" })).not.toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Test connection" })).not.toBeInTheDocument();
    expect(screen.getByText(/No connection/)).toBeInTheDocument();
  });

  test("test connection reports the version and schemas, or the problem in plain words", async () => {
    let ok = true;
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          {
            method: "POST",
            match: "/api/v1/databases/1/connection-test",
            respond: () =>
              jsonResponse(
                200,
                ok
                  ? { ok: true, problem: null, serverVersion: "PostgreSQL 16.2", schemas: ["public", "sales"] }
                  : { ok: false, problem: "AUTHENTICATION_FAILED", serverVersion: null, schemas: [] },
              ),
          },
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("Connected")).toBeInTheDocument();
    expect(screen.getByText("Server version: PostgreSQL 16.2")).toBeInTheDocument();
    expect(screen.getByText("2 schemas can be imported: public, sales")).toBeInTheDocument();

    ok = false;
    await user.click(screen.getByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("The connection failed")).toBeInTheDocument();
    expect(screen.getByText("The server refused the user name or password.")).toBeInTheDocument();
  });

  test("a connection test whose server wanted the password itself says that nothing was sent", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          {
            method: "POST",
            match: "/api/v1/databases/1/connection-test",
            respond: () => jsonResponse(200, { ok: false, problem: "PASSWORD_WITHHELD", serverVersion: null, schemas: [] }),
          },
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("The connection failed")).toBeInTheDocument();
    expect(screen.getByText(/^Hypatia did not send the password\. The server asked for the password itself/)).toBeInTheDocument();
    expect(screen.getByText(/another server in its place/)).toBeInTheDocument();
  });

  test.each([
    ["CERTIFICATE_NOT_TRUSTED", /^Nobody that this connection trusts vouches for the server's certificate\./],
    ["CERTIFICATE_OTHER_HOST", /^The server's certificate is for another name\./],
    ["CERTIFICATE_EXPIRED", /^A certificate has expired or is not valid yet/],
  ])("a connection test whose certificate was refused as %s says what is wrong with it", async (problem, text) => {
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          {
            method: "POST",
            match: "/api/v1/databases/1/connection-test",
            respond: () => jsonResponse(200, { ok: false, problem, serverVersion: null, schemas: [] }),
          },
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("The connection failed")).toBeInTheDocument();
    expect(screen.getByText(text)).toBeInTheDocument();
    expect(screen.queryByText("The encrypted connection could not be set up. Check the TLS setting and the server's certificate.")).toBeNull();
  });

  test("a password that may go to a server that was not verified is badged, one that may not is not", async () => {
    const stored = database();
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([], { ...stored, connection: { ...stored.connection!, tls: "REQUIRED", passwordToUnverifiedServer: true } })),
    );
    const { unmount } = renderPage();
    expect(await screen.findByText("Password sent without verifying the server")).toBeInTheDocument();
    unmount();
    vi.stubGlobal("fetch", mockFetch(routes()));
    renderPage();
    await screen.findByText("Stored");
    expect(screen.queryByText("Password sent without verifying the server")).not.toBeInTheDocument();
  });

  describe("the certificates a connection trusts", () => {
    const DAY = 24 * 60 * 60 * 1000;
    const withCertificates = (certificates: ReturnType<typeof trustedCertificate>[], tls: "VERIFIED" | "REQUIRED" | "DISABLED" = "VERIFIED") => {
      const stored = database();
      return { ...stored, connection: { ...stored.connection!, tls, trustedCertificates: certificates } };
    };
    const certificateList = () => screen.findByRole("list", { name: "Trusted certificates" });
    const shown = (epoch: number) => formatDateTime(epoch, "en");

    test("each one is listed with whom it names, what it is, until when it is valid and its fingerprint", async () => {
      const ca = trustedCertificate("root", {
        subject: "CN=Internal Root CA,O=Example",
        authority: true,
        selfSigned: true,
        names: [],
        sha256: "0123456789abcdef".repeat(4),
        notAfter: Date.now() + 3 * 365 * DAY,
      });
      const server = trustedCertificate("server", {
        subject: "CN=db.internal",
        names: ["db.internal", "db-replica.internal"],
        sha256: "fedcba9876543210".repeat(4),
        notAfter: Date.now() + 200 * DAY,
      });
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([ca, server]))));
      renderPage();
      const items = within(await certificateList()).getAllByRole("listitem");
      expect(items).toHaveLength(2);
      expect(items[0]).toHaveTextContent("CN=Internal Root CA,O=Example");
      expect(within(items[0]).getByText("authority")).toBeInTheDocument();
      expect(items[0]).toHaveTextContent(`valid until ${shown(ca.notAfter)}`);
      expect(items[0]).toHaveTextContent(`SHA-256 fingerprint: ${"0123456789abcdef".repeat(4)}`);
      expect(items[0]).not.toHaveTextContent("Names:");
      expect(items[1]).toHaveTextContent("CN=db.internal");
      expect(within(items[1]).queryByText("authority")).not.toBeInTheDocument();
      expect(items[1]).toHaveTextContent("Names: db.internal, db-replica.internal");
      expect(items[1]).toHaveTextContent(`SHA-256 fingerprint: ${"fedcba9876543210".repeat(4)}`);
      expect(screen.getByText("Trusted certificates")).toBeInTheDocument();
    });

    test("one that ran out says so in words, in red, and is not shown as valid", async () => {
      const gone = trustedCertificate("gone", { notAfter: Date.now() - 3 * DAY });
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([gone]))));
      renderPage();
      const item = within(await certificateList()).getByRole("listitem");
      expect(item).toHaveTextContent(`expired on ${shown(gone.notAfter)}`);
      expect(item).not.toHaveTextContent("valid until");
      expect(within(item).getByText(/^expired on/)).toHaveAttribute("data-expiry", "expired");
    });

    test("one that is not valid yet says from when", async () => {
      const early = trustedCertificate("early", { notBefore: Date.now() + 10 * DAY, notAfter: Date.now() + 400 * DAY });
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([early]))));
      renderPage();
      const item = within(await certificateList()).getByRole("listitem");
      expect(item).toHaveTextContent(`not valid before ${shown(early.notBefore)}`);
      expect(within(item).getByText(/^not valid before/)).toHaveAttribute("data-expiry", "expired");
    });

    test("one that runs out within thirty days is marked, in words and not in colour alone, and one that does not is not", async () => {
      const soon = trustedCertificate("soon", { notAfter: Date.now() + 29 * DAY });
      const later = trustedCertificate("later", { notAfter: Date.now() + 31 * DAY });
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([soon, later]))));
      renderPage();
      const [first, second] = within(await certificateList()).getAllByRole("listitem");
      expect(first).toHaveTextContent(`valid until ${shown(soon.notAfter)}, expires soon`);
      expect(within(first).getByText(/valid until/)).toHaveAttribute("data-expiry", "soon");
      expect(second).toHaveTextContent(`valid until ${shown(later.notAfter)}`);
      expect(second).not.toHaveTextContent("expires soon");
      expect(within(second).getByText(/valid until/)).toHaveAttribute("data-expiry", "valid");
    });

    test("a connection with none says that the installation's own decide", async () => {
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([]))));
      renderPage();
      expect(await screen.findByText("None. The certificates this installation trusts by default decide.")).toBeInTheDocument();
      expect(screen.queryByRole("list", { name: "Trusted certificates" })).not.toBeInTheDocument();
    });

    test.each(["REQUIRED", "DISABLED"] as const)("there is no row where the certificate is not checked (%s)", async (tls) => {
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([], tls))));
      renderPage();
      await screen.findByText("db.internal");
      expect(screen.queryByText("Trusted certificates")).not.toBeInTheDocument();
      expect(screen.queryByText(/this installation trusts by default/)).not.toBeInTheDocument();
    });

    test("a regular user sees nothing of them, even if a connection came with them", async () => {
      signIn(false);
      vi.stubGlobal("fetch", mockFetch(routes([], withCertificates([trustedCertificate("secret-subject")]))));
      renderPage();
      await screen.findByRole("heading", { name: "billing" });
      expect(screen.getByText(/Only administrators see its details/)).toBeInTheDocument();
      expect(screen.queryByText("Trusted certificates")).not.toBeInTheDocument();
      expect(screen.queryByText(/secret-subject/)).not.toBeInTheDocument();
    });

    test("a test that fails on an expired certificate and the page say the same thing: the dates are there to be read", async () => {
      const gone = trustedCertificate("gone", { notAfter: Date.now() - DAY });
      vi.stubGlobal(
        "fetch",
        mockFetch(
          routes(
            [
              {
                method: "POST",
                match: "/api/v1/databases/1/connection-test",
                respond: () => jsonResponse(200, { ok: false, problem: "CERTIFICATE_EXPIRED", serverVersion: null, schemas: [] }),
              },
            ],
            withCertificates([gone]),
          ),
        ),
      );
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Test connection" }));
      expect(await screen.findByText(/The certificates added to the connection are listed on its page with their dates/)).toBeInTheDocument();
      expect(within(await certificateList()).getByRole("listitem")).toHaveTextContent("expired on");
    });
  });

  test("a connection test on a database that lost its connection says so", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([{ method: "POST", match: "/api/v1/databases/1/connection-test", respond: { status: 409, body: { status: 409 } } }]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("This database has no connection.")).toBeInTheDocument();
  });

  test("preview changes sends preview=true and opens the run with its changes", async () => {
    let body: unknown = null;
    const detail = syncRunDetail(
      { id: 12, preview: true },
      [
        { action: "ADDED", kind: "TABLE", path: "billing.public.invoices", details: { tables: "1", columns: "8" } },
        { action: "RENAMED", kind: "COLUMN", path: "billing.public.orders.total", details: { "name.from": "total", "name.to": "amount" } },
        {
          action: "CHANGED",
          kind: "COLUMN",
          path: "billing.public.orders.amount",
          details: { changed: "dataType,comment", "dataType.from": "integer", "dataType.to": "bigint" },
        },
      ],
      2500,
    );
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          {
            method: "POST",
            match: "/api/v1/databases/1/sync-runs",
            respond: (_url, init) => {
              body = JSON.parse(String(init?.body));
              return jsonResponse(202, detail.run);
            },
          },
          { match: "/api/v1/databases/1/sync-runs/12", respond: { status: 200, body: detail } },
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Preview changes" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(body).toEqual({ preview: true });
    expect(await within(drawer).findByText("billing.public.invoices")).toBeInTheDocument();
    expect(within(drawer).getByText("A preview: nothing was changed.")).toBeInTheDocument();
    expect(within(drawer).getByText("Tables: 1 · Columns: 8")).toBeInTheDocument();
    expect(within(drawer).getByText("total")).toBeInTheDocument();
    expect(within(drawer).getByText("amount", { selector: "code" })).toBeInTheDocument();
    expect(within(drawer).getByText("integer")).toBeInTheDocument();
    expect(within(drawer).getByText("bigint")).toBeInTheDocument();
    expect(within(drawer).getByText(/changed \(too long to show\)/)).toBeInTheDocument();
    expect(within(drawer).getByText("Showing the first 3 of 2,500 changes.")).toBeInTheDocument();
  });

  test("a started import is polled until it ends, then polling stops", async () => {
    let reads = 0;
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes([
          {
            method: "POST",
            match: "/api/v1/databases/1/sync-runs",
            respond: { status: 202, body: syncRun({ id: 20, status: "RUNNING", finishedAt: null }) },
          },
          {
            match: "/api/v1/databases/1/sync-runs/20",
            respond: () => {
              reads += 1;
              return jsonResponse(
                200,
                reads < 2
                  ? syncRunDetail({ id: 20, status: "RUNNING", finishedAt: null })
                  : syncRunDetail({ id: 20 }),
              );
            },
          },
        ]),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Import now" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText(/The import is running/)).toBeInTheDocument();
    // While it runs the drawer claims nothing about the schema.
    expect(within(drawer).queryByText("Nothing changed.")).not.toBeInTheDocument();
    expect(within(drawer).queryByText("Summary")).not.toBeInTheDocument();
    expect(await within(drawer).findByText("Nothing changed.", {}, { timeout: 5000 })).toBeInTheDocument();
    // The end refreshes the catalog views once; after that the run is not read again.
    await new Promise((resolve) => setTimeout(resolve, 300));
    const settled = reads;
    await new Promise((resolve) => setTimeout(resolve, 1800));
    expect(reads).toBe(settled);
  }, 12000);

  test("in the history why an import failed is no tab stop of its row (its Open button writes it out), and nor is it in the drawer", async () => {
    const failed = syncRunDetail({ id: 7, status: "FAILED", problem: "PERMISSION_DENIED", problemDetail: null });
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: failed } }], database(), [failed.run])),
    );
    const user = userEvent.setup();
    renderPage();
    const history = await screen.findByRole("table", { name: "Import history" });
    const reason = "The account is not allowed to read the system catalog.";
    const inHistory = within(history).getByText("Failed").closest<HTMLElement>(".mantine-Badge-root")!;
    expect(inHistory).not.toHaveAttribute("tabindex");
    expect(within(history).getByText(`(${reason})`)).toBeInTheDocument();
    const open = within(history).getByRole("button", { name: "Details of import 7" });
    const visited = new Set<Element | null>();
    for (let stop = 0; stop < 40 && !visited.has(open); stop += 1) {
      await user.tab();
      visited.add(document.activeElement);
    }
    expect(visited).toContain(open);
    expect(visited).not.toContain(inHistory);

    await user.click(within(history).getByRole("button", { name: "Details of import 7" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    await within(drawer).findByText("The import failed");
    const inDrawer = within(drawer).getByText("Failed").closest<HTMLElement>(".mantine-Badge-root")!;
    expect(inDrawer).not.toHaveAttribute("tabindex");
    expect(inDrawer).not.toHaveAccessibleDescription();
  });

  test("a failed run names its problem and detail", async () => {
    const failed = syncRunDetail({ id: 7, status: "FAILED", problem: "PERMISSION_DENIED", problemDetail: "pg_catalog is not readable" });
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: failed } }], database(), [failed.run])),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Details of import 7" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText("The import failed")).toBeInTheDocument();
    expect(within(drawer).getByText("The account is not allowed to read the system catalog.")).toBeInTheDocument();
    expect(within(drawer).getByText("pg_catalog is not readable")).toBeInTheDocument();
    // A failed run says nothing about the schema: no table of zeros, no "Nothing changed".
    expect(within(drawer).queryByText("Summary")).not.toBeInTheDocument();
    expect(within(drawer).queryByRole("table")).not.toBeInTheDocument();
    expect(within(drawer).queryByText("Changes")).not.toBeInTheDocument();
    expect(within(drawer).queryByText("Nothing changed.")).not.toBeInTheDocument();
    expect(within(drawer).queryByText(/Foreign keys and view dependencies/)).not.toBeInTheDocument();
  });

  test("a change that lists keys added and removed, a restored table, and an unknown field read in words", async () => {
    const detail = syncRunDetail({ id: 7, startedByAgent: true, preview: false }, [
      {
        action: "CHANGED",
        kind: "TABLE",
        path: "billing.public.orders",
        details: { changed: "keys,mystery", "keys.added": "a_pkey", "keys.removed": "b_uq", "mystery.from": "1", "mystery.to": "2" },
      },
      { action: "RESTORED", kind: "SCHEMA", path: "billing.public", details: { tables: "1234" } },
      { action: "REMOVED", kind: "COLUMN", path: "billing.public.orders.old", details: {} },
      { action: "ADDED", kind: "SCHEMA", path: "billing.extra", details: { tables: "x1" } },
    ]);
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: detail } }], database(), [detail.run])),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Details of import 7" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText("added a_pkey")).toBeInTheDocument();
    expect(within(drawer).getByText("removed b_uq")).toBeInTheDocument();
    expect(within(drawer).getByText("mystery")).toBeInTheDocument();
    expect(within(drawer).getByText("Tables: 1,234")).toBeInTheDocument();
    expect(within(drawer).getByText("Tables: x1")).toBeInTheDocument();
    expect(within(drawer).getByText(/Started by the agent/)).toBeInTheDocument();
  });

  test("a failed import without a stated problem says it failed, and a drawer that cannot load says so", async () => {
    const failed = syncRunDetail({ id: 8, status: "FAILED", problem: null, problemDetail: null });
    vi.stubGlobal(
      "fetch",
      mockFetch(
        routes(
          [
            { match: "/api/v1/databases/1/sync-runs/8", respond: { status: 200, body: failed } },
            { match: "/api/v1/databases/1/sync-runs/9", respond: { status: 500, body: { status: 500 } } },
          ],
          database(),
          [failed.run, syncRun({ id: 9 })],
        ),
      ),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Details of import 8" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText("The import failed")).toBeInTheDocument();
    expect(within(drawer).getByText("The import failed.")).toBeInTheDocument();
    expect(within(drawer).queryByText("Nothing changed.")).not.toBeInTheDocument();
    await user.click(within(drawer).getByRole("button", { name: "Close" }));
    await user.click(screen.getByRole("button", { name: "Details of import 9" }));
    expect(await screen.findByText("Failed to load the import")).toBeInTheDocument();
  });

  test("a database that does not exist reads as a load failure", async () => {
    vi.stubGlobal(
      "fetch",
      mockFetch([
        { match: "/api/v1/databases/1", respond: { status: 404, body: { status: 404 } } },
        { match: "/api/v1/databases/1/sync-runs", respond: runsPage([]) },
      ]),
    );
    renderPage();
    expect(await screen.findByText("Failed to load the database")).toBeInTheDocument();
    expect(screen.getByText("Load failed (404)")).toBeInTheDocument();
  });

  test("the description is rendered as markdown, like on the asset page", async () => {
    const markdown = { ...ASSET, asset: { ...ASSET.asset, description: "Invoices and **payments**." } };
    vi.stubGlobal("fetch", mockFetch(routes([{ match: "/api/v1/assets/100", respond: { status: 200, body: markdown } }])));
    renderPage();
    expect(await screen.findByText("payments", { selector: "strong" })).toBeInTheDocument();
  });

  test("counts and the run summary read with the language's grouping", async () => {
    const big = database({ counts: { schemas: 2, tables: 14000, columns: 1200345 } });
    const run = syncRunDetail({ id: 7 }, [], 0);
    run.run.summary.added.columns = 12345;
    run.run.summary.linksAdded = 4321;
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: run } }], big, [run.run])),
    );
    const user = userEvent.setup();
    renderPage();
    expect(await screen.findByText("Schemas: 2 · Tables: 14,000 · Columns: 1,200,345")).toBeInTheDocument();
    await user.click(await screen.findByRole("button", { name: "Details of import 7" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText("12,345")).toBeInTheDocument();
    expect(within(drawer).getByText("Foreign keys and view dependencies: 4,321 added, 0 removed.")).toBeInTheDocument();
  });

  test("the changes of a run name foreign keys, view sources and a move between schemas", async () => {
    const detail = syncRunDetail({ id: 7 }, [
      {
        action: "CHANGED",
        kind: "TABLE",
        path: "billing.public.orders",
        details: { changed: "references,derivedFrom", "references.added": "orders_customer_fk", "derivedFrom.removed": "public.old_orders" },
      },
      { action: "RENAMED", kind: "TABLE", path: "billing.archive.invoices", details: { "name.from": "public.bills", "name.to": "archive.invoices" } },
    ]);
    vi.stubGlobal(
      "fetch",
      mockFetch(routes([{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: detail } }], database(), [detail.run])),
    );
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Details of import 7" }));
    const drawer = await screen.findByRole("dialog", { name: "Import" });
    expect(await within(drawer).findByText("Foreign keys")).toBeInTheDocument();
    expect(within(drawer).getByText("added orders_customer_fk")).toBeInTheDocument();
    expect(within(drawer).getByText("Reads from")).toBeInTheDocument();
    expect(within(drawer).getByText("removed public.old_orders")).toBeInTheDocument();
    expect(within(drawer).getByText("public.bills", { selector: "code" })).toBeInTheDocument();
    expect(within(drawer).getByText("archive.invoices", { selector: "code" })).toBeInTheDocument();
  });

  describe("an import that ends refreshes the catalog views", () => {
    const refreshes = (spy: { mock: { calls: unknown[][] } }, key: string) =>
      spy.mock.calls.filter(([filters]) => (filters as { queryKey?: unknown[] })?.queryKey?.[0] === key).length;

    test("when the polled history sees a run turn from running to finished, with no drawer open, once", async () => {
      let reads = 0;
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      const spy = vi.spyOn(queryClient, "invalidateQueries");
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/databases/1", respond: { status: 200, body: database() } },
          { match: "/api/v1/assets/100", respond: { status: 200, body: ASSET } },
          {
            match: "/api/v1/databases/1/sync-runs",
            respond: () => {
              reads += 1;
              const run = reads < 2 ? syncRun({ id: 30, status: "RUNNING", finishedAt: null }) : syncRun({ id: 30 });
              return jsonResponse(200, { items: [run], page: 1, pageSize: 10, total: 1 });
            },
          },
        ]),
      );
      renderWithProviders(
        <Routes>
          <Route path="/databases/:id" element={<DatabasePage />} />
        </Routes>,
        { route: "/databases/1", queryClient },
      );
      await waitFor(() => expect(refreshes(spy, "assets")).toBe(1), { timeout: 5000 });
      for (const key of ["databases", "graph", "overview"]) expect(refreshes(spy, key)).toBe(1);
      expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
      // Polling has stopped with the run (the refresh itself read the history once more), and nothing refreshes again.
      await new Promise((resolve) => setTimeout(resolve, 300));
      const settled = reads;
      await new Promise((resolve) => setTimeout(resolve, 1800));
      expect(reads).toBe(settled);
      expect(refreshes(spy, "assets")).toBe(1);
    }, 12000);

    test("the run this person started refreshes once, however many places see it end", async () => {
      let reads = 0;
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      const spy = vi.spyOn(queryClient, "invalidateQueries");
      const ended = () => reads >= 2;
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: "/api/v1/databases/1", respond: { status: 200, body: database() } },
          { match: "/api/v1/assets/100", respond: { status: 200, body: ASSET } },
          {
            method: "POST",
            match: "/api/v1/databases/1/sync-runs",
            respond: { status: 202, body: syncRun({ id: 31, status: "RUNNING", finishedAt: null }) },
          },
          {
            match: "/api/v1/databases/1/sync-runs/31",
            respond: () => {
              reads += 1;
              return jsonResponse(200, ended() ? syncRunDetail({ id: 31 }) : syncRunDetail({ id: 31, status: "RUNNING", finishedAt: null }));
            },
          },
          {
            match: "/api/v1/databases/1/sync-runs",
            respond: () =>
              jsonResponse(200, {
                items: [ended() ? syncRun({ id: 31 }) : syncRun({ id: 31, status: "RUNNING", finishedAt: null })],
                page: 1,
                pageSize: 10,
                total: 1,
              }),
          },
        ]),
      );
      const user = userEvent.setup();
      renderWithProviders(
        <Routes>
          <Route path="/databases/:id" element={<DatabasePage />} />
        </Routes>,
        { route: "/databases/1", queryClient },
      );
      await user.click(await screen.findByRole("button", { name: "Import now" }));
      await waitFor(() => expect(refreshes(spy, "assets")).toBeGreaterThan(0), { timeout: 5000 });
      await new Promise((resolve) => setTimeout(resolve, 2000));
      expect(refreshes(spy, "assets")).toBe(1);
    }, 12000);
  });

  describe("what is stored with a connection and can no longer be read", () => {
    const PASSWORD_TYPE = "urn:hypatia:connection-password-unreadable";
    const CERTIFICATES_TYPE = "urn:hypatia:trusted-certificates-unreadable";
    const unreadable = (flags: { passwordUnreadable?: boolean; trustedCertificatesUnreadable?: boolean }) => {
      const stored = database();
      return { ...stored, connection: { ...stored.connection!, ...flags } };
    };
    const refusing = (path: string, body: Record<string, unknown>): MockRoute => ({
      method: "POST",
      match: path,
      respond: { status: 409, body: { title: "Conflict", status: 409, ...body } },
    });

    test("a password that cannot be opened is a red badge in the place of 'Stored', and nothing else says the password is fine", async () => {
      vi.stubGlobal("fetch", mockFetch(routes([], unreadable({ passwordUnreadable: true }))));
      renderPage();
      const badge = await screen.findByText("Has to be entered again");
      expect(badge.closest("[data-unreadable]")).toHaveAttribute("data-unreadable", "password");
      expect(screen.queryByText("Stored")).not.toBeInTheDocument();
    });

    test("a password that opens is just stored, and a database with no flag shows no warning", async () => {
      vi.stubGlobal("fetch", mockFetch(routes()));
      renderPage();
      await screen.findByText("Stored");
      expect(screen.queryByText("Has to be entered again")).not.toBeInTheDocument();
      expect(screen.queryByText(/Cannot be read/)).not.toBeInTheDocument();
    });

    test.each([
      ["a connection test", "Test connection", "/api/v1/databases/1/connection-test"],
      ["an import", "Import now", "/api/v1/databases/1/sync-runs"],
    ])("%s refused for the password says so, by the type of the refusal and not by its words", async (_what, button, path) => {
      vi.stubGlobal("fetch", mockFetch(routes([refusing(path, { type: PASSWORD_TYPE, detail: "any words at all" })], unreadable({ passwordUnreadable: true }))));
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: button }));
      expect(await screen.findByText(/Hypatia can no longer read the stored password of this connection/)).toBeInTheDocument();
      expect(screen.queryByText(/has no connection/)).not.toBeInTheDocument();
    });

    test.each([
      ["a connection test", "Test connection", "/api/v1/databases/1/connection-test"],
      ["an import", "Import now", "/api/v1/databases/1/sync-runs"],
    ])("%s refused for the certificates says so, by the type", async (_what, button, path) => {
      vi.stubGlobal("fetch", mockFetch(routes([refusing(path, { type: CERTIFICATES_TYPE })], unreadable({ trustedCertificatesUnreadable: true }))));
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: button }));
      expect(await screen.findByText(/Hypatia can no longer read the certificates stored with this connection, so it does not know whom to trust/)).toBeInTheDocument();
    });

    test("a refusal that has the words of the password in them but not its type is not taken for it", async () => {
      const words = "The stored password can no longer be read: enter it again";
      vi.stubGlobal("fetch", mockFetch(routes([refusing("/api/v1/databases/1/connection-test", { detail: words })])));
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Test connection" }));
      expect(await screen.findByText("This database has no connection.")).toBeInTheDocument();
      expect(screen.queryByText(/Hypatia can no longer read/)).not.toBeInTheDocument();
    });

    test("an import that ended as PASSWORD_UNREADABLE says it in plain words, with no detail of the server", async () => {
      const failed = syncRunDetail({ id: 7, status: "FAILED", problem: "PASSWORD_UNREADABLE", problemDetail: null });
      vi.stubGlobal(
        "fetch",
        mockFetch(
          routes(
            [{ match: "/api/v1/databases/1/sync-runs/7", respond: { status: 200, body: failed } }],
            unreadable({ passwordUnreadable: true }),
            [failed.run],
          ),
        ),
      );
      const user = userEvent.setup();
      renderPage();
      await user.click(await screen.findByRole("button", { name: "Details of import 7" }));
      const drawer = await screen.findByRole("dialog", { name: "Import" });
      expect(await within(drawer).findByText(/Hypatia can no longer read the stored password: it was stored for another server/)).toBeInTheDocument();
    });

    test("certificates that cannot be read are not an empty list that the installation's own decide: the page says that nothing is trusted", async () => {
      vi.stubGlobal("fetch", mockFetch(routes([], unreadable({ trustedCertificatesUnreadable: true }))));
      renderPage();
      const note = await screen.findByText(/Cannot be read\. This connection was meant to trust certificates of its own/);
      expect(note).toHaveAttribute("data-unreadable", "certificates");
      expect(screen.queryByText(/this installation trusts by default decide/)).not.toBeInTheDocument();
      expect(screen.getByText("Stored"), "the password is another thing").toBeInTheDocument();
    });

    test("the flags of a regular user's view do not exist: they see no connection at all", async () => {
      signIn(false);
      vi.stubGlobal("fetch", mockFetch(routes([], { ...database(), connection: null })));
      renderPage();
      await screen.findByRole("heading", { name: "billing" });
      expect(screen.queryByText("Has to be entered again")).not.toBeInTheDocument();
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
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
    await waitFor(() => expect(edit).toHaveFocus());
  });

  test("an empty history says so", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([], database({ lastSync: null }), [])));
    renderPage();
    await waitFor(() => expect(screen.getByText("No imports yet")).toBeInTheDocument());
  });
});
