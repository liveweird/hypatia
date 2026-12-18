import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, within } from "@testing-library/react";
import { database, trustedCertificate } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderPage, routes, signIn } from "../test/databasePageHarness";

const DAY = 24 * 60 * 60 * 1000;
// What a test showed: the server's own certificate (self-signed would hide the issuer), and the authority above it.
const LEAF = trustedCertificate("LEAF", { subject: "CN=db.internal", sha256: "1a".repeat(32), names: ["db.internal", "db-replica.internal"] });
const ROOT = trustedCertificate("ROOT", { subject: "CN=Internal Root CA", issuer: "CN=Internal Root CA", sha256: "2b".repeat(32), authority: true, selfSigned: true, names: [] });

function testReturns(body: object) {
  return { method: "POST", match: "/api/v1/databases/1/connection-test", respond: () => jsonResponse(200, body) };
}

describe("The certificate a server presented, in the connection test", () => {
  beforeEach(() => signIn(true));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  const refused = { ok: false, problem: "CERTIFICATE_NOT_TRUSTED", serverVersion: null, schemas: [], serverCertificates: [LEAF, ROOT], serverCertificatesLeftOut: false };

  test("a refused chain is listed with what to compare, the server's own certificate first", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(refused)])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    const list = await screen.findByRole("list", { name: "The certificate the server presented" });
    const items = within(list).getAllByRole("listitem");
    expect(items).toHaveLength(2);
    expect(within(items[0]).getByText("CN=db.internal")).toBeInTheDocument();
    expect(within(items[0]).getByText("Issued by CN=Internal Root CA")).toBeInTheDocument();
    expect(within(items[0]).getByText("Names: db.internal, db-replica.internal")).toBeInTheDocument();
    expect(within(items[0]).getByText(`SHA-256 fingerprint: ${"1a".repeat(32)}`)).toBeInTheDocument();
    expect(within(items[0]).getByText(/^valid until /)).toBeInTheDocument();
    expect(within(items[1]).getByText("self-signed")).toBeInTheDocument();
    expect(within(items[1]).getByText("authority")).toBeInTheDocument();
    expect(screen.getByText(/Compare the fingerprint with the one the server's administrator gives you/)).toBeInTheDocument();
  });

  test("a certificate that is about to run out, or has, says so in words", async () => {
    const soon = trustedCertificate("SOON", { subject: "CN=soon", sha256: "3c".repeat(32), notAfter: Date.now() + 5 * DAY });
    const gone = trustedCertificate("GONE", { subject: "CN=gone", sha256: "4d".repeat(32), notAfter: Date.now() - DAY });
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...refused, problem: "CERTIFICATE_EXPIRED", serverCertificates: [soon, gone] })])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    const list = await screen.findByRole("list", { name: "The certificate the server presented" });
    expect(within(list).getByText(/, expires soon$/)).toHaveAttribute("data-expiry", "soon");
    expect(within(list).getByText(/^expired on /)).toHaveAttribute("data-expiry", "expired");
  });

  test("a test that succeeded lists it too, and a connection without TLS lists nothing", async () => {
    const ok = { ok: true, problem: null, serverVersion: "PostgreSQL 16.2", schemas: ["public"], serverCertificates: [LEAF], serverCertificatesLeftOut: false };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(ok)])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText("Connected")).toBeInTheDocument();
    expect(screen.getByRole("list", { name: "The certificate the server presented" })).toBeInTheDocument();
    vi.unstubAllGlobals();
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...ok, serverCertificates: [] })])));
    await user.click(screen.getByRole("button", { name: "Test connection" }));
    await screen.findByText("Server version: PostgreSQL 16.2");
    expect(screen.queryByRole("list", { name: "The certificate the server presented" })).not.toBeInTheDocument();
  });

  test("Trust this certificate opens the form with it added to the trusted ones, and asks for the password again", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(refused)])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    await user.click(await screen.findByRole("button", { name: "Trust this certificate: CN=db.internal" }));
    const dialog = await screen.findByRole("dialog", { name: "Edit database" });
    const field = within(dialog).getByRole("textbox", { name: /^Trusted certificates/ });
    expect(field).toHaveValue(LEAF.pem.trim());
    expect(within(dialog).getByText(/Enter the password again/)).toBeInTheDocument();
  });

  test("a certificate is added after the ones the connection trusts, once, and the form is for a checked certificate", async () => {
    const stored = database();
    const trusting = { ...stored, connection: { ...stored.connection!, trustedCertificates: [ROOT] } };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(refused)], trusting)));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    // The authority is trusted already: no button for it.
    expect(await screen.findByText("This connection trusts it already.")).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: "Trust this certificate: CN=Internal Root CA" })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Trust this certificate: CN=db.internal" }));
    const dialog = await screen.findByRole("dialog", { name: "Edit database" });
    expect(within(dialog).getByRole("textbox", { name: /^Trusted certificates/ })).toHaveValue(`${ROOT.pem.trim()}\n${LEAF.pem.trim()}`);
  });

  test("Edit, afterwards, starts from what is stored and not from the certificate that was chosen", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(refused)])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    await user.click(await screen.findByRole("button", { name: "Trust this certificate: CN=db.internal" }));
    const dialog = await screen.findByRole("dialog", { name: "Edit database" });
    await user.click(within(dialog).getByRole("button", { name: "Close" }));
    await user.click(screen.getByRole("button", { name: "Edit" }));
    const again = await screen.findByRole("dialog", { name: "Edit database" });
    expect(within(again).getByRole("textbox", { name: /^Trusted certificates/ })).toHaveValue("");
  });

  test("a certificate pinned after a success through what the installation trusts by default would break at renewal: no button, and why", async () => {
    const stored = database();
    const checking = { ...stored, connection: { ...stored.connection!, tls: "VERIFIED" as const, trustedCertificates: [] } };
    const ok = { ok: true, problem: null, serverVersion: "PostgreSQL 16.2", schemas: ["public"], serverCertificates: [LEAF], serverCertificatesLeftOut: false };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(ok)], checking)));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    const list = await screen.findByRole("list", { name: "The certificate the server presented" });
    expect(within(list).getByText(`SHA-256 fingerprint: ${"1a".repeat(32)}`)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Trust this certificate/ })).not.toBeInTheDocument();
    expect(screen.getByText(/would stop working when it is renewed/)).toBeInTheDocument();
  });

  test("a failed test of a connection that trusts nobody of its own still offers the certificate", async () => {
    const stored = database();
    const checking = { ...stored, connection: { ...stored.connection!, tls: "VERIFIED" as const, trustedCertificates: [] } };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns(refused)], checking)));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByRole("button", { name: "Trust this certificate: CN=db.internal" })).toBeInTheDocument();
  });

  test("a checked connection that fails on its account, after the certificate was accepted, does not invite pinning the certificate", async () => {
    const stored = database();
    const checking = { ...stored, connection: { ...stored.connection!, tls: "VERIFIED" as const, trustedCertificates: [ROOT] } };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...refused, problem: "AUTHENTICATION_FAILED" })], checking)));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    const list = await screen.findByRole("list", { name: "The certificate the server presented" });
    expect(within(list).getByText(`SHA-256 fingerprint: ${"1a".repeat(32)}`)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Trust this certificate/ })).not.toBeInTheDocument();
    expect(screen.getByText(/this server's was accepted: it failed for another reason/)).toBeInTheDocument();
  });

  test("an unchecked connection that fails on its account still offers the certificate, to move to a checked one", async () => {
    const stored = database();
    const unchecked = { ...stored, connection: { ...stored.connection!, tls: "REQUIRED" as const, trustedCertificates: [] } };
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...refused, problem: "AUTHENTICATION_FAILED" })], unchecked)));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByRole("button", { name: "Trust this certificate: CN=db.internal" })).toBeInTheDocument();
  });

  test("what the server presented and is not shown is said, and a server whose own certificate is not shown has nothing to trust", async () => {
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...refused, serverCertificates: [LEAF], serverCertificatesLeftOut: true })])));
    const user = userEvent.setup();
    renderPage();
    await user.click(await screen.findByRole("button", { name: "Test connection" }));
    expect(await screen.findByText(/The server presented more than is shown here/)).toBeInTheDocument();
    vi.unstubAllGlobals();
    vi.stubGlobal("fetch", mockFetch(routes([testReturns({ ...refused, serverCertificates: [], serverCertificatesLeftOut: true })])));
    await user.click(screen.getByRole("button", { name: "Test connection" }));
    expect(await screen.findByText(/The server's own certificate is above 8 KiB or cannot be shown/)).toBeInTheDocument();
    expect(screen.queryByRole("button", { name: /^Trust this certificate/ })).not.toBeInTheDocument();
  });
});
