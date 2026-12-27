import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MantineProvider } from "@mantine/core";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import KeyAccessModal from "./KeyAccessModal";
import type { IntegrationClient } from "../api/integrationClients";
import { useModalTarget } from "../hooks/useModalTarget";
import { jsonResponse } from "../test/http";
import { theme } from "../theme";

const KEY: IntegrationClient = {
  id: 1,
  name: "agent",
  createdAt: 1_700_000_000_000,
  createdByName: "Ada Admin",
  revoked: false,
  scope: "read",
  seesAll: true,
  seesDatabaseIds: [],
  changesAll: true,
  changesDatabaseIds: [],
  accessRevision: 0,
};

function Opener() {
  const editing = useModalTarget<IntegrationClient>();
  return (
    <>
      <button type="button" onClick={() => editing.open(KEY)}>
        open
      </button>
      <KeyAccessModal
        opened={editing.opened}
        opening={editing.opening}
        client={editing.target}
        onClose={editing.close}
        onDead={() => undefined}
      />
    </>
  );
}

afterEach(() => vi.unstubAllGlobals());

describe("the dialog of a key's access", () => {
  // The one test with the closing animation left on: what it is about happens while the dialog fades out.
  test("opened again before it has faded out, shows the key as it is and not the draft that was cancelled", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation(() => Promise.resolve(jsonResponse(200, { items: [], page: 1, pageSize: 100, total: 0 }))));
    const user = userEvent.setup();
    render(
      <MantineProvider theme={theme}>
        <QueryClientProvider client={new QueryClient()}>
          <Opener />
        </QueryClientProvider>
      </MantineProvider>,
    );
    await user.click(screen.getByRole("button", { name: "open" }));
    const dialog = await screen.findByRole("dialog");
    await user.click(within(dialog).getByRole("radio", { name: "Only the chosen databases" }));
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));

    fireEvent.click(screen.getByText("open"));

    const again = await screen.findByRole("dialog");
    await waitFor(() => expect(within(again).getByRole("radio", { name: "All databases, new ones too" })).toBeChecked());
    // Let the fading end, so that no timer of it outlives the test.
    await user.click(within(again).getByRole("button", { name: "Cancel" }));
    await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
  });
});
