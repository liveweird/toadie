import { describe, expect, test } from "vitest";
import userEvent from "@testing-library/user-event";
import ScopeHealthBadge from "./ScopeHealthBadge";
import { renderWithProviders, screen } from "../test/render";

describe("ScopeHealthBadge", () => {
  test("null is a healthy teal chip with nothing to focus", () => {
    renderWithProviders(<ScopeHealthBadge code={null} />);
    expect(screen.getByText("Healthy").closest("[class*='Badge-root']")).not.toHaveAttribute("tabindex");
  });

  test("a health code is a focusable chip whose explanation opens on keyboard focus", async () => {
    const user = userEvent.setup();
    renderWithProviders(<ScopeHealthBadge code="SCOPE_EMPTY" />);
    const chip = screen.getByText("Scope empty").closest("[class*='Badge-root']") as HTMLElement;
    expect(chip).toHaveAttribute("tabindex", "0");
    await user.tab();
    expect(chip).toHaveFocus();
    expect(await screen.findByText(/No entity is in the rule's scope/)).toBeInTheDocument();
  });

  test("a code this build does not know shows itself, with no tooltip to reach", () => {
    renderWithProviders(<ScopeHealthBadge code="SCOPE_FUTURE" />);
    expect(screen.getByText("SCOPE_FUTURE").closest("[class*='Badge-root']")).not.toHaveAttribute("tabindex");
  });
});
