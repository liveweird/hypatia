import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import DatabaseFormModal from "./DatabaseFormModal";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { QueryClient } from "@tanstack/react-query";

afterEach(() => {
  vi.unstubAllGlobals();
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
    const schedule = { everyHours: 36, mail: false, setByName: "Bob", nextAt: Date.now() };
    const { sent } = setup(undefined, { ...stored, connection: { ...stored.connection!, schedule } });
    const user = userEvent.setup();
    const imports = await screen.findByRole("combobox", { name: "Imports" });
    expect(imports).toHaveValue("Every 36 h");
    expect(screen.getByText(/Emails go to Bob/)).toBeInTheDocument();
    await user.click(screen.getByRole("switch", { name: /Email me/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()?.connection).toMatchObject({ schedule: { everyHours: 36, mail: true } }));
    await user.click(imports);
    await user.click(await screen.findByRole("option", { name: "Only by hand" }));
    expect(screen.queryByRole("switch", { name: /Email me/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()?.connection).toMatchObject({ schedule: null }));
  });

  test("a schedule nobody answers for any more says so", async () => {
    const stored = database();
    const schedule = { everyHours: 24, mail: true, setByName: null, nextAt: Date.now() };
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
