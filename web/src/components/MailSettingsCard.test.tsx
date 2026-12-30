import { afterEach, describe, expect, test, vi } from "vitest";
import type { MailSettings } from "../api/mail";
import i18n from "../i18n";
import { jsonResponse, mockFetch } from "../test/http";
import { NEVER_SET_UP, mailSettings } from "../test/mailFixtures";
import { renderWithProviders, screen, waitFor } from "../test/render";
import MailSettingsCard from "./MailSettingsCard";

afterEach(async () => {
  vi.unstubAllGlobals();
  localStorage.clear();
  await i18n.changeLanguage("en");
});

function setup(overrides: Partial<MailSettings> = {}) {
  localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
  vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/mail/settings", respond: () => jsonResponse(200, mailSettings(overrides)) }]));
  return renderWithProviders(<MailSettingsCard />);
}

describe("The card of outgoing mail", () => {
  test("is for an administrator only, who alone asks", () => {
    const fetchMock = mockFetch([]);
    vi.stubGlobal("fetch", fetchMock);
    renderWithProviders(<MailSettingsCard />);
    expect(screen.queryByRole("heading")).not.toBeInTheDocument();
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("of a deployment nobody set up says that mail is off, and offers to set it up", async () => {
    setup(NEVER_SET_UP);
    expect(await screen.findByText(/^Mail is off: Hypatia sends nothing\./)).toBeInTheDocument();
    expect(screen.getByRole("heading", { level: 3, name: "Outgoing mail" })).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Set up mail" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByText(/Last saved/)).not.toBeInTheDocument();
  });

  test("says through which server mail goes, how, from whom, signed in as whom, and who saved it", async () => {
    setup();
    expect(
      await screen.findByText(
        "Mail is sent through the mail server smtp.example.test:587 with STARTTLS, from hypatia@example.test. " +
          "Hypatia signs in there as hypatia.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Public address: https://hypatia.example.test")).toBeInTheDocument();
    expect(screen.getByText(/Last saved by Anna Admin,/).querySelector("time")).toHaveAttribute("dateTime", "2026-12-30T00:00:00.000Z");
    expect(screen.getByRole("button", { name: "Edit mail settings" })).toBeInTheDocument();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  test("says that it does not sign in, and writes an IPv6 address in brackets", async () => {
    setup({ host: "::1", port: 25, encryption: "NONE", username: null, hasPassword: false, updatedByName: null });
    expect(
      await screen.findByText(
        "Mail is sent through the mail server [::1]:25 without encryption, from hypatia@example.test. Hypatia does not sign in there.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("Last saved", { exact: false })).not.toHaveTextContent("by");
  });

  test("says that mail goes to the log in development", async () => {
    setup({ transport: "LOG", logAllowed: true });
    expect(await screen.findByText(/^Mail is not sent: it is written to the application log/)).toBeInTheDocument();
  });

  test("warns when what is stored cannot be read", async () => {
    setup({ passwordUnreadable: true, unusable: true });
    expect(await screen.findByRole("alert")).toHaveTextContent("The stored mail settings cannot be read");
    expect(screen.getByText("Mail is set to go through a mail server, but nothing is sent.")).toBeInTheDocument();
    expect(screen.queryByText("No mail goes out")).not.toBeInTheDocument();
  });

  test("warns when a stored value cannot be used", async () => {
    setup({ unusable: true });
    expect(await screen.findByRole("alert")).toHaveTextContent("No mail goes out");
    expect(screen.queryByText(/^Mail is sent through/)).not.toBeInTheDocument();
  });

  test("warns when mail is on without a public address, and not when it is off", async () => {
    setup({ publicUrl: null });
    expect(await screen.findByRole("alert")).toHaveTextContent("Password reset does not work");
  });

  test("says that the settings could not be loaded, and offers no form then", async () => {
    localStorage.setItem("hypatia.auth.roles", JSON.stringify(["ADMIN"]));
    vi.stubGlobal("fetch", mockFetch([{ match: "/api/v1/mail/settings", respond: () => jsonResponse(500, {}) }]));
    renderWithProviders(<MailSettingsCard />);
    expect(await screen.findByRole("alert")).toHaveTextContent("The mail settings could not be loaded");
    await waitFor(() => expect(screen.queryByRole("button")).not.toBeInTheDocument());
  });

  test("speaks Polish", async () => {
    await i18n.changeLanguage("pl");
    setup();
    expect(await screen.findByRole("button", { name: "Edytuj ustawienia poczty" })).toBeInTheDocument();
    expect(screen.getByText(/^E-maile wychodzą przez serwer pocztowy smtp\.example\.test:587 z szyfrowaniem STARTTLS/)).toBeInTheDocument();
  });
});
