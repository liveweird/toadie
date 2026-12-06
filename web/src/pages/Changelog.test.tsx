import { afterEach, describe, expect, test } from "vitest";
import { screen } from "@testing-library/react";
import Changelog from "./Changelog";
import { CHANGELOG } from "../changelog/entries";
import { APP_VERSION } from "../changelog/version";
import i18n from "../i18n";
import { renderWithProviders } from "../test/render";

const STORAGE_KEY = "toadie.changelog";

describe("Changelog page", () => {
  afterEach(async () => {
    await i18n.changeLanguage("en");
  });

  test("renders one timeline entry per release with version and date", () => {
    const { container } = renderWithProviders(<Changelog />);
    // One pass over the DOM, counting elements by their normalised text the way getByText
    // matches them. A getByText per release made ~330 full-DOM scans, which sat near the
    // 5 s timeout on CI (3.9 s on master as of 2026-12-06).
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
    // Plain-text runs from the newest and oldest entries (markdown splits formatted text).
    expect(screen.getByText("Saving with findings, and this very page.")).toBeInTheDocument();
    expect(screen.getByText("The skeleton.")).toBeInTheDocument();
  });

  test("shows the Polish bodies when the UI language is Polish", async () => {
    await i18n.changeLanguage("pl");
    renderWithProviders(<Changelog />);
    expect(screen.getByRole("heading", { level: 2, name: "Historia zmian" })).toBeInTheDocument();
    expect(screen.getByText("Wizualny edytor katalogu.")).toBeInTheDocument();
    expect(screen.queryByText("The skeleton.")).not.toBeInTheDocument();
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
