import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import TimeAgo from "./TimeAgo";
import { renderWithProviders, screen } from "../test/render";
import { formatDateTime } from "../utils/relativeTime";

const AT = Date.now() - 3 * 24 * 60 * 60 * 1000;

describe("TimeAgo", () => {
  test("is a time element: the relative text on the page, the exact moment machine-readable and as its title", () => {
    renderWithProviders(<TimeAgo at={AT} />);
    const time = screen.getByText("3 days ago");
    expect(time.tagName).toBe("TIME");
    expect(time).toHaveAttribute("datetime", new Date(AT).toISOString());
    expect(time).toHaveAttribute("title", formatDateTime(AT, "en"));
  });

  test("the exact time is the description of the text, so a screen reader can read it", () => {
    renderWithProviders(<TimeAgo at={AT} />);
    expect(screen.getByText("3 days ago")).toHaveAccessibleDescription(formatDateTime(AT, "en"));
  });

  test("takes no tab stop, however many of them a list holds", async () => {
    const user = userEvent.setup();
    renderWithProviders(
      <>
        <TimeAgo at={AT} />
        <TimeAgo at={AT - 1000} />
      </>,
    );
    await user.tab();
    expect(document.body).toHaveFocus();
  });
});
