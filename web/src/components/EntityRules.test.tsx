import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import EntityRules from "./EntityRules";
import {
  conformanceAttestation,
  conformanceLatest,
  conformanceRule,
  conformanceRunnerResult,
  entityConformanceRow,
  pageOf,
} from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import i18n from "../i18n";

const toast = vi.hoisted(() => vi.fn());
vi.mock("../utils/toast", () => ({ showSuccessToast: toast }));

const ROUTE = "/api/v1/entities/5/conformance";

function serve(respond: (url: string) => Response | Promise<Response>) {
  const fetchStub = mockFetch([{ match: ROUTE, respond }]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

describe("EntityRules", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(async () => {
    vi.unstubAllGlobals();
    localStorage.clear();
    toast.mockClear();
    await i18n.changeLanguage("en");
  });

  test("a NOT_APPLICABLE row shows its status, the verdict and a freshness line like any decisive result (A-CR-1)", async () => {
    serve(() =>
      jsonResponse(
        200,
        pageOf([
          entityConformanceRow({
            key: "ADR-0042",
            status: "NOT_APPLICABLE",
            mode: "AUTOMATED",
            latest: conformanceLatest({ verdict: "NOT_APPLICABLE", reporter: "anubis" }),
            freshUntil: Date.parse("2099-01-01T00:00:00Z"),
            message: "The check does not apply: no web module",
          }),
        ]),
      ),
    );
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

    const table = await screen.findByRole("table", { name: "Rules" });
    const row = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
    expect(within(row).getAllByText("Not applicable").length).toBeGreaterThan(0);
    expect(within(row).getByText(/Fresh until/)).toBeInTheDocument();
    expect(within(row).queryByText(/Stale since|overdue/)).not.toBeInTheDocument();
  });

  test("one row per rule: the key links to its page, the status chip, the mode and the link out to the ADR", async () => {
    const fetchStub = serve(() =>
      jsonResponse(
        200,
        pageOf([
          entityConformanceRow({ key: "ADR-0042", status: "ADOPTING", mode: "AUTOMATED" }),
          entityConformanceRow({
            key: "ADR-0007",
            name: "Use TLS everywhere",
            url: "https://hammurabi.example/adr/7",
            status: "UNKNOWN",
            mode: "MANUAL",
          }),
        ]),
      ),
    );
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

    const table = await screen.findByRole("table", { name: "Rules" });
    const adopting = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
    expect(within(adopting).getByRole("link", { name: "ADR-0042" })).toHaveAttribute("href", "/ontology/conformance/ADR-0042");
    expect(within(adopting).getByText("Adopting")).toBeInTheDocument();
    expect(within(adopting).getByText("Automated")).toBeInTheDocument();
    expect(within(adopting).getByRole("link", { name: "Open ADR (hammurabi.example): ADR-0042, opens in a new tab" })).toHaveAttribute(
      "href",
      "https://hammurabi.example/adr/42",
    );
    const unknown = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
    expect(within(unknown).getByText("Use TLS everywhere")).toBeInTheDocument();
    expect(within(unknown).getByText("Unknown")).toBeInTheDocument();
    expect(within(unknown).getByText("Manual review")).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith(`${ROUTE}?page=1&pageSize=10`, expect.anything());
  });

  test("a rule whose newest runner result was discounted carries the badge; the others do not", async () => {
    serve(() =>
      jsonResponse(
        200,
        pageOf([
          entityConformanceRow({ key: "ADR-0042", discounted: true }),
          entityConformanceRow({ key: "ADR-0007", name: "Use TLS everywhere", discounted: null }),
        ]),
      ),
    );
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

    const table = await screen.findByRole("table", { name: "Rules" });
    const flagged = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
    expect(within(flagged).getByText("Discounted result ignored")).toBeInTheDocument();
    const plain = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
    expect(within(plain).queryByText("Discounted result ignored")).not.toBeInTheDocument();
  });

  test("an entity in no scope shows the empty note", async () => {
    serve(() => jsonResponse(200, pageOf([])));
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
    expect(await screen.findByText("No ADR rule applies to this entity.")).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("a failed load is a red alert, never the empty note", async () => {
    serve(() => jsonResponse(500, { title: "x", status: 500 }));
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
    expect(await screen.findByText("Failed to load the rules")).toBeInTheDocument();
    expect(screen.queryByText("No ADR rule applies to this entity.")).not.toBeInTheDocument();
  });

  test("pages past ten rules", async () => {
    const user = userEvent.setup();
    const fetchStub = serve((url) => {
      const page = Number(new URL(url, "http://x").searchParams.get("page"));
      return jsonResponse(
        200,
        pageOf([entityConformanceRow({ key: page === 2 ? "ADR-0011" : "ADR-0001" })], { page, pageSize: 10, total: 11 }),
      );
    });
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
    await screen.findByRole("link", { name: "ADR-0001" });

    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByRole("link", { name: "ADR-0011" })).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith(`${ROUTE}?page=2&pageSize=10`, expect.anything());
  });

  test("the query sits inside the entities prefix, so an entity save or sync refreshes it", async () => {
    serve(() => jsonResponse(200, pageOf([entityConformanceRow()])));
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />, { queryClient });
    await screen.findByRole("link", { name: "ADR-0042" });

    expect(queryClient.getQueryCache().find({ queryKey: ["entities", "conformance", 5, 1] })).toBeDefined();
    await queryClient.invalidateQueries({ queryKey: ["entities"] });
    await waitFor(() => expect(globalThis.fetch).toHaveBeenCalledTimes(2));
  });

  describe("waivers and overrides (2.42.0)", () => {
    const WAIVER = {
      waiverId: 7,
      until: "2026-03-13",
      reason: "Migrating off the legacy gateway.",
      approvedBy: "Grace Hopper",
      url: "https://hammurabi.example/waivers/7",
    };

    afterEach(() => {
      vi.useRealTimers();
    });

    test("an EXEMPT row carries its waiver note, with no due or freshness line; other rows have none", async () => {
      vi.useFakeTimers({ toFake: ["Date"] });
      vi.setSystemTime(Date.parse("2026-03-10T08:00:00Z"));
      serve(() =>
        jsonResponse(
          200,
          pageOf([
            entityConformanceRow({ key: "ADR-0042", status: "EXEMPT", mode: "AUTOMATED", waiver: WAIVER }),
            entityConformanceRow({ key: "ADR-0011", status: "ADOPTING" }),
          ]),
        ),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      const table = await screen.findByRole("table", { name: "Rules" });
      const exempt = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
      expect(within(exempt).getByText("Exempt")).toBeInTheDocument();
      expect(within(exempt).getByText("Waived until Mar 13, 2026")).toBeInTheDocument();
      expect(within(exempt).getByText("3 days left")).toBeInTheDocument();
      expect(within(exempt).getByText("Migrating off the legacy gateway.")).toBeInTheDocument();
      expect(within(exempt).getByText("Approved by")).toHaveTextContent("Approved by Grace Hopper");
      expect(within(exempt).getByRole("link", { name: /Open waiver \(hammurabi\.example\)/ })).toBeInTheDocument();
      expect(within(exempt).queryByText(/Fresh until|Stale since|due/)).not.toBeInTheDocument();
      const other = within(table).getByRole("link", { name: "ADR-0011" }).closest("tr")!;
      expect(within(other).queryByText(/Waived until/)).not.toBeInTheDocument();
    });

    test("Attest on an overridden row shows the override's instructions, on a plain row the rule's", async () => {
      const user = userEvent.setup();
      const rule = conformanceRule({
        key: "ADR-0007",
        enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "The rule's own text." }, complyBy: null },
        overrides: [
          {
            entity: { blueprint: "service", identifier: "checkout" },
            mode: "MANUAL",
            automated: null,
            manual: { cadenceDays: 14, instructions: "Checkout needs the fortnightly export." },
          },
        ],
      });
      let overridden = true;
      vi.stubGlobal(
        "fetch",
        mockFetch([
          {
            match: ROUTE,
            respond: () => jsonResponse(200, pageOf([entityConformanceRow({ key: "ADR-0007", mode: "MANUAL", overridden, dueOn: "2099-01-01" })])),
          },
          { match: "/api/v1/entities/5/conformance/ADR-0007/attestations", respond: { status: 200, body: pageOf([]) } },
          { match: "/api/v1/conformance/rules/ADR-0007", respond: { status: 200, body: rule } },
        ]),
      );
      const { unmount } = renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="Checkout" />);
      await user.click(await screen.findByRole("button", { name: "Attest ADR-0007" }));
      const region = await screen.findByRole("region", { name: "Review instructions" });
      expect(await within(region).findByText("Checkout needs the fortnightly export.")).toBeInTheDocument();
      expect(screen.queryByText("The rule's own text.")).not.toBeInTheDocument();
      unmount();

      overridden = false;
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="Checkout" />);
      await user.click(await screen.findByRole("button", { name: "Attest ADR-0007" }));
      expect(await screen.findByText("The rule's own text.")).toBeInTheDocument();
    });
  });

  describe("result history (2.46.0)", () => {
    const RESULTS = "/api/v1/entities/5/conformance/ADR-0042/results";

    test("only AUTOMATED rows offer Result history; it opens the runner results dialog and returns focus to its button", async () => {
      const user = userEvent.setup();
      const fetchStub = mockFetch([
        {
          match: ROUTE,
          respond: () =>
            jsonResponse(
              200,
              pageOf([
                entityConformanceRow({ key: "ADR-0042", mode: "AUTOMATED" }),
                entityConformanceRow({ key: "ADR-0007", mode: "MANUAL" }),
              ]),
            ),
        },
        {
          match: RESULTS,
          respond: () => jsonResponse(200, pageOf([conformanceRunnerResult({ id: 1, runId: "run-seen", reporter: "ci-archunit" })])),
        },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      const table = await screen.findByRole("table", { name: "Rules" });
      const manual = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
      expect(within(manual).queryByRole("button", { name: /^Result history/ })).not.toBeInTheDocument();
      await user.click(within(table).getByRole("button", { name: "Result history ADR-0042" }));

      const dialog = await screen.findByRole("dialog", { name: "Result history ADR-0042" });
      expect(await within(dialog).findByText("run-seen")).toBeInTheDocument();
      await user.keyboard("{Escape}");
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      await waitFor(() => expect(screen.getByRole("button", { name: "Result history ADR-0042" })).toHaveFocus());
    });
  });

  describe("review and attest (2.40.0)", () => {
    const MANUAL_RULE = conformanceRule({
      key: "ADR-0007",
      enforcement: { mode: "MANUAL", automated: null, manual: { cadenceDays: 90, instructions: "Look at it." }, complyBy: null },
    });
    const ATTESTATIONS = "/api/v1/entities/5/conformance/ADR-0007/attestations";

    afterEach(() => {
      vi.useRealTimers();
    });

    function serveWithAttest(rows: () => unknown, post: () => Response) {
      const fetchStub = mockFetch([
        { match: ROUTE, respond: () => jsonResponse(200, rows()) },
        { method: "POST", match: ATTESTATIONS, respond: post },
        { match: ATTESTATIONS, respond: { status: 200, body: pageOf([]) } },
        { match: "/api/v1/conformance/rules/ADR-0007", respond: { status: 200, body: MANUAL_RULE } },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      return fetchStub;
    }

    test("the Review column shows a MANUAL row's newest attestation and due text; only MANUAL rows offer Attest, named by the key", async () => {
      vi.useFakeTimers({ toFake: ["Date"] });
      vi.setSystemTime(Date.parse("2026-03-10T08:00:00Z"));
      const due = "2026-03-14";
      serve(() =>
        jsonResponse(
          200,
          pageOf([
            entityConformanceRow({ key: "ADR-0042", mode: "AUTOMATED" }),
            entityConformanceRow({
              key: "ADR-0007",
              mode: "MANUAL",
              status: "COMPLIANT",
              latest: conformanceLatest({ reporter: "Grace Hopper", evidenceUrl: "https://ev.example.com/a" }),
              dueOn: due,
            }),
          ]),
        ),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      const table = await screen.findByRole("table", { name: "Rules" });
      expect(within(table).getByRole("columnheader", { name: "Review" })).toBeInTheDocument();
      const manual = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
      expect(within(manual).getByText("Passed")).toBeInTheDocument();
      expect(within(manual).getByText(/by Grace Hopper/)).toBeInTheDocument();
      expect(within(manual).getByRole("link", { name: "Evidence (ev.example.com), opens in a new tab" })).toBeInTheDocument();
      expect(within(manual).getByText("Review due in 4 days")).toBeInTheDocument();
      expect(within(manual).getByRole("button", { name: "Attest ADR-0007" })).toBeInTheDocument();
      const automated = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
      expect(within(automated).queryByRole("button", { name: /^Attest/ })).not.toBeInTheDocument();
    });

    test("Attest opens the dialog for that rule; a recorded review closes it and refetches the rows and nothing else of the entity", async () => {
      const user = userEvent.setup();
      let manualRow = entityConformanceRow({ key: "ADR-0007", mode: "MANUAL", status: "UNKNOWN", dueOn: "2099-01-01" });
      const fetchStub = serveWithAttest(
        () => pageOf([manualRow]),
        () => {
          manualRow = { ...manualRow, status: "COMPLIANT", latest: conformanceLatest() };
          return jsonResponse(201, conformanceAttestation());
        },
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      await user.click(await screen.findByRole("button", { name: "Attest ADR-0007" }));
      const dialog = await screen.findByRole("dialog", { name: "Attest ADR-0007" });
      await user.click(within(dialog).getByRole("radio", { name: /^Passes/ }));
      await user.click(within(dialog).getByRole("textbox", { name: /Note/ }));
      await user.paste("Looks right.");
      await user.click(within(dialog).getByRole("button", { name: "Submit review" }));

      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      // Focus returns to the row's own Attest button, never the page body.
      await waitFor(() => expect(screen.getByRole("button", { name: "Attest ADR-0007" })).toHaveFocus());
      expect(await screen.findByText("Compliant")).toBeInTheDocument();
      expect(screen.getByText("Passed")).toBeInTheDocument();
      const urls = fetchStub.mock.calls.map((call) => String(call[0]).split("?")[0]);
      expect(urls.filter((url) => url === ROUTE)).toHaveLength(2);
      expect(urls.some((url) => url === "/api/v1/entities/5")).toBe(false);
    });

    test("a refused review keeps the dialog and its inline error open while the rows refresh underneath", async () => {
      const user = userEvent.setup();
      let rows = pageOf([entityConformanceRow({ key: "ADR-0007", mode: "MANUAL", status: "UNKNOWN", dueOn: "2099-01-01" })]);
      serveWithAttest(
        () => rows,
        () => {
          // The rule went inactive: the next read of the rows no longer has it.
          rows = pageOf([]);
          return jsonResponse(409, { title: "Conflict", status: 409 });
        },
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      await user.click(await screen.findByRole("button", { name: "Attest ADR-0007" }));
      const dialog = await screen.findByRole("dialog", { name: "Attest ADR-0007" });
      await user.click(within(dialog).getByRole("radio", { name: /^Fails/ }));
      await user.click(within(dialog).getByRole("textbox", { name: /Note/ }));
      await user.paste("Nope.");
      await user.click(within(dialog).getByRole("button", { name: "Submit review" }));

      expect(await within(dialog).findByRole("alert")).toHaveTextContent("can no longer be attested");
      expect(await screen.findByText("No ADR rule applies to this entity.")).toBeInTheDocument();
      expect(screen.getByRole("dialog", { name: "Attest ADR-0007" })).toBeInTheDocument();

      // The row (and its button) is gone: closing puts focus on the Rules section, not the body.
      await user.click(within(dialog).getByRole("button", { name: "Cancel" }));
      await waitFor(() => expect(screen.queryByRole("dialog")).not.toBeInTheDocument());
      await waitFor(() => expect(screen.getByRole("group", { name: "Rules" })).toHaveFocus());
    });
  });

  describe("re-check (2.41.0)", () => {
    const RECHECK = "/api/v1/entities/5/conformance/ADR-0042/recheck";
    const NOW = Date.parse("2026-03-10T08:00:00Z");

    function serveRecheck(post: () => Response, initial = entityConformanceRow({ key: "ADR-0042", mode: "AUTOMATED" })) {
      let row = initial;
      const fetchStub = mockFetch([
        { match: ROUTE, respond: () => jsonResponse(200, pageOf([row])) },
        {
          method: "POST",
          match: RECHECK,
          respond: () => {
            const response = post();
            if (response.status === 200) row = { ...row, recheckRequestedAt: NOW };
            return response;
          },
        },
      ]);
      vi.stubGlobal("fetch", fetchStub);
      return fetchStub;
    }

    test("an AUTOMATED row offers a re-check button named by its key and never Attest; a MANUAL row keeps Attest and gets no re-check", async () => {
      serve(() =>
        jsonResponse(
          200,
          pageOf([
            entityConformanceRow({ key: "ADR-0042", mode: "AUTOMATED" }),
            entityConformanceRow({ key: "ADR-0007", mode: "MANUAL", dueOn: "2099-01-01" }),
          ]),
        ),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      const table = await screen.findByRole("table", { name: "Rules" });
      const automated = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
      expect(within(automated).getByRole("button", { name: "Request re-check ADR-0042" })).toHaveTextContent("Request re-check");
      expect(within(automated).queryByRole("button", { name: /Attest/ })).not.toBeInTheDocument();
      const manual = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
      expect(within(manual).getByRole("button", { name: "Attest ADR-0007" })).toBeInTheDocument();
      expect(within(manual).queryByRole("button", { name: /re-check/i })).not.toBeInTheDocument();
    });

    test("the AUTOMATED row shows the result of the runner, its freshness and message in the Review cell", async () => {
      serve(() =>
        jsonResponse(
          200,
          pageOf([
            entityConformanceRow({
              status: "COMPLIANT",
              latest: conformanceLatest({ reporter: "runner-ci", checkedAt: Date.now() - 3_600_000 }),
              freshUntil: Date.now() + 86_400_000,
              message: "all 12 checks passed",
            }),
          ]),
        ),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
      expect(await screen.findByText("Passed")).toBeInTheDocument();
      expect(screen.getByText(/by runner-ci/)).toBeInTheDocument();
      expect(screen.getByText(/^Fresh until /)).toBeInTheDocument();
      expect(screen.getByText("all 12 checks passed")).toBeInTheDocument();
    });

    test("a pending request replaces the button with its time", async () => {
      serve(() => jsonResponse(200, pageOf([entityConformanceRow({ recheckRequestedAt: Date.now() - 5 * 60_000 })])));
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
      expect(await screen.findByText("Re-check requested 5 minutes ago")).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /re-check/i })).not.toBeInTheDocument();
    });

    test("requesting posts bodyless, toasts, refreshes exactly the entity's conformance rows, shows the pending text and focuses the section", async () => {
      const user = userEvent.setup();
      const fetchStub = serveRecheck(() => jsonResponse(200, { recheckRequestedAt: NOW }));
      const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
      const invalidate = vi.spyOn(queryClient, "invalidateQueries");
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />, { queryClient });

      await user.click(await screen.findByRole("button", { name: "Request re-check ADR-0042" }));

      expect(await screen.findByText(/^Re-check requested /)).toBeInTheDocument();
      expect(screen.queryByRole("button", { name: /re-check/i })).not.toBeInTheDocument();
      expect(toast).toHaveBeenCalledWith("Re-check requested");
      expect(invalidate).toHaveBeenCalledTimes(1);
      expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities", "conformance", 5] });
      const post = fetchStub.mock.calls.find(([, init]) => init?.method === "POST");
      expect(post?.[0]).toBe(RECHECK);
      expect(post?.[1]?.body).toBeUndefined();
      const urls = fetchStub.mock.calls.map((call) => String(call[0]).split("?")[0]);
      expect(urls.filter((url) => url === ROUTE)).toHaveLength(2);
      expect(urls.some((url) => url === "/api/v1/entities/5")).toBe(false);
      await waitFor(() => expect(screen.getByRole("group", { name: "Rules" })).toHaveFocus());
    });

    test.each([
      [404, "no longer exists, or ADR conformance is switched off"],
      [409, "the rule is not checked automatically"],
      [429, "Too many requests"],
      [500, "(status 500)"],
    ])("a %i refusal is an inline red alert, no toast, and the row stays for a retry", async (status, message) => {
      const user = userEvent.setup();
      serveRecheck(() => jsonResponse(status, { title: "x", status }));
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      await user.click(await screen.findByRole("button", { name: "Request re-check ADR-0042" }));

      expect(await screen.findByRole("alert")).toHaveTextContent(message);
      expect(toast).not.toHaveBeenCalled();
      await waitFor(() => expect(screen.getByRole("button", { name: "Request re-check ADR-0042" })).toBeEnabled());
    });

    test("a refusal that removes the row keeps its alert (held outside the list) and focuses the section", async () => {
      const user = userEvent.setup();
      let rows = pageOf([entityConformanceRow({ key: "ADR-0042", mode: "AUTOMATED" })]);
      vi.stubGlobal(
        "fetch",
        mockFetch([
          { match: ROUTE, respond: () => jsonResponse(200, rows) },
          {
            method: "POST",
            match: RECHECK,
            respond: () => {
              rows = pageOf([]);
              return jsonResponse(409, { title: "Conflict", status: 409 });
            },
          },
        ]),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      await user.click(await screen.findByRole("button", { name: "Request re-check ADR-0042" }));

      expect(await screen.findByText("No ADR rule applies to this entity.")).toBeInTheDocument();
      expect(screen.getByRole("alert")).toHaveTextContent("the rule is not checked automatically");
      await waitFor(() => expect(screen.getByRole("group", { name: "Rules" })).toHaveFocus());
    });

    test("a new attempt clears the previous refusal", async () => {
      const user = userEvent.setup();
      let answer = 429;
      serveRecheck(() =>
        answer === 200 ? jsonResponse(200, { recheckRequestedAt: NOW }) : jsonResponse(answer, { title: "x", status: answer }),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);

      await user.click(await screen.findByRole("button", { name: "Request re-check ADR-0042" }));
      expect(await screen.findByRole("alert")).toHaveTextContent("Too many requests");
      answer = 200;
      await user.click(await screen.findByRole("button", { name: "Request re-check ADR-0042" }));
      await waitFor(() => expect(screen.queryByRole("alert")).not.toBeInTheDocument());
    });

    test("the button, its name and the pending text read in Polish", async () => {
      await i18n.changeLanguage("pl");
      serve(() =>
        jsonResponse(
          200,
          pageOf([
            entityConformanceRow({ key: "ADR-0042" }),
            entityConformanceRow({ key: "ADR-0043", recheckRequestedAt: Date.now() - 60_000 }),
          ]),
        ),
      );
      renderWithProviders(<EntityRules entityId={5} blueprint="service" identifier="checkout" />);
      expect(await screen.findByRole("button", { name: "Poproś o ponowne sprawdzenie: ADR-0042" })).toHaveTextContent(
        "Poproś o ponowne sprawdzenie",
      );
      expect(screen.getByText(/^Ponowne sprawdzenie zlecono /)).toBeInTheDocument();
    });
  });
});
