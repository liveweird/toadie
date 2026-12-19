import { describe, expect, test } from "vitest";
import { screen } from "@testing-library/react";
import ReviewStatusIcon from "./ReviewStatusIcon";
import { renderWithProviders } from "../test/render";

describe("ReviewStatusIcon", () => {
  test("renders nothing while the review is current or the status is unknown", () => {
    const { container, rerender } = renderWithProviders(<ReviewStatusIcon status="CURRENT" lastReviewedAt={1_700_000_000_000} />);
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
    expect(container.querySelector("svg")).toBeNull();
    rerender(<ReviewStatusIcon status={undefined} />);
    expect(screen.queryByRole("img")).not.toBeInTheDocument();
    expect(container.querySelector("svg")).toBeNull();
  });

  test("a due review is a named clock, an overdue one a different shape with its own name", () => {
    const { container, rerender } = renderWithProviders(<ReviewStatusIcon status="DUE" />);
    expect(screen.getByRole("img", { name: "Review due" })).toHaveAttribute("data-review-status", "DUE");
    const due = container.querySelector("svg")!.getAttribute("class");
    expect(due).toContain("tabler-icon-clock");
    expect(due).not.toContain("clock-exclamation");

    rerender(<ReviewStatusIcon status="OVERDUE" />);
    expect(screen.getByRole("img", { name: "Review overdue" })).toHaveAttribute("data-review-status", "OVERDUE");
    // Not colour alone: the overdue marker is another glyph (a clock with an exclamation mark).
    expect(container.querySelector("svg")!.getAttribute("class")).toContain("tabler-icon-clock-exclamation");
  });

  test("the accessible name states when the entity was last reviewed where it is known", () => {
    renderWithProviders(<ReviewStatusIcon status="OVERDUE" lastReviewedAt={Date.UTC(2026, 0, 15, 12, 0)} />);
    const icon = screen.getByRole("img", { name: /^Review overdue — last reviewed / });
    expect(icon.getAttribute("aria-label")).toMatch(/2026/);
  });

  test("a never-reviewed row (0) names only the state", () => {
    renderWithProviders(<ReviewStatusIcon status="DUE" lastReviewedAt={0} />);
    expect(screen.getByRole("img", { name: "Review due" })).toBeInTheDocument();
  });
});
