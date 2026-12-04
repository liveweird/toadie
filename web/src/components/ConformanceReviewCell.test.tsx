import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import i18n from "../i18n";
import { conformanceLatest } from "../test/fixtures";
import { renderWithProviders, screen } from "../test/render";
import ConformanceReviewCell from "./ConformanceReviewCell";

const NOW = Date.parse("2026-03-10T08:00:00Z");

describe("ConformanceReviewCell", () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(NOW);
  });
  afterEach(async () => {
    vi.useRealTimers();
    await i18n.changeLanguage("en");
  });

  test("an AUTOMATED row (no review, no due date) is a dash", () => {
    renderWithProviders(<ConformanceReviewCell latest={null} dueOn={null} status="UNKNOWN" />);
    expect(screen.getByText("—")).toBeInTheDocument();
  });

  test("a discounted result adds a gray badge that explains itself, on top of whatever else the cell holds", () => {
    renderWithProviders(<ConformanceReviewCell latest={null} dueOn={null} status="UNKNOWN" mode="AUTOMATED" discounted />);
    const badge = screen.getByText("Discounted result ignored");
    expect(badge.closest("[title]")).toHaveAttribute("title", expect.stringContaining("discounted"));
    expect(screen.getByText("Not checked yet")).toBeInTheDocument();
  });

  test("without the discounted flag no badge is drawn", () => {
    renderWithProviders(<ConformanceReviewCell latest={null} dueOn={null} status="UNKNOWN" mode="AUTOMATED" />);
    expect(screen.queryByText("Discounted result ignored")).not.toBeInTheDocument();
  });

  test("a never-reviewed MANUAL row says so and when the first review is due", () => {
    renderWithProviders(<ConformanceReviewCell latest={null} dueOn="2026-03-20" status="UNKNOWN" />);
    expect(screen.getByText("Not reviewed yet")).toBeInTheDocument();
    expect(screen.getByText("Review due in 10 days")).toBeInTheDocument();
  });

  test("the verdict, the reporter, the relative time and the due text", () => {
    renderWithProviders(
      <ConformanceReviewCell
        latest={conformanceLatest({ verdict: "FAIL", reporter: "Grace Hopper", checkedAt: NOW - 3 * 24 * 60 * 60 * 1000 })}
        dueOn="2026-03-11"
        status="NON_COMPLIANT"
      />,
    );
    expect(screen.getByText("Failed")).toBeInTheDocument();
    expect(screen.getByText("by Grace Hopper, 3 days ago")).toBeInTheDocument();
    expect(screen.getByText("Review due in 1 day")).toBeInTheDocument();
  });

  test("a STALE chip never sits beside 'due today'", () => {
    renderWithProviders(<ConformanceReviewCell latest={conformanceLatest()} dueOn="2026-03-10" status="STALE" />);
    expect(screen.getByText("Review overdue")).toBeInTheDocument();
    expect(screen.queryByText("Review due today")).not.toBeInTheDocument();
  });

  describe("an AUTOMATED row (2.41.0)", () => {
    const FRESH = NOW + 5 * 24 * 60 * 60 * 1000;

    test("without a result it reads 'Not checked yet', not a dash", () => {
      renderWithProviders(<ConformanceReviewCell latest={null} dueOn={null} status="UNKNOWN" mode="AUTOMATED" />);
      expect(screen.getByText("Not checked yet")).toBeInTheDocument();
      expect(screen.queryByText("—")).not.toBeInTheDocument();
      expect(screen.queryByText("Not reviewed yet")).not.toBeInTheDocument();
    });

    test.each([
      ["PASS", "Passed", "teal"],
      ["FAIL", "Failed", "red"],
      ["ERROR", "Check error", "orange"],
    ] as const)("a %s result is a %s chip in %s, by the runner's name", (verdict, label, color) => {
      renderWithProviders(
        <ConformanceReviewCell
          latest={conformanceLatest({ verdict, reporter: "runner-ci", checkedAt: NOW - 60 * 60 * 1000 })}
          dueOn={null}
          status="COMPLIANT"
          mode="AUTOMATED"
        />,
      );
      const chip = screen.getByText(label).closest("[class*='Badge-root']") as HTMLElement;
      expect(chip.getAttribute("style")).toContain(`--mantine-color-${color}-light`);
      expect(screen.getByText("by runner-ci, 1 hour ago")).toBeInTheDocument();
    });

    test("a fresh row says when it stays fresh until, a STALE one since when — chosen by the status", () => {
      const { unmount } = renderWithProviders(
        <ConformanceReviewCell latest={conformanceLatest()} status="COMPLIANT" mode="AUTOMATED" freshUntil={FRESH} />,
      );
      expect(screen.getByText(/^Fresh until /)).toBeInTheDocument();
      expect(screen.queryByText(/^Stale since /)).not.toBeInTheDocument();
      unmount();

      renderWithProviders(<ConformanceReviewCell latest={conformanceLatest()} status="STALE" mode="AUTOMATED" freshUntil={NOW - 1} />);
      expect(screen.getByText(/^Stale since /)).toBeInTheDocument();
      expect(screen.queryByText(/^Fresh until /)).not.toBeInTheDocument();
    });

    test("an ERROR-only row has no freshness line; the runner's message is shown as plain pre-wrapped text", () => {
      renderWithProviders(
        <ConformanceReviewCell
          latest={conformanceLatest({ verdict: "ERROR" })}
          status="UNKNOWN"
          mode="AUTOMATED"
          freshUntil={null}
          message={"timeout talking to <b>CI</b>\nsecond line $t(common.action.cancel)"}
        />,
      );
      expect(screen.queryByText(/Fresh until|Stale since/)).not.toBeInTheDocument();
      const message = screen.getByText(/timeout talking to/);
      expect(message.textContent).toBe("timeout talking to <b>CI</b>\nsecond line $t(common.action.cancel)");
      expect(message).toHaveStyle({ whiteSpace: "pre-wrap" });
      expect(document.querySelector("b")).toBeNull();
    });

    test("an unknown verdict reads as itself in a gray chip", () => {
      renderWithProviders(
        <ConformanceReviewCell latest={conformanceLatest({ verdict: "SKIPPED" as never })} status="UNKNOWN" mode="AUTOMATED" />,
      );
      const chip = screen.getByText("SKIPPED").closest("[class*='Badge-root']") as HTMLElement;
      expect(chip.getAttribute("style")).toContain("--mantine-color-gray-light");
    });

    test("in Polish: 'Not checked yet' and the ERROR chip with its fresh line", async () => {
      await i18n.changeLanguage("pl");
      const { unmount } = renderWithProviders(<ConformanceReviewCell latest={null} status="UNKNOWN" mode="AUTOMATED" />);
      expect(screen.getByText("Jeszcze nie sprawdzano")).toBeInTheDocument();
      unmount();
      renderWithProviders(
        <ConformanceReviewCell latest={conformanceLatest({ verdict: "ERROR" })} status="COMPLIANT" mode="AUTOMATED" freshUntil={FRESH} />,
      );
      expect(screen.getByText("Błąd sprawdzenia")).toBeInTheDocument();
      expect(screen.getByText(/^Aktualne do /)).toBeInTheDocument();
    });

    test("in Polish: a STALE row reads 'Nieaktualne od'", async () => {
      await i18n.changeLanguage("pl");
      renderWithProviders(<ConformanceReviewCell latest={conformanceLatest()} status="STALE" mode="AUTOMATED" freshUntil={NOW - 1} />);
      expect(screen.getByText(/^Nieaktualne od /)).toBeInTheDocument();
    });
  });

  test("the evidence is an https anchor with a fixed label and the host, never the raw address", () => {
    renderWithProviders(
      <ConformanceReviewCell
        latest={conformanceLatest({ evidenceUrl: "https://docs.example.com/runbooks/42?section=long-and-private" })}
        dueOn="2026-04-01"
        status="COMPLIANT"
      />,
    );
    const link = screen.getByRole("link", { name: "Evidence (docs.example.com), opens in a new tab" });
    expect(link).toHaveAttribute("href", "https://docs.example.com/runbooks/42?section=long-and-private");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
    expect(link).toHaveTextContent("Evidence (docs.example.com)");
    expect(screen.queryByText(/section=long-and-private/)).not.toBeInTheDocument();
  });

  test.each(["http://docs.example.com/x", "javascript:alert(1)", "https://user:secret@docs.example.com/x", "not a url"])(
    "a non-https or credentialed evidence address (%s) is no link and not shown",
    (evidenceUrl) => {
      renderWithProviders(<ConformanceReviewCell latest={conformanceLatest({ evidenceUrl })} dueOn="2026-04-01" status="COMPLIANT" />);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
      expect(screen.queryByText(/secret|alert|not a url/)).not.toBeInTheDocument();
    },
  );

  test("the reporter and the note are plain text, the note pre-wrapped — markup in them stays text", () => {
    renderWithProviders(
      <ConformanceReviewCell
        latest={conformanceLatest({ reporter: "<img src=x onerror=alert(1)>" })}
        note={"line one\n<b>bold</b>"}
      />,
    );
    expect(screen.getByText(/<img src=x onerror=alert\(1\)>/)).toBeInTheDocument();
    const note = screen.getByText(/line one/);
    expect(note.textContent).toBe("line one\n<b>bold</b>");
    expect(note).toHaveStyle({ whiteSpace: "pre-wrap" });
    expect(document.querySelector("img, b")).toBeNull();
  });

  test("a reporter that spells a translation reference stays literal text, never a nested translation", () => {
    renderWithProviders(<ConformanceReviewCell latest={conformanceLatest({ reporter: "$t(common.action.cancel)" })} dueOn="2026-04-01" status="COMPLIANT" />);
    expect(screen.getByText(/by \$t\(common\.action\.cancel\),/)).toBeInTheDocument();
    expect(screen.queryByText(/Cancel/)).not.toBeInTheDocument();
  });

  test("the evidence link's accessible name starts with its visible text (WCAG 2.5.3)", () => {
    renderWithProviders(<ConformanceReviewCell latest={conformanceLatest({ evidenceUrl: "https://docs.example.com/x" })} dueOn="2026-04-01" status="COMPLIANT" />);
    const link = screen.getByRole("link");
    expect(link.getAttribute("aria-label")!.startsWith(link.textContent!)).toBe(true);
  });
});
