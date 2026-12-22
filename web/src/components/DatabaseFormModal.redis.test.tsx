import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, screen, waitFor } from "@testing-library/react";
import DatabaseFormModal from "./DatabaseFormModal";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

afterEach(() => {
  vi.unstubAllGlobals();
  localStorage.clear();
});

type Sent = Record<string, unknown> & { connection: Record<string, unknown> };

function setupNew() {
  let body: Sent | null = null;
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
  return { sent: () => body };
}

async function chooseRedis(user: ReturnType<typeof userEvent.setup>) {
  await user.click(await screen.findByRole("combobox", { name: /^Engine/ }));
  await user.click(await screen.findByRole("option", { name: "Redis" }));
}

async function fillRedis(user: ReturnType<typeof userEvent.setup>) {
  await user.type(screen.getByRole("textbox", { name: /^Name/ }), "sessions");
  await user.type(screen.getByRole("textbox", { name: /^Host/ }), "redis.internal");
  await user.type(screen.getByLabelText(/^Password/), "s3cret");
}

describe("DatabaseFormModal for Redis", () => {
  test("a new Redis gets its port and the default ACL user, has no database to name, and says what it reads", async () => {
    setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    expect(screen.getByLabelText(/^Port/)).toHaveValue("6379");
    expect(screen.getByRole("textbox", { name: /^ACL user/ })).toHaveValue("default");
    expect(screen.getByText(/Use default for a server that only has a password/)).toBeInTheDocument();
    expect(screen.queryByRole("textbox", { name: /^Database name/ })).not.toBeInTheDocument();
    expect(screen.queryByRole("textbox", { name: /^User$/ })).not.toBeInTheDocument();
    expect(screen.getByText(/It never reads a value, and a key name is kept only as a pattern/)).toBeInTheDocument();
    expect(screen.getByText(/Type db0, db1 and so on/)).toBeInTheDocument();
    expect(screen.getByRole("combobox", { name: /^Logical databases to import/ })).toBeInTheDocument();
    expect(screen.queryByText("Schemas to import")).not.toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /^Most keys per import/ })).toHaveAttribute("placeholder", "100,000");
    expect(screen.getByRole("textbox", { name: /^Most seconds per import/ })).toHaveAttribute("placeholder", "60");
    expect(screen.getByText(/From 1 to 250,000, over all the logical databases together\. Empty means 100,000\./)).toBeInTheDocument();
    expect(screen.getByText(/From 1 to 300\. Reading the field names may take as long again\. Empty means 60\./)).toBeInTheDocument();
  });

  test("sends database 0, the ACL user and the logical databases, and none of the limits where they are left empty", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await fillRedis(user);
    await user.type(screen.getByRole("combobox", { name: /^Logical databases to import/ }), "db0{Enter}db3{Enter}");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()).toMatchObject({ name: "sessions", engine: "REDIS" });
    expect(sent()?.connection).toMatchObject({
      host: "redis.internal",
      port: 6379,
      databaseName: "0",
      username: "default",
      password: "s3cret",
      tls: "VERIFIED",
      schemas: ["db0", "db3"],
      scanMaxKeys: null,
      scanMaxSeconds: null,
      passwordToUnverifiedServer: false,
    });
  });

  test("the limits that were typed are sent, and the default said out loud is left to follow the server's", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await fillRedis(user);
    await user.type(screen.getByRole("textbox", { name: /^Most keys per import/ }), "5000");
    await user.type(screen.getByRole("textbox", { name: /^Most seconds per import/ }), "60");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ scanMaxKeys: 5000, scanMaxSeconds: null });
  });

  test("a limit beyond the bounds is said at its field and cannot be saved", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await fillRedis(user);
    const keys = screen.getByRole("textbox", { name: /^Most keys per import/ });
    fireEvent.change(keys, { target: { value: "250001" } });
    expect(await screen.findByText("Enter a whole number in the range shown, or leave the field empty.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    fireEvent.change(keys, { target: { value: "250000" } });
    await waitFor(() => expect(screen.getByRole("button", { name: "Create" })).toBeEnabled());
    const seconds = screen.getByRole("textbox", { name: /^Most seconds per import/ });
    fireEvent.change(seconds, { target: { value: "0" } });
    expect(await screen.findByText("Enter a whole number in the range shown, or leave the field empty.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    expect(sent()).toBeNull();
  });

  test("a server whose certificate is not checked gets the password only by the administrator's word, as ClickHouse does", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await fillRedis(user);
    expect(screen.queryByRole("switch", { name: /Send the password to a server/ })).not.toBeInTheDocument();
    await user.click(screen.getByRole("combobox", { name: "TLS" }));
    await user.click(await screen.findByRole("option", { name: /^Off/ }));
    const word = screen.getByRole("switch", { name: /Send the password to a server that was not verified/ });
    expect(screen.getByText(/Redis gets the password with AUTH, exactly as it is/)).toBeInTheDocument();
    expect(screen.getByText("Redis is not connected to without this: choose TLS with a checked certificate, or switch this on.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    await user.click(word);
    expect(screen.getByRole("button", { name: "Create" })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ tls: "DISABLED", passwordToUnverifiedServer: true });
  });

  test("another engine sends no limits, and leaving Redis takes the default user away and brings the database name back", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await user.click(screen.getByRole("combobox", { name: /^Engine/ }));
    await user.click(await screen.findByRole("option", { name: "PostgreSQL" }));
    expect(screen.getByRole("textbox", { name: /^Database name/ })).toBeInTheDocument();
    expect(screen.getByRole("textbox", { name: /^User$/ })).toHaveValue("");
    expect(screen.queryByRole("textbox", { name: /^Most keys per import/ })).not.toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: /^Name/ }), "billing");
    await user.type(screen.getByRole("textbox", { name: /^Host/ }), "db.internal");
    await user.type(screen.getByRole("textbox", { name: /^Database name/ }), "billing");
    await user.type(screen.getByRole("textbox", { name: /^User$/ }), "ro");
    await user.type(screen.getByLabelText(/^Password/), "x");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).not.toHaveProperty("scanMaxKeys");
    expect(sent()?.connection).not.toHaveProperty("scanMaxSeconds");
  });

  test("an edit starts from what is stored, and keeps the password", async () => {
    const stored = database();
    const redis = {
      ...stored,
      engine: "REDIS" as const,
      connection: {
        ...stored.connection!,
        port: 6379,
        databaseName: "0",
        username: "hypatia",
        schemas: ["db1"],
        scanMaxKeys: 5000,
        scanMaxSeconds: 60,
      },
    };
    let body: Sent | null = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "PUT",
          match: "/api/v1/databases/1",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={redis} />);
    const user = userEvent.setup();
    expect(await screen.findByRole("textbox", { name: /^Most keys per import/ })).toHaveValue("5000");
    expect(screen.getByRole("textbox", { name: /^Most seconds per import/ })).toHaveValue("");
    expect(screen.getByRole("textbox", { name: /^ACL user/ })).toHaveValue("hypatia");
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(body).not.toBeNull());
    expect(body!.connection).toMatchObject({ databaseName: "0", username: "hypatia", scanMaxKeys: 5000, scanMaxSeconds: null, schemas: ["db1"] });
    expect(body!.connection.password).toBeUndefined();
  });

  test("what was typed as schemas is dropped with the engine, and a logical database has to be db and a number", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    const schemas = () => screen.getByRole("combobox", { name: /^(Schemas|Logical databases) to import/ });
    await user.type(schemas(), "public{Enter}");
    expect(screen.getByText("public")).toBeInTheDocument();
    await chooseRedis(user);
    expect(screen.queryByText("public")).not.toBeInTheDocument();
    await fillRedis(user);
    await user.type(schemas(), "prod{Enter}");
    expect(await screen.findByText("Use names such as db0 or db1: db followed by a number.")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    await user.type(schemas(), "{Backspace}");
    await waitFor(() => expect(screen.getByRole("button", { name: "Create" })).toBeEnabled());
    expect(sent()).toBeNull();
  });
  test("a Redis without a password says so: an empty field is not that, and the switch hides the field and the word", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await user.type(screen.getByRole("textbox", { name: /^Name/ }), "sessions");
    await user.type(screen.getByRole("textbox", { name: /^Host/ }), "redis.internal");
    // Left empty it is a forgotten field, and the form will not be sent.
    expect(screen.getByRole("button", { name: "Create" })).toBeDisabled();
    await user.click(screen.getByRole("switch", { name: /^This Redis has no password/ }));
    expect(screen.queryByLabelText(/^Password/)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeEnabled();
    // Without TLS nothing secret is sent and none is guarded, so there is no word to give: only what is said of the server.
    await user.click(screen.getByRole("combobox", { name: "TLS" }));
    await user.click(await screen.findByRole("option", { name: /^Off/ }));
    expect(screen.queryByRole("switch", { name: /Send the password to a server/ })).not.toBeInTheDocument();
    expect(screen.getByText(/Without a checked certificate Hypatia cannot tell that this is the server you mean/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Create" })).toBeEnabled();
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ noPassword: true, tls: "DISABLED", passwordToUnverifiedServer: false });
    expect(sent()?.connection.password).toBeUndefined();
  });

  test("a password that was typed is not sent with the switch on, and the switch is a Redis's alone", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await fillRedis(user);
    await user.click(screen.getByRole("switch", { name: /^This Redis has no password/ }));
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection.password).toBeUndefined();
    expect(sent()?.connection.noPassword).toBe(true);
  });

  test("a connection that has a password does not send noPassword, and the switch is gone with the engine", async () => {
    const { sent } = setupNew();
    const user = userEvent.setup();
    await chooseRedis(user);
    await user.click(screen.getByRole("switch", { name: /^This Redis has no password/ }));
    await user.click(screen.getByRole("combobox", { name: /^Engine/ }));
    await user.click(await screen.findByRole("option", { name: "PostgreSQL" }));
    expect(screen.queryByRole("switch", { name: /^This Redis has no password/ })).not.toBeInTheDocument();
    expect(screen.getByLabelText(/^Password/)).toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: /^Name/ }), "billing");
    await user.type(screen.getByRole("textbox", { name: /^Host/ }), "db.internal");
    await user.type(screen.getByRole("textbox", { name: /^Database name/ }), "billing");
    await user.type(screen.getByRole("textbox", { name: /^User$/ }), "ro");
    await user.type(screen.getByLabelText(/^Password/), "x");
    await user.click(screen.getByRole("button", { name: "Create" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).not.toHaveProperty("noPassword");
  });

  function storedRedis(hasPassword: boolean) {
    const stored = database();
    return {
      ...stored,
      engine: "REDIS" as const,
      connection: { ...stored.connection!, port: 6379, databaseName: "0", username: "default", hasPassword, tls: hasPassword ? ("VERIFIED" as const) : ("DISABLED" as const) },
    };
  }

  function setupEdit(redis: ReturnType<typeof storedRedis>) {
    let body: Sent | null = null;
    vi.stubGlobal(
      "fetch",
      mockFetch([
        {
          method: "PUT",
          match: "/api/v1/databases/1",
          respond: (_url, init) => {
            body = JSON.parse(String(init?.body));
            return new Response(null, { status: 204 });
          },
        },
      ]),
    );
    renderWithProviders(<DatabaseFormModal opened onClose={() => undefined} database={redis} />);
    return { sent: () => body };
  }

  test("an edit of a Redis that has none starts with the switch on, and sends it again", async () => {
    const { sent } = setupEdit(storedRedis(false));
    const user = userEvent.setup();
    expect(await screen.findByRole("switch", { name: /^This Redis has no password/ })).toBeChecked();
    expect(screen.queryByLabelText(/^Password/)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ noPassword: true });
    expect(sent()?.connection.password).toBeUndefined();
  });

  test("a Redis that had none is not saved with a field left empty once the switch is off", async () => {
    const { sent } = setupEdit(storedRedis(false));
    const user = userEvent.setup();
    await user.click(await screen.findByRole("switch", { name: /^This Redis has no password/ }));
    expect(screen.getByText(/This connection was saved without a password/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    // The server has a password now, which is a connection that is guarded as ever: the word, or a checked certificate.
    await user.type(screen.getByLabelText(/^Password/), "now-it-has");
    expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
    await user.click(screen.getByRole("switch", { name: /Send the password to a server that was not verified/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ password: "now-it-has", passwordToUnverifiedServer: true });
    expect(sent()?.connection).not.toHaveProperty("noPassword");
  });

  test("an edit never takes a stored password away unless the switch is turned on, and then says so", async () => {
    const { sent } = setupEdit(storedRedis(true));
    const user = userEvent.setup();
    const word = await screen.findByRole("switch", { name: /^This Redis has no password/ });
    expect(word).not.toBeChecked();
    expect(screen.getByText("Leave empty to keep the stored password.")).toBeInTheDocument();
    await user.click(word);
    expect(screen.getByText("The stored password is removed when you save.")).toBeInTheDocument();
    await user.click(word);
    expect(screen.queryByText("The stored password is removed when you save.")).not.toBeInTheDocument();
    // Left as it is, the password is kept: nothing was sent about it.
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).not.toHaveProperty("noPassword");
    expect(sent()?.connection.password).toBeUndefined();
  });

  test("a stored password goes when the switch is on and the form is saved", async () => {
    const { sent } = setupEdit(storedRedis(true));
    const user = userEvent.setup();
    await user.click(await screen.findByRole("switch", { name: /^This Redis has no password/ }));
    await user.click(screen.getByRole("button", { name: "Save" }));
    await waitFor(() => expect(sent()).not.toBeNull());
    expect(sent()?.connection).toMatchObject({ noPassword: true });
    expect(sent()?.connection.password).toBeUndefined();
  });

  test("an unreadable PostgreSQL row without any stored text asks for the password and does not say it had none", async () => {
    const stored = database();
    setupEdit({
      ...stored,
      connection: { ...stored.connection!, hasPassword: false, passwordUnreadable: true },
    } as ReturnType<typeof storedRedis>);
    expect(await screen.findByText(/Hypatia can no longer read the stored password/)).toBeInTheDocument();
    expect(screen.queryByText(/This connection was saved without a password/)).not.toBeInTheDocument();
    expect(screen.queryByRole("switch", { name: /^This Redis has no password/ })).not.toBeInTheDocument();
  });

  test("an unreadable Redis row is not taken for one saved without a password", async () => {
    const redis = storedRedis(false);
    setupEdit({ ...redis, connection: { ...redis.connection, passwordUnreadable: true } });
    expect(await screen.findByText(/Hypatia can no longer read the stored password/)).toBeInTheDocument();
    expect(screen.queryByText(/This connection was saved without a password/)).not.toBeInTheDocument();
    expect(await screen.findByRole("switch", { name: /^This Redis has no password/ })).not.toBeChecked();
  });
});
