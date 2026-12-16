import { describe, expect, test } from "vitest";
import MarkedName from "./MarkedName";
import MarkedText from "./MarkedText";
import { renderWithProviders, screen } from "../test/render";

describe("MarkedText", () => {
  test("shows a character that draws nothing as a mark that has a name and no text of its own", () => {
    const { container } = renderWithProviders(<MarkedText text={"a‮b"} />);
    const mark = screen.getByRole("img", { name: "Invisible format character U+202E" });
    expect(mark).toHaveAttribute("data-code", "U+202E");
    expect(mark).toBeEmptyDOMElement();
    expect(container.textContent).not.toContain("‮");
  });

  test("keeps a text as it is, and breaks only where it is told to", () => {
    const { container, rerender } = renderWithProviders(
      <p>
        <MarkedText text="a_b.c" />
      </p>,
    );
    expect(container.querySelector("wbr")).toBeNull();
    rerender(
      <p>
        <MarkedText text="a_b.c" breaks />
      </p>,
    );
    expect(container.querySelectorAll("wbr")).toHaveLength(2);
    expect(container.querySelector("p")?.textContent).toBe("a_b.c");
  });
});

describe("MarkedName", () => {
  test("is isolated from the text around it, marks its hidden characters, and breaks after a dot or an underscore", () => {
    const { container } = renderWithProviders(
      <p>
        before <MarkedName text={"pay⁦roll.v_2"} /> after
      </p>,
    );
    const name = container.querySelector("bdi")!;
    expect(name).not.toBeNull();
    expect(name.querySelector('[role="img"]')).toHaveAttribute("data-code", "U+2066");
    expect(name.querySelectorAll("wbr")).toHaveLength(2);
    expect(name.textContent).toBe("payroll.v_2");
  });
});
