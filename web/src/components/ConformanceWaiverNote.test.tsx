import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, test, vi } from "vitest";
import i18n from "../i18n";
import { renderWithProviders, screen } from "../test/render";
import ConformanceWaiverNote from "./ConformanceWaiverNote";

const NOW = Date.parse("2026-03-10T08:00:00Z");

const WAIVER = {
  waiverId: 7,
  until: "2026-03-13",
  reason: "Migrating off the legacy gateway.\n<b>not markdown</b> **x**",
  approvedBy: "Grace Hopper",
  url: "https://hammurabi.example/waivers/7?token=secret",
};

describe("ConformanceWaiverNote", () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ["Date"] });
    vi.setSystemTime(NOW);
  });
  afterEach(async () => {
    vi.useRealTimers();
    await i18n.changeLanguage("en");
  });

  test("the date, the days left, the reason, the approver and a link that shows only its host", () => {
    renderWithProviders(<ConformanceWaiverNote waiver={WAIVER} />);
    expect(screen.getByText("Waived until Mar 13, 2026")).toBeInTheDocument();
    expect(screen.getByText("3 days left")).toBeInTheDocument();
    expect(screen.getByText("Approved by")).toHaveTextContent("Approved by Grace Hopper");
    const reason = screen.getByText(/Migrating off the legacy gateway/);
    expect(reason.textContent).toBe(WAIVER.reason);
    expect(reason.parentElement).toHaveStyle({ whiteSpace: "pre-wrap" });
    expect(reason.querySelector("b")).toBeNull();

    const link = screen.getByRole("link", { name: "Open waiver (hammurabi.example), opens in a new tab" });
    expect(link).toHaveAttribute("href", WAIVER.url);
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
    expect(link).toHaveTextContent("Open waiver (hammurabi.example)");
    // The raw address is never printed.
    expect(screen.queryByText(/token=secret/)).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain("/waivers/7");
  });

  test("one day left reads singular, and the last day reads 'ends today' (never a negative count)", () => {
    const { unmount } = renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until: "2026-03-11" }} />);
    expect(screen.getByText("1 day left")).toBeInTheDocument();
    unmount();
    renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until: "2026-03-10" }} />);
    expect(screen.getByText("ends today")).toBeInTheDocument();
    expect(screen.queryByText(/days? left/)).not.toBeInTheDocument();
  });

  test("a viewer's clock past the last day shows the date only", () => {
    renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until: "2026-03-01" }} />);
    expect(screen.getByText("Waived until Mar 1, 2026")).toBeInTheDocument();
    expect(screen.queryByText(/left|today/)).not.toBeInTheDocument();
  });

  test.each([
    ["a scheme without slashes", "https:foo"],
    ["another scheme", "javascript:alert(1)"],
    ["credentials", "https://user:pw@hammurabi.example/w"],
    ["leading invisible text", "​https://hammurabi.example/w"],
    ["not an address", "see the wiki"],
  ])("%s gets no link and the text is not printed", (_name, url) => {
    renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, url }} />);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(document.body.textContent).not.toContain(url);
    expect(screen.getByText("Approved by")).toBeInTheDocument();
  });

  test("a plain http address still links, with its host", () => {
    renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, url: "http://hammurabi.local:8080/w/7" }} />);
    expect(screen.getByRole("link", { name: /Open waiver \(hammurabi\.local:8080\)/ })).toHaveAttribute("href", "http://hammurabi.local:8080/w/7");
  });

  test("Polish: the date, the approver and the one/few/many/other day counts", async () => {
    await i18n.changeLanguage("pl");
    const counts: [string, string][] = [
      ["2026-03-11", "został 1 dzień"],
      ["2026-03-12", "zostały 2 dni"],
      ["2026-03-15", "zostało 5 dni"],
      ["2026-03-10", "kończy się dziś"],
    ];
    for (const [until, text] of counts) {
      const { unmount } = renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until }} />);
      expect(screen.getByText(text)).toBeInTheDocument();
      unmount();
    }
    renderWithProviders(<ConformanceWaiverNote waiver={WAIVER} />);
    expect(screen.getByText(/^Zwolnienie do /)).toBeInTheDocument();
    expect(screen.getByText("Zatwierdził/a:")).toHaveTextContent("Zatwierdził/a: Grace Hopper");
    expect(screen.getByRole("link", { name: "Otwórz zwolnienie (hammurabi.example), otwiera się w nowej karcie" })).toBeInTheDocument();
  });

  test("the reason and the approver sit in their own bidi isolates, so a U+202E cannot reorder the translated words", () => {
    const hostile = { ...WAIVER, reason: "ok \u202egnirts", approvedBy: "\u202eGrace" };
    renderWithProviders(<ConformanceWaiverNote waiver={hostile} />);
    const approver = screen.getByText("Approved by").querySelector("bdi");
    expect(approver?.textContent).toBe(hostile.approvedBy);
    expect(screen.getByText(/ok /).tagName).toBe("BDI");
    expect(screen.getByText(/ok /).textContent).toBe(hostile.reason);
  });

  // `until` is a UTC date: the viewer's own zone must never move the line or the day count. These two run with
  // `TZ=America/Los_Angeles` (UTC-8 in March, 7 hours behind from the 8th), where a local-time reading of the date or
  // of "today" lands on the neighbouring day.
  describe("in a UTC-8 viewer's time zone", () => {
    let savedTz: string | undefined;
    beforeAll(() => {
      savedTz = process.env.TZ;
      process.env.TZ = "America/Los_Angeles";
    });
    afterAll(() => {
      if (savedTz === undefined) delete process.env.TZ;
      else process.env.TZ = savedTz;
    });

    test("the zone is really in force for this test", () => {
      expect(new Date("2026-03-10T00:30:00Z").getHours()).not.toBe(0);
    });

    test("late on the last day (UTC) it still ends today", () => {
      vi.setSystemTime(Date.parse("2026-03-10T23:30:00Z"));
      renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until: "2026-03-10" }} />);
      expect(screen.getByText("Waived until Mar 10, 2026")).toBeInTheDocument();
      expect(screen.getByText("ends today")).toBeInTheDocument();
    });

    test("half an hour into the next UTC day there is no hint, and the date does not shift", () => {
      vi.setSystemTime(Date.parse("2026-03-11T00:30:00Z"));
      renderWithProviders(<ConformanceWaiverNote waiver={{ ...WAIVER, until: "2026-03-10" }} />);
      expect(screen.getByText("Waived until Mar 10, 2026")).toBeInTheDocument();
      expect(screen.queryByText(/ends today|left/)).not.toBeInTheDocument();
    });
  });
});
