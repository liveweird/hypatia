import { describe, expect, test } from "vitest";
import { Alert, Badge } from "@mantine/core";
import { CLASSIFICATION_COLORS } from "./api/classifications";
import HintedBadge from "./components/HintedBadge";
import { renderWithProviders, screen } from "./test/render";

// The test DOM computes no colours: what is judged here is which rule a badge gets. The contrast is measured in
// `e2e/tests/accessibility.spec.ts`.
const badgeColour = (label: string) => screen.getByText(label).closest<HTMLElement>(".mantine-Badge-root")!.style.getPropertyValue("--badge-color");
const GRAYS = ["gray", "dark"];

describe("the text colours of the theme", () => {
  test("a badge of any colour is darkened in the light scheme, and an outlined one reads as a light one in the dark scheme", () => {
    renderWithProviders(
      <>
        {CLASSIFICATION_COLORS.map((color) => (
          <div key={color}>
            <Badge color={color}>{`${color} light`}</Badge>
            <HintedBadge color={color} variant="outline" label={`${color} outline`} hint="why" />
          </div>
        ))}
      </>,
    );
    for (const color of CLASSIFICATION_COLORS.filter((c) => !GRAYS.includes(c))) {
      const expected = `light-dark(color-mix(in srgb, var(--mantine-color-${color}-9), black 30%), var(--mantine-color-${color}-light-color))`;
      expect(badgeColour(`${color} light`), color).toBe(expected);
      expect(badgeColour(`${color} outline`), color).toBe(expected);
    }
    expect(badgeColour("gray light")).toBe("var(--mantine-color-gray-light-color)");
    expect(badgeColour("gray outline")).toBe("var(--mantine-color-gray-outline)");
    expect(badgeColour("dark light")).toBe("var(--mantine-color-dark-light-color)");
    expect(badgeColour("dark outline")).toBe("light-dark(var(--mantine-color-dark-outline), var(--mantine-color-dark-light-color))");
    const border = (label: string) => screen.getByText(label).closest<HTMLElement>(".mantine-Badge-root")!.style.getPropertyValue("--badge-bd");
    expect(border("dark outline")).toContain("currentColor");
    expect(border("red outline")).toContain("var(--mantine-color-red-outline)");
  });

  test("a filled badge and one without a colour keep the theme's own", () => {
    renderWithProviders(
      <>
        <Badge color="red" variant="filled">
          filled
        </Badge>
        <Badge>brand</Badge>
      </>,
    );
    expect(badgeColour("filled")).toBe("var(--mantine-color-white)");
    expect(badgeColour("brand")).toBe("var(--mantine-color-hypatia-light-color)");
  });

  test("the title of an alert has the same colours, whether or not its variant is written out", () => {
    renderWithProviders(
      <>
        <Alert color="orange" title="written" variant="light" />
        <Alert color="orange" title="default" />
        <Alert color="gray" title="gray" variant="light" />
      </>,
    );
    const colour = (title: string) => screen.getByText(title).closest<HTMLElement>(".mantine-Alert-root")!.style.getPropertyValue("--alert-color");
    expect(colour("written")).toContain("var(--mantine-color-orange-9), black 30%");
    expect(colour("default")).toBe(colour("written"));
    expect(colour("gray")).toBe("var(--mantine-color-gray-light-color)");
  });
});
