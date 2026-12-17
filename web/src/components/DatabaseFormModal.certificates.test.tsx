import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import DatabaseFormModal from "./DatabaseFormModal";
import type { Database } from "../api/databases";
import { database, pem, trustedCertificate } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.restoreAllMocks();
  localStorage.clear();
});

function setup(refusal?: { status: number; detail: string }, stored = database()) {
  let body: Record<string, unknown> | null = null;
  const fetchMock = mockFetch([
    {
      method: "PUT",
      match: "/api/v1/databases/1",
      respond: (_url, init) => {
        body = JSON.parse(String(init?.body));
        return refusal ? jsonResponse(refusal.status, refusal) : new Response(null, { status: 204 });
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchMock);
  renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={stored} />);
  return { sent: () => body, requests: () => fetchMock.mock.calls.length };
}

describe("trusted certificates", () => {
  const A = "MIIBcertAAAA1111";
  const B = "MIIBcertBBBB2222";
  const C = "MIIBcertCCCC3333";
  const stored = (tls: "VERIFIED" | "REQUIRED" | "DISABLED", bodies: string[], passwordToUnverifiedServer = false): Database => {
    const base = database();
    return { ...base, connection: { ...base.connection!, tls, passwordToUnverifiedServer, trustedCertificates: bodies.map((body) => trustedCertificate(body)) } };
  };
  const field = () => screen.getByRole("textbox", { name: /^Trusted certificates/ });
  const paste = async (user: ReturnType<typeof userEvent.setup>, text: string) => {
    await user.click(field());
    await user.paste(text);
  };
  const replaceWith = async (user: ReturnType<typeof userEvent.setup>, text: string) => {
    await user.clear(field());
    if (text !== "") await paste(user, text);
  };
  const save = () => screen.getByRole("button", { name: "Save" });
  const connectionOf = (body: Record<string, unknown> | null) => body?.connection as Record<string, unknown>;
  const chooseTls = async (user: ReturnType<typeof userEvent.setup>, option: RegExp) => {
    await user.click(screen.getByRole("combobox", { name: "TLS" }));
    await user.click(await screen.findByRole("option", { name: option }));
  };
  const keyOf = (label: string) => `-----BEGIN ${label}-----\nMIIEvQIBADANBgkqhkiG9w0BAQEFAASC\n-----END ${label}-----\n`;

  test.each(["PRIVATE KEY", "RSA PRIVATE KEY", "EC PRIVATE KEY", "ENCRYPTED PRIVATE KEY"])(
    "a pasted %s is refused at the field, cannot be saved and no request is made",
    async (label) => {
      const { sent, requests } = setup(undefined, stored("VERIFIED", []));
      const user = userEvent.setup();
      await screen.findByLabelText(/^Host/);
      await paste(user, pem(A) + keyOf(label));
      const message = await screen.findByText(/This holds a private key\. Remove it: a private key should never leave its server\. Nothing was sent\./);
      // The error is tied to the field it is about: a screen reader reads it with the field.
      expect(field()).toHaveAttribute("aria-invalid", "true");
      const described = (field().getAttribute("aria-describedby") ?? "").split(" ").map((id) => document.getElementById(id));
      expect(described).toContain(message);
      expect(save()).toBeDisabled();
      await user.click(save());
      // Submitting from another field, with the keyboard, is no way round it either.
      await user.type(screen.getByLabelText(/^Database name/), "{Enter}");
      expect(requests()).toBe(0);
      expect(sent()).toBeNull();
    },
  );

  test("a private key that was removed again leaves nothing of it in what is sent", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await paste(user, keyOf("PRIVATE KEY"));
    expect(save()).toBeDisabled();
    await replaceWith(user, pem(A));
    expect(screen.queryByText(/This holds a private key/)).not.toBeInTheDocument();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(JSON.stringify(sent())).not.toMatch(/PRIVATE|MIIEvQIBADANBgkqhkiG9w0BAQEFAASC/);
    expect(connectionOf(sent()).trustedCertificates).toBe(pem(A).trim());
  });

  test.each([
    ["a path", "/etc/ssl/certs/ca.pem"],
    ["a file URL", "file:///etc/passwd"],
  ])("text without a certificate (%s) is said so and cannot be sent", async (_what, text) => {
    const { requests } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await paste(user, text);
    expect(await screen.findByText("No certificate found. Paste the lines from BEGIN CERTIFICATE to END CERTIFICATE.")).toBeInTheDocument();
    expect(field()).toHaveAttribute("aria-invalid", "true");
    expect(save()).toBeDisabled();
    await user.click(save());
    expect(requests()).toBe(0);
  });

  test("nine different certificates are too many, and nine copies of one are not", async () => {
    const { sent, requests } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    const nine = Array.from({ length: 9 }, (_, i) => pem(`MIIBmany${i}AAAAA`)).join("");
    await paste(user, nine);
    expect(await screen.findByText("At most 8 certificates.")).toBeInTheDocument();
    expect(save()).toBeDisabled();
    expect(requests()).toBe(0);
    await replaceWith(user, pem(A).repeat(9));
    expect(screen.queryByText("At most 8 certificates.")).not.toBeInTheDocument();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
  });

  test("nothing is cut unseen: the field has no native limit, and certificates that come to more than the server takes are told so", async () => {
    const { requests } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    expect(field()).not.toHaveAttribute("maxlength");
    const big = ["A", "B", "C", "D"].map((letter) => pem(letter.repeat(9_000))).join("");
    await paste(user, big);
    // All of it is still there to be edited.
    expect(field()).toHaveValue(big);
    expect(await screen.findByText("The certificates are too long: at most 32,768 characters.")).toBeInTheDocument();
    expect(field()).toHaveAttribute("aria-invalid", "true");
    expect(save()).toBeDisabled();
    expect(requests()).toBe(0);
  });

  test("the limit is on what is sent: a long dump around one certificate is not too long, and none of it is sent", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    const dump = `${"Certificate chain, and a long story\n".repeat(1_500)}Master-Key: 0123456789ABCDEF\n${pem(A)}---\nSSL-Session:\n    Master-Key: FEDCBA9876543210\n`;
    expect(dump.length).toBeGreaterThan(32_768);
    await paste(user, dump);
    expect(screen.queryByText(/too long/)).not.toBeInTheDocument();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).trustedCertificates).toBe(pem(A).trim());
    expect(JSON.stringify(sent())).not.toMatch(/Master-Key|0123456789ABCDEF|FEDCBA9876543210|Certificate chain|SSL-Session/);
  });

  test("what is sent is the blocks only, with lines of 64 characters", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await paste(user, pem("A".repeat(100)) + pem("B".repeat(8)));
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).trustedCertificates).toBe(
      `-----BEGIN CERTIFICATE-----\n${"A".repeat(64)}\n${"A".repeat(36)}\n-----END CERTIFICATE-----\n` +
        `-----BEGIN CERTIFICATE-----\n${"B".repeat(8)}\n-----END CERTIFICATE-----`,
    );
  });

  test.each([
    ["a block of another kind", pem("AAAA", "TRUSTED CERTIFICATE"), /^Only certificates can go here\./],
    ["a block of another kind next to a good one", pem(A) + pem("AAAA", "X509 CERTIFICATE"), /^Only certificates can go here\./],
    ["a certificate that is cut", `${pem(A)}-----BEGIN CERTIFICATE-----\nAAAAAAAAAAAAAAAA\nBBBBBBBB`, /^A certificate here is not complete\./],
    ["a block that is not base64", pem("not base64!"), /^A certificate here could not be read\. Paste it again, whole\.$/],
  ])("%s is said at the field, and is not 'no certificate found'", async (_what, text, message) => {
    const { requests } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await paste(user, text);
    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(screen.queryByText(/No certificate found/)).not.toBeInTheDocument();
    expect(field()).toHaveAttribute("aria-invalid", "true");
    expect(save()).toBeDisabled();
    expect(requests()).toBe(0);
  });

  test("a certificate that is the same without its padding is the same trust", async () => {
    const padded = "MIIBcertAAAAAA==";
    const { sent } = setup(undefined, { ...stored("VERIFIED", []), connection: { ...stored("VERIFIED", []).connection!, trustedCertificates: [trustedCertificate(padded)] } });
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await replaceWith(user, pem("MIIBcertAAAAAA"));
    expect(screen.queryByText(/Enter the password again/)).not.toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).password).toBeUndefined();
    expect(connectionOf(sent()).trustedCertificates).toBe(pem(padded).trim());
  });


  test("is shown with the stored certificates, in a field with a name and a hint that says what it does", async () => {
    setup(undefined, stored("VERIFIED", [A, B]));
    await screen.findByLabelText(/^Host/);
    expect(field()).toHaveValue(`${pem(A).trim()}\n${pem(B).trim()}`);
    const hint = screen.getByText(/Paste the certificate of the server or of the authority that issued it/);
    expect(hint).toHaveTextContent(/accepts only a server that one of them vouches for/);
    expect(hint).toHaveTextContent(/The host name is still checked/);
    expect(hint).toHaveTextContent(/never paste a private key here/);
    expect(field().getAttribute("aria-describedby")).toContain(hint.id);
  });

  test("a form saved without touching the certificates sends the stored ones back, and no password", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", [A, B]));
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).trustedCertificates).toBe(`${pem(A).trim()}\n${pem(B).trim()}`);
    expect(connectionOf(sent()).password).toBeUndefined();
  });

  test("a connection with none sends none", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent())).not.toHaveProperty("trustedCertificates");
  });

  test.each([
    ["added to one", [A], pem(A) + pem(B)],
    ["replaced", [A], pem(B)],
    ["the first one on a connection that trusted the installation's own", [], pem(A)],
    ["one swapped for another among two", [A, B], pem(A) + pem(C)],
  ])("the password is asked for again when a certificate is %s", async (_what, was, now) => {
    const { sent, requests } = setup(undefined, stored("VERIFIED", was));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await replaceWith(user, now);
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    expect(screen.getByLabelText(/^Password/)).toBeRequired();
    expect(save()).toBeDisabled();
    await user.click(save());
    expect(requests()).toBe(0);
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    expect(save()).toBeEnabled();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent())).toMatchObject({ password: "new-secret", trustedCertificates: now.trim() });
  });

  test("the password is asked for again when the last certificate is removed, and the connection then trusts the installation's own", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", [A]));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await replaceWith(user, "");
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    expect(save()).toBeDisabled();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent())).toMatchObject({ password: "new-secret" });
    expect(connectionOf(sent())).not.toHaveProperty("trustedCertificates");
  });

  test("the same certificate typed again with other text around it is the same trust: the password is kept", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", [A]));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await replaceWith(user, pem(A) + pem(B));
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    await replaceWith(user, `Chain from the server:\n\n${pem(A)}`);
    expect(screen.queryByText(/Enter the password again/)).not.toBeInTheDocument();
    expect(screen.getByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).password).toBeUndefined();
  });

  test.each([
    ["one of two is removed", [A, B], pem(A)],
    ["two of three are removed", [A, B, C], pem(C)],
    ["the same ones are given in another order", [A, B], pem(B) + pem(A)],
    ["the same certificate is pasted with other line breaks", [A], pem("MIIBcert\n  AAAA1111"), pem(A)],
  ])("the stored password is kept when %s", async (_what, was, now, sentText = now) => {
    const { sent } = setup(undefined, stored("VERIFIED", was));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await replaceWith(user, now);
    expect(screen.queryByText(/Enter the password again/)).not.toBeInTheDocument();
    expect(screen.getByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    expect(save()).toBeEnabled();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent()).password).toBeUndefined();
    expect(connectionOf(sent()).trustedCertificates).toBe(sentText.trim());
  });

  test("the password is not asked for again when the permission to send it to an unverified server gives way to a certificate", async () => {
    const { sent } = setup(undefined, stored("REQUIRED", [], true));
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    expect(screen.queryByRole("textbox", { name: /^Trusted certificates/ })).not.toBeInTheDocument();
    await chooseTls(user, /^Encrypted, certificate and host name checked/);
    await paste(user, pem(A));
    expect(screen.queryByText(/Enter the password again/)).not.toBeInTheDocument();
    expect(save()).toBeEnabled();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent())).toMatchObject({ tls: "VERIFIED", passwordToUnverifiedServer: false, trustedCertificates: pem(A).trim() });
    expect(connectionOf(sent()).password).toBeUndefined();
  });

  test.each(["REQUIRED", "DISABLED"] as const)("the password is asked for again when %s without the permission becomes a certificate", async (tls) => {
    setup(undefined, stored(tls, []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await chooseTls(user, /^Encrypted, certificate and host name checked/);
    // Checking the certificate is stronger, and with none pasted nothing is added: the password stays.
    expect(save()).toBeEnabled();
    await paste(user, pem(A));
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    expect(save()).toBeDisabled();
  });

  test("the field is not there without a checked certificate, and what was pasted is not sent", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", [A]));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await chooseTls(user, /^Encrypted, certificate not checked/);
    expect(screen.queryByRole("textbox", { name: /^Trusted certificates/ })).not.toBeInTheDocument();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(connectionOf(sent())).toMatchObject({ tls: "REQUIRED" });
    expect(connectionOf(sent())).not.toHaveProperty("trustedCertificates");
    expect(JSON.stringify(sent())).not.toContain(A);
  });

  test("what is wrong in a field that is not shown does not stop the save, and comes back with the field", async () => {
    const { sent } = setup(undefined, stored("VERIFIED", []));
    const user = userEvent.setup();
    await screen.findByLabelText(/^Host/);
    await paste(user, keyOf("PRIVATE KEY"));
    expect(save()).toBeDisabled();
    await chooseTls(user, /^Encrypted, certificate not checked/);
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    expect(save()).toBeEnabled();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(JSON.stringify(sent())).not.toMatch(/PRIVATE/);
  });

  test("a new connection starts with the field, and a certificate that is not checked takes it away", async () => {
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={null} />);
    const user = userEvent.setup();
    // New connections start with a checked certificate, so the field is there from the beginning.
    expect(await screen.findByRole("textbox", { name: /^Trusted certificates/ })).toHaveValue("");
    await chooseTls(user, /^Off/);
    expect(screen.queryByRole("textbox", { name: /^Trusted certificates/ })).not.toBeInTheDocument();
  });

  test("a new connection sends its certificate, and none when none is pasted", async () => {
    let body: Record<string, unknown> | null = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "POST",
          match: "/api/v1/databases",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return jsonResponse(201, database());
          },
        },
      ]),
    );
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={null} />);
    const user = userEvent.setup();
    await user.type(await screen.findByLabelText(/^Name/), "billing");
    await user.type(screen.getByLabelText(/^Host/), "db.internal");
    await user.type(screen.getByLabelText(/^Database name/), "billing");
    await user.type(screen.getByLabelText(/^User/), "hypatia_ro");
    await user.type(screen.getByLabelText(/^Password/), "secret");
    await paste(user, `${pem(A)}\n${pem(B)}`);
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(body).not.toBeNull());
    expect(connectionOf(body)).toMatchObject({ tls: "VERIFIED", trustedCertificates: (pem(A) + pem(B)).trim() });
  });

  test("when the server says the password is needed, which the form could not tell, the password field says so", async () => {
    // A stored text that can no longer be read is shown as none, so saving what the form shows changes it, for the server.
    let calls = 0;
    let last: Record<string, unknown> | null = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "PUT",
          match: "/api/v1/databases/1",
          respond: (_url, init) => {
            last = JSON.parse(String(init?.body));
            calls += 1;
            const kept = connectionOf(last).password === undefined;
            return kept
              ? jsonResponse(400, {
                  type: "about:blank",
                  title: "Bad Request",
                  status: 400,
                  detail: "password is required when the host, the port or the username changes, TLS is weakened, or a trusted certificate is added or the last one removed",
                })
              : new Response(null, { status: 204 });
          },
        },
      ]),
    );
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={stored("VERIFIED", [])} />);
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    // It says why, in a sentence of its own: the form saw no reason, so the long list of reasons would mislead.
    expect(
      await screen.findByText("Hypatia cannot tell whether whom the connection trusts has changed. Enter the password again."),
    ).toBeInTheDocument();
    expect(screen.queryByText(/a stored password is only kept while/)).not.toBeInTheDocument();
    expect(screen.getByLabelText(/^Password/)).toBeRequired();
    expect(save()).toBeDisabled();
    expect(calls).toBe(1);
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(save());
    await waitFor(() => expect(calls).toBe(2));
    expect(connectionOf(last)).toMatchObject({ password: "new-secret" });
    expect(connectionOf(last)).not.toHaveProperty("trustedCertificates");
  });

  test("another refusal does not make the form ask for the password, and says what it always said", async () => {
    const { sent } = setup({ status: 400, detail: "name must not be blank" }, stored("VERIFIED", [A]));
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(await screen.findByText("Check the fields and try again.")).toBeInTheDocument();
    expect(screen.getByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    expect(field()).not.toHaveAttribute("aria-invalid", "true");
    expect(save()).toBeEnabled();
  });

  test.each([
    "trustedCertificates holds a certificate that cannot be read",
    "trustedCertificates must hold certificates only",
    "trustedCertificates holds no certificate",
    "trustedCertificates must hold at most 8 certificates",
    "trustedCertificates holds a private key: it was not stored, remove it",
    "trustedCertificates must be at most 32768 characters",
  ])("a refusal of the certificates by the server (%s) is an error at the field, until the text is edited", async (detail) => {
    const { sent } = setup({ status: 400, detail }, stored("VERIFIED", [A]));
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(save());
    await waitFor(() => expect(sent()).not.toBeNull());
    const message = await screen.findByText("A certificate here could not be read. Paste it again, whole.");
    expect(field()).toHaveAttribute("aria-invalid", "true");
    expect((field().getAttribute("aria-describedby") ?? "").split(" ").map((id) => document.getElementById(id))).toContain(message);
    // It is the field's, not the form's: the general message is not shown, and nothing asks for the password.
    expect(screen.queryByText("Check the fields and try again.")).not.toBeInTheDocument();
    expect(screen.queryByText(/Enter the password again/)).not.toBeInTheDocument();
    await user.type(field(), " ");
    expect(screen.queryByText("A certificate here could not be read. Paste it again, whole.")).not.toBeInTheDocument();
    expect(field()).not.toHaveAttribute("aria-invalid", "true");
  });
});
