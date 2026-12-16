import { afterEach, describe, expect, test } from "vitest";
import { screen } from "@testing-library/react";
import Changelog from "./Changelog";
import { CHANGELOG } from "../changelog/entries";
import { APP_VERSION } from "../changelog/version";
import i18n from "../i18n";
import { renderWithProviders } from "../test/render";

const STORAGE_KEY = "hypatia.changelog";

describe("Changelog page", () => {
  afterEach(async () => {
    await i18n.changeLanguage("en");
  });

  test("renders one timeline entry per release with version and date", () => {
    const { container } = renderWithProviders(<Changelog />);
    // One pass over the DOM, counting elements by their normalised text the way getByText
    // matches them (a getByText per release does a full-DOM scan each, which adds up as the
    // changelog grows).
    const byText = new Map<string, number>();
    for (const element of container.querySelectorAll("*")) {
      const text = (element.textContent ?? "").replace(/\s+/g, " ").trim();
      byText.set(text, (byText.get(text) ?? 0) + 1);
    }
    for (const entry of CHANGELOG) {
      expect(byText.get(`v${entry.version}`), `v${entry.version}`).toBe(1);
      expect(byText.get(entry.date) ?? 0, entry.date).toBeGreaterThanOrEqual(1);
    }
  });

  test("shows the English bodies by default", () => {
    renderWithProviders(<Changelog />);
    expect(screen.getByRole("heading", { level: 2, name: "Changelog" })).toBeInTheDocument();
    // The bold lead of the entry (markdown splits formatted text into runs).
    expect(screen.getByText("The first version of Hypatia")).toBeInTheDocument();
  });

  test("shows the Polish bodies when the UI language is Polish", async () => {
    await i18n.changeLanguage("pl");
    renderWithProviders(<Changelog />);
    expect(screen.getByRole("heading", { level: 2, name: "Historia zmian" })).toBeInTheDocument();
    expect(screen.getByText("Pierwsza wersja Hypatii")).toBeInTheDocument();
    expect(screen.queryByText("The first version of Hypatia")).not.toBeInTheDocument();
  });

  test("marks the current version as seen on mount", () => {
    expect(localStorage.getItem(STORAGE_KEY)).toBeNull();
    renderWithProviders(<Changelog />);
    expect(JSON.parse(localStorage.getItem(STORAGE_KEY)!)).toEqual({ seenVersion: APP_VERSION });
  });

  test("tolerates corrupt stored state and still marks seen", () => {
    localStorage.setItem(STORAGE_KEY, "{not valid json");
    renderWithProviders(<Changelog />);
    expect(JSON.parse(localStorage.getItem(STORAGE_KEY)!)).toEqual({ seenVersion: APP_VERSION });
  });
});
