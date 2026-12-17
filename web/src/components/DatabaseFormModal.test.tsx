import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import DatabaseFormModal from "./DatabaseFormModal";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { browserZone, datetimeLocalToEpoch, epochToDatetimeLocal } from "../utils/localDateTime";
import { QueryClient } from "@tanstack/react-query";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.unstubAllEnvs();
  vi.restoreAllMocks();
  localStorage.clear();
});

function setup(refusal?: { status: number; detail: string }, stored = database()) {
  let body: Record<string, unknown> | null = null;
  vi.stubGlobal(
    "fetch",
    mockFetch([
      {
        method: "PUT",
        match: "/api/v1/databases/1",
        respond: (_url, init) => {
          body = JSON.parse(String(init?.body));
          return refusal ? jsonResponse(refusal.status, refusal) : new Response(null, { status: 204 });
        },
      },
    ]),
  );
  renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={stored} />);
  return { sent: () => body };
}

describe("DatabaseFormModal on edit", () => {
  test("keeps the stored password while host, port and user stay the same", async () => {
    const { sent } = setup();
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /^Name/ })).toHaveValue("billing");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    const connection = sent()?.connection as Record<string, unknown>;
    expect(connection.password).toBeUndefined();
    expect(sent()?.engine).toBe("POSTGRESQL");
  });

  describe("what is stored and can no longer be read", () => {
    const readable = database();
    const withFlags = (flags: { passwordUnreadable?: boolean; trustedCertificatesUnreadable?: boolean }) => ({
      ...readable,
      connection: { ...readable.connection!, ...flags },
    });

    test("a password that cannot be opened is said under the field, and a rename is still possible without it", async () => {
      const { sent } = setup(undefined, withFlags({ passwordUnreadable: true }));
      const user = userEvent.setup();
      expect(
        await screen.findByText(/Hypatia can no longer read the stored password: an older version stored it, the connection was changed outside Hypatia, or the key changed. Check the engine, server, port, user, protection and certificates in this form before you enter it again/),
      ).toBeInTheDocument();
      expect(screen.queryByText("Leave empty to keep the stored password.")).not.toBeInTheDocument();
      const name = screen.getByRole("textbox", { name: /^Name/ });
      await user.clear(name);
      await user.type(name, "ledger");
      expect(screen.getByLabelText(/^Password/)).not.toBeRequired();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.name).toBe("ledger");
      expect((sent()?.connection as Record<string, unknown>).password).toBeUndefined();
    });

    test("a change that needs the password, for a stored one that cannot be opened, makes the field demand it, as for any other refusal", async () => {
      // The server's fixed words (`PasswordNotKept.UNREADABLE_MESSAGE`): a change under the seal is not made with a password nobody can open.
      const { sent } = setup(
        { status: 400, detail: "password is required: the stored one can no longer be read" },
        withFlags({ passwordUnreadable: true }),
      );
      const user = userEvent.setup();
      await screen.findByText(/Hypatia can no longer read the stored password/);
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      await waitFor(() => expect(screen.getByLabelText(/^Password/)).toBeRequired());
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(screen.getByText(/Hypatia can no longer read the stored password/)).toBeInTheDocument();
    });

    test("a password that became unreadable after the page was loaded is told as that, and not as a question of certificates", async () => {
      const { sent } = setup({ status: 400, detail: "password is required: the stored one can no longer be read" });
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(await screen.findByText(/Hypatia can no longer read the stored password: an older version stored it/)).toBeInTheDocument();
      expect(screen.queryByText(/cannot tell whether whom the connection trusts has changed/)).not.toBeInTheDocument();
      expect(screen.getByLabelText(/^Password/)).toBeRequired();
    });

    test("a refusal for certificates keeps its own sentence", async () => {
      const { sent } = setup({ status: 400, detail: "password is required when a trusted certificate is added or the last one removed" });
      const user = userEvent.setup();
      await screen.findByText("Leave empty to keep the stored password.");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(await screen.findByText(/cannot tell whether whom the connection trusts has changed/)).toBeInTheDocument();
      expect(screen.queryByText(/can no longer read the stored password/)).not.toBeInTheDocument();
    });

    test("a password that opens says nothing of it", async () => {
      setup(undefined, readable);
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      expect(screen.queryByText(/can no longer read/)).not.toBeInTheDocument();
    });

    test("certificates that cannot be read are said at their field, and saving needs the password, as the server will ask for it", async () => {
      const { sent } = setup(undefined, withFlags({ trustedCertificatesUnreadable: true }));
      const user = userEvent.setup();
      expect(await screen.findByText(/Hypatia can no longer read the certificates stored with this connection, so this field starts empty/)).toBeInTheDocument();
      expect(screen.getByRole("textbox", { name: /^Trusted certificates/ })).toHaveValue("");
      expect(screen.getByText(/Hypatia cannot tell whether whom the connection trusts has changed/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      expect(sent()).toBeNull();
      await user.type(screen.getByLabelText(/^Password/), "new-secret");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ password: "new-secret" });
    });

    test("where the certificate is not checked there is no field to say it at, and no password to ask for", async () => {
      setup(undefined, { ...withFlags({ trustedCertificatesUnreadable: true }), connection: { ...withFlags({}).connection!, tls: "REQUIRED" } });
      await screen.findByLabelText(/^Host/);
      expect(screen.queryByText(/Hypatia can no longer read the certificates/)).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });
  });

  test("asks for the password again once the host changes", async () => {
    const { sent } = setup();
    const user = userEvent.setup();
    const host = await screen.findByLabelText(/^Host/);
    await user.clear(host);
    await user.type(host, "other.internal");
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    await user.type(screen.getByLabelText(/^Password/), "new-secret");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ host: "other.internal", password: "new-secret" });
  });

  test("asks for the password again once TLS gets weaker", async () => {
    setup();
    const user = userEvent.setup();
    expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "TLS" }));
    await user.click(await screen.findByRole("option", { name: /^Off/ }));
    expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
  });

  test.each([
    ["A database named billing already exists", /with this name already exists/],
    ["An import of this database is already running", /import of this database is running/i],
  ])("a conflict says what it is about: %s", async (detail, message) => {
    setup({ status: 409, detail });
    const user = userEvent.setup();
    await screen.findByText("Leave empty to keep the stored password.");
    await user.click(screen.getByRole("button", { name: "Save" }));
    expect(await screen.findByText(message)).toBeInTheDocument();
  });

  test("turning the connection off sends a null connection and the engine cannot change", async () => {
    const { sent } = setup();
    const user = userEvent.setup();
    await user.click(await screen.findByRole("switch", { name: /Read the schema over a connection/ }));
    expect(screen.getByLabelText(/^Engine/, { selector: "input" })).toBeDisabled();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toBeNull();
  });

  test("imports can be scheduled, with mail for whoever does it", async () => {
    const { sent } = setup();
    const user = userEvent.setup();
    const imports = await screen.findByRole("combobox", { name: "Imports" });
    expect(imports).toHaveValue("Only by hand");
    await user.click(imports);
    await user.click(await screen.findByRole("option", { name: "Every day" }));
    expect(screen.getByRole("switch", { name: /Email me/ })).toBeChecked();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ schedule: { everyHours: 24, mail: true } });
  });

  test("a stored schedule is kept as it is, says whose it is and can be switched off", async () => {
    const stored = database();
    const schedule = { everyHours: 36, mail: false, setByName: "Bob", nextAt: Date.now(), timeZone: "UTC" };
    const { sent } = setup(undefined, { ...stored, connection: { ...stored.connection!, schedule } });
    const user = userEvent.setup();
    const imports = await screen.findByRole("combobox", { name: "Imports" });
    expect(imports).toHaveValue("Every 36 h");
    expect(screen.getByText(/Emails go to Bob/)).toBeInTheDocument();
    await user.click(screen.getByRole("switch", { name: /Email me/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()?.connection).toMatchObject({ schedule: { everyHours: 36, mail: true } }));
    const kept = (sent()?.connection as { schedule: Record<string, unknown> }).schedule;
    expect(kept).not.toHaveProperty("nextAt");
    expect(kept).not.toHaveProperty("timeZone");
    await user.click(imports);
    await user.click(await screen.findByRole("option", { name: "Only by hand" }));
    expect(screen.queryByRole("switch", { name: /Email me/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()?.connection).toMatchObject({ schedule: null }));
  });

  describe("sending the password to a server that was not verified", () => {
    const unchecked = (overrides: Record<string, unknown> = {}, engine: "POSTGRESQL" | "CLICKHOUSE" | "MYSQL" = "POSTGRESQL") => {
      const base = database();
      return { ...base, engine, connection: { ...base.connection!, tls: "REQUIRED" as const, ...overrides } };
    };
    const word = () => screen.getByRole("switch", { name: /Send the password to a server that was not verified/ });

    test("is offered only where the certificate is not checked", async () => {
      setup();
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      expect(screen.queryByRole("switch", { name: /Send the password to a server/ })).not.toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Off/ }));
      expect(word()).not.toBeChecked();
      expect(screen.getByText(/A server may ask for the password itself/)).toBeInTheDocument();
      expect(screen.getByText(/still gets a proof of the password, from which a weak password can be guessed/)).toBeInTheDocument();
    });

    test("is told per engine, and is not asked for where MySQL's driver hands nothing over", async () => {
      setup(undefined, unchecked({}, "MYSQL"));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      expect(screen.getByText(/MySQL 8 and later usually sign in by asking for the password itself/)).toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Off/ }));
      expect(screen.queryByRole("switch", { name: /Send the password to a server/ })).not.toBeInTheDocument();
    });

    test("for MySQL it is sent as off without TLS, and switching TLS on with it asks for the password again", async () => {
      const { sent } = setup(undefined, unchecked({ tls: "DISABLED" }, "MYSQL"));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Encrypted, certificate not checked/ }));
      await user.click(word());
      expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await user.click(word());
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Off/ }));
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ tls: "DISABLED", passwordToUnverifiedServer: false });
    });

    test("a ClickHouse saved before the word existed is a warning, can be saved as it is and is an error once changed", async () => {
      const { sent } = setup(undefined, unchecked({ passwordToUnverifiedServer: false }, "CLICKHOUSE"));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      expect(screen.getByText(/saved before this switch existed/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Off/ }));
      expect(screen.queryByText(/saved before this switch existed/)).not.toBeInTheDocument();
      expect(screen.getByText(/is not connected to without this/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Encrypted, certificate not checked/ }));
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ tls: "REQUIRED", passwordToUnverifiedServer: false });
    });

    test("is not kept for a stored password: switching it on asks for the password again and sends it", async () => {
      const { sent } = setup(undefined, unchecked());
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      await user.click(word());
      expect(screen.getByText(/Enter the password again/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await user.type(screen.getByLabelText(/^Password/), "new-secret");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ password: "new-secret", tls: "REQUIRED", passwordToUnverifiedServer: true });
    });

    test("once on, it keeps the stored password, and switching it off does not ask for it", async () => {
      const { sent } = setup(undefined, unchecked({ passwordToUnverifiedServer: true }));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      expect(word()).toBeChecked();
      await user.click(word());
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      const connection = sent()?.connection as Record<string, unknown>;
      expect(connection.password).toBeUndefined();
      expect(connection.passwordToUnverifiedServer).toBe(false);
    });

    test("is sent as off once the certificate is checked", async () => {
      const { sent } = setup(undefined, unchecked({ passwordToUnverifiedServer: true }));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "TLS" }));
      await user.click(await screen.findByRole("option", { name: /^Encrypted, certificate and host name checked/ }));
      expect(screen.queryByRole("switch", { name: /Send the password to a server/ })).not.toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ tls: "VERIFIED", passwordToUnverifiedServer: false });
    });

    test("is required for ClickHouse without a checked certificate, which is given the password with every request", async () => {
      const { sent } = setup(undefined, unchecked({ passwordToUnverifiedServer: true }, "CLICKHOUSE"));
      const user = userEvent.setup();
      expect(await screen.findByText("Leave empty to keep the stored password.")).toBeInTheDocument();
      await user.click(word());
      expect(screen.getByText(/is not connected to without this/)).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await user.click(word());
      expect(screen.queryByText(/is not connected to without this/)).not.toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sent()?.connection).toMatchObject({ passwordToUnverifiedServer: true });
    });
  });

  describe("the time of the next import", () => {
    const DAY = 24 * 3_600_000;
    const stored = () => {
      const base = database();
      const schedule = { everyHours: 24, mail: false, setByName: "Bob", nextAt: Date.now() + 3 * DAY, timeZone: browserZone() };
      return { schedule, row: { ...base, connection: { ...base.connection!, schedule } } };
    };
    const field = () => screen.getByLabelText(/^Next import/);
    const sentSchedule = (body: Record<string, unknown> | null) => (body?.connection as { schedule: Record<string, unknown> }).schedule;

    test("a new schedule starts one interval from now, in the zone of the browser", async () => {
      const { sent } = setup();
      const user = userEvent.setup();
      expect(screen.queryByLabelText(/^Next import/)).not.toBeInTheDocument();
      await user.click(await screen.findByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every day" }));
      const before = Date.now();
      const shown = (field() as HTMLInputElement).value;
      // The moment the text stands for, as the form takes it. Where the clocks change that day it is an hour off a day from now.
      const at = datetimeLocalToEpoch(shown)!;
      expect(at).toBeGreaterThanOrEqual(before + DAY - 3_600_000 - 2 * 60_000);
      expect(at).toBeLessThanOrEqual(before + DAY + 3_600_000 + 2 * 60_000);
      expect(screen.getByText(new RegExp(`Time zone: .*${browserZone().replace("/", "\\/")}`))).toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 24, mail: true, nextAt: at, timeZone: browserZone() });
    });

    test("a schedule that is only read and saved again sends no time", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      const shown = await screen.findByLabelText(/^Next import/);
      expect(shown).toHaveValue(epochToDatetimeLocal(row.connection.schedule.nextAt));
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 24, mail: false });
    });

    test("a time a person typed goes with the zone of the browser", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      await screen.findByLabelText(/^Next import/);
      fireEvent.change(field(), { target: { value: "2027-03-26T03:00" } });
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({
        everyHours: 24,
        mail: false,
        nextAt: new Date(2027, 2, 26, 3, 0).getTime(),
        timeZone: browserZone(),
      });
    });

    test("another interval shows a new time until a person types one", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      await screen.findByLabelText(/^Next import/);
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every 6 hours" }));
      const suggested = new Date((field() as HTMLInputElement).value).getTime();
      expect(suggested).toBeGreaterThan(Date.now() + 5 * 3_600_000);
      expect(suggested).toBeLessThan(Date.now() + 7 * 3_600_000);
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 6, mail: false, nextAt: suggested, timeZone: browserZone() });
    });

    test("the interval back where it was shows the stored time again, and sends none", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      await screen.findByLabelText(/^Next import/);
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every 6 hours" }));
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every day" }));
      expect(field()).toHaveValue(epochToDatetimeLocal(row.connection.schedule.nextAt));
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 24, mail: false });
    });

    test("a schedule in another zone says so until its time is changed", async () => {
      const { row } = stored();
      const other = browserZone() === "Pacific/Apia" ? "Europe/Warsaw" : "Pacific/Apia";
      const { sent } = setup(undefined, { ...row, connection: { ...row.connection, schedule: { ...row.connection.schedule, timeZone: other } } });
      expect(await screen.findByText(new RegExp(`This schedule follows the clock of .*${other.replace("/", "\\/")}`))).toBeInTheDocument();
      expect(screen.queryByText(/Later imports keep this time of day/)).not.toBeInTheDocument();
      fireEvent.change(field(), { target: { value: "2027-03-26T03:00" } });
      expect(screen.queryByText(/This schedule follows the clock of/)).not.toBeInTheDocument();
      expect(screen.getByText(/Later imports keep this time of day/)).toBeInTheDocument();
      await userEvent.setup().click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toMatchObject({ timeZone: browserZone() });
    });

    test("choosing my own zone sends the time it has, to the millisecond, with the zone of the browser", async () => {
      const { row } = stored();
      const other = browserZone() === "Pacific/Apia" ? "Europe/Warsaw" : "Pacific/Apia";
      const schedule = { ...row.connection.schedule, timeZone: other, nextAt: row.connection.schedule.nextAt + 123 };
      const { sent } = setup(undefined, { ...row, connection: { ...row.connection, schedule } });
      const user = userEvent.setup();
      await user.click(await screen.findByRole("button", { name: "Follow my time zone" }));
      expect(screen.queryByRole("button", { name: "Follow my time zone" })).not.toBeInTheDocument();
      expect(screen.queryByText(/This schedule follows the clock of/)).not.toBeInTheDocument();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 24, mail: false, nextAt: schedule.nextAt, timeZone: browserZone() });
    });

    test("names of one clock are one zone: no other zone to follow", async () => {
      vi.stubEnv("TZ", "Asia/Calcutta");
      const { row } = stored();
      setup(undefined, { ...row, connection: { ...row.connection, schedule: { ...row.connection.schedule, timeZone: "Asia/Kolkata" } } });
      await screen.findByLabelText(/^Next import/);
      expect(screen.queryByRole("button", { name: "Follow my time zone" })).not.toBeInTheDocument();
      expect(screen.getByText(/Later imports keep this time of day/)).toBeInTheDocument();
    });

    test("a zone this browser does not know is not named, and can still be left for mine", async () => {
      const { row } = stored();
      setup(undefined, { ...row, connection: { ...row.connection, schedule: { ...row.connection.schedule, timeZone: "Mars/Olympus" } } });
      expect(await screen.findByText(/follows a time zone that this browser does not know/)).toBeInTheDocument();
      expect(screen.queryByText(/Mars/)).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Follow my time zone" })).toBeInTheDocument();
    });

    test("the hint fits the interval: a time of day only for whole days", async () => {
      const { row } = stored();
      setup(undefined, row);
      const user = userEvent.setup();
      expect(await screen.findByText(/Later imports keep this time of day/)).toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every 6 hours" }));
      expect(screen.queryByText(/time of day/)).not.toBeInTheDocument();
      expect(screen.getByText(/one of the gaps is an hour shorter or longer/)).toBeInTheDocument();
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every week" }));
      expect(screen.getByText(/Later imports keep this time of day/)).toBeInTheDocument();
    });

    test("a time typed into the hour the clocks skip is said to go where it goes, and is saved there", async () => {
      vi.stubEnv("TZ", "Europe/Warsaw");
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      await screen.findByLabelText(/^Next import/);
      fireEvent.change(field(), { target: { value: "2027-03-28T02:30" } });
      expect(screen.getByText("This time does not exist on that day: the clocks go forward. The import would run at 03:30.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toMatchObject({ nextAt: Date.UTC(2027, 2, 28, 1, 30), timeZone: "Europe/Warsaw" });
      fireEvent.change(field(), { target: { value: "2027-10-31T02:30" } });
      expect(screen.queryByText(/does not exist on that day/)).not.toBeInTheDocument();
    });

    test("a time typed stays when the interval changes, and goes with it", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      await screen.findByLabelText(/^Next import/);
      fireEvent.change(field(), { target: { value: "2027-03-26T03:00" } });
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every 6 hours" }));
      expect(field()).toHaveValue("2027-03-26T03:00");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({
        everyHours: 6,
        mail: false,
        nextAt: new Date(2027, 2, 26, 3, 0).getTime(),
        timeZone: browserZone(),
      });
    });

    test("switching the schedule off and on again with the stored interval is no edit; a typed time is kept", async () => {
      const { row } = stored();
      const { sent } = setup(undefined, row);
      const user = userEvent.setup();
      const imports = await screen.findByRole("combobox", { name: "Imports" });
      await user.click(imports);
      await user.click(await screen.findByRole("option", { name: "Only by hand" }));
      expect(screen.queryByLabelText(/^Next import/)).not.toBeInTheDocument();
      await user.click(imports);
      await user.click(await screen.findByRole("option", { name: "Every day" }));
      expect(field()).toHaveValue(epochToDatetimeLocal(row.connection.schedule.nextAt));
      fireEvent.change(field(), { target: { value: "2027-03-26T03:00" } });
      await user.click(imports);
      await user.click(await screen.findByRole("option", { name: "Only by hand" }));
      await user.click(imports);
      await user.click(await screen.findByRole("option", { name: "Every day" }));
      expect(field()).toHaveValue("2027-03-26T03:00");
      await user.click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toMatchObject({ nextAt: new Date(2027, 2, 26, 3, 0).getTime() });
    });

    test("a form left alone sends no time, whatever the schedule has done since it was opened", async () => {
      const { row } = stored();
      const body: { current: Record<string, unknown> | null } = { current: null };
      vi.stubGlobal(
        "fetch",
        mockFetch([
          {
            method: "PUT",
            match: "/api/v1/databases/1",
            respond: (_url, init) => {
              body.current = JSON.parse(String(init?.body));
              return new Response(null, { status: 204 });
            },
          },
        ]),
      );
      const view = renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={row} />);
      await screen.findByLabelText(/^Next import/);
      // The import was taken meanwhile and the page loaded the database again.
      const later = { ...row.connection.schedule, nextAt: row.connection.schedule.nextAt + DAY };
      view.rerender(<DatabaseFormModal opened onClose={() => undefined} database={{ ...row, connection: { ...row.connection, schedule: later } }} />);
      expect(field()).toHaveValue(epochToDatetimeLocal(later.nextAt));
      await userEvent.setup().click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(body.current).not.toBeNull());
      expect(sentSchedule(body.current)).toEqual({ everyHours: 24, mail: false });
    });

    test("a suggested time counts from the moment the interval is picked", async () => {
      const real = Date.now.bind(Date);
      let skew = 0;
      vi.spyOn(Date, "now").mockImplementation(() => real() + skew);
      setup();
      const user = userEvent.setup();
      await screen.findByRole("combobox", { name: "Imports" });
      skew = 3 * 3_600_000;
      await user.click(screen.getByRole("combobox", { name: "Imports" }));
      await user.click(await screen.findByRole("option", { name: "Every day" }));
      const at = datetimeLocalToEpoch((field() as HTMLInputElement).value)!;
      expect(at).toBeGreaterThanOrEqual(real() + 27 * 3_600_000 - 3_600_000 - 2 * 60_000);
      expect(at).toBeLessThanOrEqual(real() + 27 * 3_600_000 + 3_600_000 + 2 * 60_000);
    });

    test("a stored start far ahead opens without an error, because it is not sent", async () => {
      const { row } = stored();
      const far = { ...row.connection.schedule, nextAt: Date.now() + 500 * DAY };
      const { sent } = setup(undefined, { ...row, connection: { ...row.connection, schedule: far } });
      await screen.findByLabelText(/^Next import/);
      expect(screen.queryByText("The next import can be at most a year ahead.")).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
      await userEvent.setup().click(screen.getByRole("button", { name: "Save" }));
      await waitFor(() => expect(sent()).not.toBeNull());
      expect(sentSchedule(sent())).toEqual({ everyHours: 24, mail: false });
    });

    test("the picker stops at a year ahead", async () => {
      const { row } = stored();
      setup(undefined, row);
      await screen.findByLabelText(/^Next import/);
      const max = field().getAttribute("max")!;
      const limit = datetimeLocalToEpoch(max)!;
      expect(limit).toBeGreaterThan(Date.now() + 360 * DAY);
      expect(limit).toBeLessThanOrEqual(Date.now() + 366 * DAY);
    });

    test("a time that is no date or too far ahead is said so and cannot be saved", async () => {
      const { row } = stored();
      setup(undefined, row);
      await screen.findByLabelText(/^Next import/);
      fireEvent.change(field(), { target: { value: "" } });
      expect(await screen.findByText("Enter a date and time.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      fireEvent.change(field(), { target: { value: epochToDatetimeLocal(Date.now() + 400 * DAY) } });
      expect(await screen.findByText("The next import can be at most a year ahead.")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      fireEvent.change(field(), { target: { value: epochToDatetimeLocal(Date.now() + 2 * DAY) } });
      expect(screen.getByRole("button", { name: "Save" })).toBeEnabled();
    });
  });

  test("a schedule nobody answers for any more says so", async () => {
    const stored = database();
    const schedule = { everyHours: 24, mail: true, setByName: null, nextAt: Date.now(), timeZone: "UTC" };
    setup(undefined, { ...stored, connection: { ...stored.connection!, schedule } });
    expect(await screen.findByText(/no longer an administrator, so nobody gets emails/)).toBeInTheDocument();
  });

  test("a new MySQL database gets its port and says what the account needs", async () => {
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={null} />);
    const user = userEvent.setup();
    expect(await screen.findByLabelText(/^Port/)).toHaveValue("5432");
    await user.click(screen.getByRole("combobox", { name: /^Engine/ }));
    await user.click(await screen.findByRole("option", { name: "MySQL" }));
    expect(screen.getByLabelText(/^Port/)).toHaveValue("3306");
    expect(screen.getByText(/The REFERENCES privilege is enough/)).toBeInTheDocument();
  });

  test("saving refreshes the assets and the graph too, because they show the database's name", async () => {
    vi.stubGlobal("fetch", mockFetch([{ method: "PUT", match: "/api/v1/databases/1", respond: new Response(null, { status: 204 }) }]));
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    const keys = [["databases", "list"], ["assets", "list"], ["graph", {}], ["overview"]];
    for (const key of keys) queryClient.setQueryData(key, {});
    const user = userEvent.setup();
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={database()} />, { queryClient });
    await user.click(await screen.findByRole("button", { name: "Save" }));
    await waitFor(() => expect(queryClient.getQueryState(["graph", {}])?.isInvalidated).toBe(true));
    for (const key of keys) expect(queryClient.getQueryState(key)?.isInvalidated).toBe(true);
  });
});
