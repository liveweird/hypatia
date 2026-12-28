import { MantineProvider } from "@mantine/core";
import { render, screen, waitFor } from "@testing-library/react";
import { describe, expect, test, vi } from "vitest";
import { ApiError } from "../api/http";
import { classificationRef } from "../test/databaseFixtures";
import { theme } from "../theme";
import LineageExemptionModal from "./LineageExemptionModal";

const idle = { isError: false, isPending: false, error: null, mutate: vi.fn() };

function Dialog({ opened }: { opened: boolean }) {
  return (
    // Not the providers of the other tests: there a modal closes at once, and what it shows as it fades could not be seen.
    <MantineProvider theme={theme}>
      <LineageExemptionModal
        opened={opened}
        classification={classificationRef()}
        fromId={12}
        toId={32}
        from="orders.customer_id"
        to="order_totals.customer_id"
        save={idle as unknown as Parameters<typeof LineageExemptionModal>[0]["save"]}
        errorMessage={() => ""}
        onClose={() => {}}
        onDone={() => {}}
      />
    </MantineProvider>
  );
}

describe("LineageExemptionModal", () => {
  test("a busy database leaves the keyboard on Save, a decision that was made already on Cancel", async () => {
    const failed = (body: unknown) => ({ ...idle, isError: true, error: new ApiError(409, body) });
    const show = (save: ReturnType<typeof failed>) =>
      render(
        <MantineProvider theme={theme}>
          <LineageExemptionModal
            opened
            classification={classificationRef()}
            fromId={12}
            toId={32}
            from="orders.customer_id"
            to="order_totals.customer_id"
            save={save as unknown as Parameters<typeof LineageExemptionModal>[0]["save"]}
            errorMessage={() => ""}
            onClose={() => {}}
            onDone={() => {}}
          />
        </MantineProvider>,
      );
    const busy = show(failed({ type: "urn:hypatia:database-busy", databases: ["billing"] }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Save" })).toHaveFocus());
    busy.unmount();
    show(failed({ title: "Conflict" }));
    await waitFor(() => expect(screen.getByRole("button", { name: "Cancel" })).toHaveFocus());
  });

  test("keeps what it asks while it fades out", async () => {
    const { rerender } = render(<Dialog opened />);
    expect(await screen.findByRole("textbox", { name: "Why (optional)" })).toBeInTheDocument();
    rerender(<Dialog opened={false} />);
    expect(screen.getByRole("textbox", { name: "Why (optional)" })).toBeInTheDocument();
  });
});
