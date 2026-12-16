import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { waitFor } from "@testing-library/react";
import DatabaseSchemaSelects from "./DatabaseSchemaSelects";
import { page, ref } from "../test/assetFixtures";
import { database } from "../test/databaseFixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

function setup({ databases = [database()], schemas = [ref({ id: 5, kind: "SCHEMA", name: "public", path: "billing.public" })], total }: { databases?: ReturnType<typeof database>[]; schemas?: ReturnType<typeof ref>[]; total?: number } = {}) {
  vi.stubGlobal(
    "fetch",
    mockFetch([
      { match: /\/api\/v1\/assets\?.*kind=SCHEMA/, respond: () => jsonResponse(200, page(schemas)) },
      { match: "/api/v1/databases", respond: () => jsonResponse(200, { ...page(databases), total: total ?? databases.length }) },
    ]),
  );
  const onDatabaseChange = vi.fn();
  const onSchemaChange = vi.fn();
  const show = (databaseId: number | null, schemaId: number | null) =>
    renderWithProviders(
      <DatabaseSchemaSelects databaseId={databaseId} schemaId={schemaId} onDatabaseChange={onDatabaseChange} onSchemaChange={onSchemaChange} />,
    );
  return { onDatabaseChange, onSchemaChange, show };
}

describe("DatabaseSchemaSelects: a remembered choice that is no longer there", () => {
  beforeEach(() => {
    localStorage.setItem("hypatia.auth.token", "fake-token");
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("a database that is not in the loaded options is dropped", async () => {
    const { show, onDatabaseChange } = setup();
    show(99, null);
    await waitFor(() => expect(onDatabaseChange).toHaveBeenCalledWith(null));
    expect(onDatabaseChange).toHaveBeenCalledTimes(1);
  });

  test("a database that is there stays, and nothing is dropped while the options are on their way", async () => {
    const { show, onDatabaseChange, onSchemaChange } = setup();
    show(1, null);
    expect(onDatabaseChange).not.toHaveBeenCalled();
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onDatabaseChange).not.toHaveBeenCalled();
    expect(onSchemaChange).not.toHaveBeenCalled();
  });

  test("a database beyond the options that were loaded is not taken for a gone one", async () => {
    const { show, onDatabaseChange } = setup({ total: 250 });
    show(99, null);
    await waitFor(() => expect(vi.mocked(fetch)).toHaveBeenCalled());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onDatabaseChange).not.toHaveBeenCalled();
  });

  test("a schema that its database no longer has is dropped, and one that it has stays", async () => {
    const { show, onSchemaChange, onDatabaseChange } = setup();
    show(1, 77);
    await waitFor(() => expect(onSchemaChange).toHaveBeenCalledWith(null));
    expect(onDatabaseChange).not.toHaveBeenCalled();
    onSchemaChange.mockClear();
    show(1, 5);
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(onSchemaChange).not.toHaveBeenCalled();
  });
});
