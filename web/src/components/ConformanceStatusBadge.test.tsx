import { afterEach, describe, expect, test } from "vitest";
import i18n from "../i18n";
import { renderWithProviders, screen } from "../test/render";
import ConformanceStatusBadge from "./ConformanceStatusBadge";

afterEach(async () => {
  await i18n.changeLanguage("en");
});

describe("ConformanceStatusBadge", () => {
  test.each([
    ["COMPLIANT", "Compliant", "teal"],
    ["NON_COMPLIANT", "Non-compliant", "red"],
    ["STALE", "Stale", "orange"],
  ] as const)("%s is a %s chip in %s", (status, label, color) => {
    renderWithProviders(<ConformanceStatusBadge status={status} />);
    const chip = screen.getByText(label).closest("[class*='Badge-root']") as HTMLElement;
    expect(chip.getAttribute("style")).toContain(`--mantine-color-${color}-light`);
  });

  test.each([
    ["COMPLIANT", "Zgodna"],
    ["NON_COMPLIANT", "Niezgodna"],
    ["STALE", "Nieaktualna"],
  ] as const)("%s reads %s in Polish", async (status, label) => {
    await i18n.changeLanguage("pl");
    renderWithProviders(<ConformanceStatusBadge status={status} />);
    expect(screen.getByText(label)).toBeInTheDocument();
  });
});
