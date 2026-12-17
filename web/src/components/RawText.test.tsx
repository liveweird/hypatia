import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import RawText from "./RawText";
import { renderWithProviders, screen } from "../test/render";

// What a copy of the text would carry: the text itself, not the marks (CSS content) and not the toggle beside it. The provider puts
// Mantine's style element beside the component, so the component is the last element.
const textOf = (container: HTMLElement) => container.lastElementChild?.firstElementChild?.textContent ?? "";
const NOT_COPIED = { userSelect: "none" };

describe("RawText", () => {
  test("shows Markdown as the characters it is made of, nothing rendered and nothing hidden", () => {
    const text = "[hidden]: https://example.com/phish\n**bold** <b>tag</b> [a link][hidden]";
    const { container } = renderWithProviders(<RawText text={text} />);
    expect(textOf(container)).toBe(text);
    expect(container.querySelector("a, strong, b")).toBeNull();
  });

  test("marks the characters that draw nothing, with their code points, and does not emit them", () => {
    const { container } = renderWithProviders(<RawText text={"pay\u200Cment\u202Eok"} />);
    const mark = screen.getByRole("img", { name: "Invisible format character U+200C" });
    expect(mark).toHaveAttribute("title", "Invisible format character U+200C");
    expect(mark).toHaveAttribute("data-code", "U+200C");
    expect(screen.getByRole("img", { name: "Invisible format character U+202E" })).toHaveAttribute("data-code", "U+202E");
    expect(textOf(container)).not.toMatch(/[\u200C\u202E]/);
  });

  test("copying the text copies neither the marks nor the toggle, and no line break comes with them", () => {
    const { container } = renderWithProviders(<RawText text={`pay\u200Cment ${"x".repeat(300)}`} />);
    // The code point is CSS content (theme.module.css), so there is no text of it to select; the line stays one line.
    expect(screen.getByRole("img", { name: /U\+200C/ })).toBeEmptyDOMElement();
    expect(textOf(container)).toBe(`payment ${"x".repeat(271)}`);
    expect(textOf(container)).not.toMatch(/U\+|Show all|…|\n/);
    expect(screen.getByRole("button", { name: /Show all/ })).toHaveStyle(NOT_COPIED);
    expect(screen.getByText("…")).toHaveStyle(NOT_COPIED);
  });

  test("a control character is named as one", () => {
    renderWithProviders(<RawText text={"a\u0007b"} />);
    expect(screen.getByRole("img", { name: "Control character U+0007" })).toHaveAttribute("title", "Control character U+0007");
  });

  test("a short text has no button", () => {
    renderWithProviders(<RawText text="Short and sweet" />);
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  test("a long text is cut, says how much more there is, and opens in place", async () => {
    const user = userEvent.setup();
    const tail = "END-OF-TEXT";
    const text = `${"word ".repeat(100)}${tail}`;
    const { container } = renderWithProviders(<RawText text={text} />);
    expect(textOf(container)).not.toContain(tail);
    const more = screen.getByRole("button", { name: /Show all \(\d+ more characters\)/ });
    expect(more).toHaveAttribute("aria-expanded", "false");
    await user.click(more);
    expect(textOf(container)).toBe(text);
    expect(screen.getByRole("button", { name: "Show less" })).toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show less" }));
    expect(textOf(container)).not.toContain(tail);
  });

  test("one toggle keeps the focus and says whether the text is open", async () => {
    const user = userEvent.setup();
    renderWithProviders(<RawText text={"word ".repeat(100)} />);
    const toggle = screen.getByRole("button", { name: /Show all/ });
    expect(screen.getAllByRole("button")).toHaveLength(1);
    toggle.focus();
    await user.keyboard("{Enter}");
    // The same button, opened, still focused: a keyboard user is not thrown back to the top of the page.
    const opened = screen.getByRole("button", { name: "Show less" });
    expect(opened).toBe(toggle);
    expect(opened).toHaveFocus();
    expect(opened).toHaveAttribute("aria-expanded", "true");
    expect(screen.getAllByRole("button")).toHaveLength(1);
    await user.keyboard("{Enter}");
    expect(screen.getByRole("button", { name: /Show all/ })).toBe(toggle);
    expect(toggle).toHaveFocus();
    expect(toggle).toHaveAttribute("aria-expanded", "false");
  });

  test("a text of many short lines is cut as well, and one hidden character does not hide the rest", async () => {
    const user = userEvent.setup();
    renderWithProviders(<RawText text={"1\n2\n3\n4\n5\n6\n7\u200Dz"} />);
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: /Show all/ }));
    expect(screen.getByRole("img", { name: /U\+200D/ })).toBeInTheDocument();
  });

  test("the count of characters left out is a single character when one is", () => {
    renderWithProviders(<RawText text={`${"x".repeat(280)}y`} />);
    expect(screen.getByRole("button", { name: "Show all (1 more character)" })).toBeInTheDocument();
  });
});
