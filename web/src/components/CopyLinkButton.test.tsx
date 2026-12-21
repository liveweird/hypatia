import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import CopyLinkButton from "./CopyLinkButton";
import type { ViewLink } from "../hooks/useViewFilters";
import { renderWithProviders, screen } from "../test/render";

const link = (href: string): ViewLink => ({ href, note: false, dismissNote: () => undefined });
const A = "http://localhost/tables?databaseId=1";
const B = "http://localhost/tables?databaseId=2";
const clipboard = (writeText: (text: string) => Promise<void>) => Object.defineProperty(navigator, "clipboard", { configurable: true, value: { writeText } });

describe("CopyLinkButton", () => {
  afterEach(() => Object.defineProperty(navigator, "clipboard", { configurable: true, value: undefined }));

  test("copies the address and says so in a polite region", async () => {
    const user = userEvent.setup();
    const write = vi.fn(async () => undefined);
    clipboard(write);
    renderWithProviders(<CopyLinkButton link={link(A)} />);
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    expect(write).toHaveBeenCalledWith(A);
    expect((await screen.findByText("Link copied")).closest("[aria-live]")).toHaveAttribute("aria-live", "polite");
  });

  test("every press is announced again: the message is a new one in the region", async () => {
    const user = userEvent.setup();
    clipboard(vi.fn(async () => undefined));
    renderWithProviders(<CopyLinkButton link={link(A)} />);
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    const first = await screen.findByText("Link copied");
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    const second = await screen.findByText("Link copied");
    // The same words in the same node would be read once: a live region announces what is added to it.
    expect(second).not.toBe(first);
    expect(first.isConnected).toBe(false);
  });

  test("what was said belongs to the address it was said of: another one says nothing, and coming back does not bring it back", async () => {
    const user = userEvent.setup();
    clipboard(vi.fn(async () => undefined));
    const view = renderWithProviders(<CopyLinkButton link={link(A)} />);
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    await screen.findByText("Link copied");
    view.rerender(<CopyLinkButton link={link(B)} />);
    expect(screen.queryByText("Link copied")).not.toBeInTheDocument();
    view.rerender(<CopyLinkButton link={link(A)} />);
    expect(screen.queryByText("Link copied")).not.toBeInTheDocument();
  });

  test("a refused clipboard offers the address in a field, which goes with the address too", async () => {
    const user = userEvent.setup();
    clipboard(vi.fn(async () => Promise.reject(new Error("denied"))));
    const view = renderWithProviders(<CopyLinkButton link={link(A)} />);
    await user.click(screen.getByRole("button", { name: "Copy link" }));
    expect(await screen.findByRole("textbox", { name: "Link to this view" })).toHaveValue(A);
    view.rerender(<CopyLinkButton link={link(B)} />);
    expect(screen.queryByRole("textbox", { name: "Link to this view" })).not.toBeInTheDocument();
    view.rerender(<CopyLinkButton link={link(A)} />);
    expect(screen.queryByRole("textbox", { name: "Link to this view" })).not.toBeInTheDocument();
  });
});
