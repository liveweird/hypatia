import { MantineProvider } from "@mantine/core";
import { render, screen } from "@testing-library/react";
import { describe, expect, test, vi } from "vitest";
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
  test("keeps what it asks while it fades out", async () => {
    const { rerender } = render(<Dialog opened />);
    expect(await screen.findByRole("textbox", { name: "Why (optional)" })).toBeInTheDocument();
    rerender(<Dialog opened={false} />);
    expect(screen.getByRole("textbox", { name: "Why (optional)" })).toBeInTheDocument();
  });
});
