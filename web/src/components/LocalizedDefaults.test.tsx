import { afterEach, describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, screen } from "@testing-library/react";
import { Drawer, Modal } from "@mantine/core";
import i18n from "../i18n";
import { renderWithProviders } from "../test/render";

afterEach(async () => {
  await act(() => i18n.changeLanguage("en"));
});

function Surfaces() {
  return (
    <>
      <Modal opened onClose={() => undefined} title="A modal">
        body
      </Modal>
      <Drawer opened onClose={() => undefined} title="A drawer">
        body
      </Drawer>
    </>
  );
}

describe("LocalizedDefaults", () => {
  test("the close button of every modal and drawer has a name, and it follows the language", async () => {
    renderWithProviders(<Surfaces />);
    const named = (name: string) =>
      [screen.getByRole("dialog", { name: "A modal" }), screen.getByRole("dialog", { name: "A drawer" })].map((dialog) =>
        dialog.querySelector(`button[aria-label="${name}"]`),
      );
    expect(named("Close").every(Boolean)).toBe(true);

    await act(() => i18n.changeLanguage("pl"));
    expect(named("Zamknij").every(Boolean)).toBe(true);
    expect(named("Close").some(Boolean)).toBe(false);
  });

  test("a close button named this way closes its dialog", async () => {
    let opened = true;
    renderWithProviders(
      <Modal opened={opened} onClose={() => (opened = false)} title="A modal">
        body
      </Modal>,
    );
    await userEvent.setup().click(screen.getByRole("button", { name: "Close" }));
    expect(opened).toBe(false);
  });
});
