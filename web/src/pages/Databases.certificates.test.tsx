import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { screen, within } from "@testing-library/react";
import { Route, Routes } from "react-router-dom";
import Databases from "./Databases";
import { database, trustedCertificate } from "../test/databaseFixtures";
import { mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

const DAY = 24 * 60 * 60 * 1000;

/** A database whose connection trusts the certificates that [ends] says end in so many days (negative: have ended). */
function trusting(id: number, name: string, ends: number[], tls: "VERIFIED" | "REQUIRED" = "VERIFIED") {
  const stored = database();
  const certificates = ends.map((days, index) => trustedCertificate(`${name}${index}`, { notAfter: Date.now() + days * DAY, sha256: `${index}${id}`.padEnd(64, "0") }));
  return database({ id, name, connection: { ...stored.connection!, tls, trustedCertificates: certificates } });
}

function renderList(items: unknown[], admin = true) {
  localStorage.setItem("hypatia.auth.token", "fake-token");
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(admin ? ["ADMIN"] : []));
  vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/databases", respond: { status: 200, body: { items, page: 1, pageSize: 20, total: items.length } } }]));
  return renderWithProviders(
    <Routes>
      <Route path="/databases" element={<Databases />} />
    </Routes>,
    { route: "/databases" },
  );
}

const rowOf = async (name: string) => (await screen.findByRole("link", { name })).closest("tr")!;

describe("Databases that trust a certificate that runs out", () => {
  beforeEach(() => localStorage.clear());
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("marks a connection with a certificate that runs out within a month, and one that has run out, and no other", async () => {
    renderList([
      trusting(1, "soon", [10]),
      trusting(2, "later", [45, 200]),
      trusting(3, "over", [-2, -9]),
      trusting(4, "none", []),
      trusting(5, "unchecked", [10], "REQUIRED"),
      trusting(6, "rotating", [10, 200]),
      trusting(7, "replaced", [-2, 200]),
      trusting(8, "last", [-2, 10]),
    ]);
    expect(within(await rowOf("soon")).getByText("Certificate expires soon")).toBeInTheDocument();
    expect(within(await rowOf("over")).getByText("Certificate expired")).toBeInTheDocument();
    expect(within(await rowOf("over")).queryByText("Certificate expires soon")).not.toBeInTheDocument();
    // A replacement that is in its dates and stays so: the old one is left to lapse, and nothing is wrong.
    expect(within(await rowOf("last")).getByText("Certificate expires soon")).toBeInTheDocument();
    for (const name of ["later", "none", "unchecked", "rotating", "replaced"]) {
      expect(within(await rowOf(name)).queryByText(/^Certificate (expires soon|expired)$/)).not.toBeInTheDocument();
    }
  });

  test("says what to do, as a hint a screen reader reads after the mark", async () => {
    renderList([trusting(1, "soon", [10])]);
    const row = await rowOf("soon");
    expect(within(row).getByText(/Add the renewed certificate to the connection before the imports start to fail\./)).toBeInTheDocument();
  });

  test("shows nothing to somebody who is not an administrator, for whom the connection is not sent", async () => {
    renderList([{ ...trusting(1, "soon", [10]), connection: null }], false);
    expect(within(await rowOf("soon")).queryByText("Certificate expires soon")).not.toBeInTheDocument();
  });
});
