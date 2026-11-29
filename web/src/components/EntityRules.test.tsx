import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import EntityRules from "./EntityRules";
import { conformanceAttestation, conformanceLatest, conformanceRule, entityConformanceRow, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";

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

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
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
    renderWithProviders(<EntityRules entityId={5} />);

    const table = await screen.findByRole("table", { name: "Rules" });
    const adopting = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
    expect(within(adopting).getByRole("link", { name: "ADR-0042" })).toHaveAttribute("href", "/ontology/conformance/ADR-0042");
    expect(within(adopting).getByText("Adopting")).toBeInTheDocument();
    expect(within(adopting).getByText("Automated")).toBeInTheDocument();
    expect(within(adopting).getByRole("link", { name: "Open ADR-0042 in a new tab" })).toHaveAttribute(
      "href",
      "https://hammurabi.example/adr/42",
    );
    const unknown = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
    expect(within(unknown).getByText("Use TLS everywhere")).toBeInTheDocument();
    expect(within(unknown).getByText("Unknown")).toBeInTheDocument();
    expect(within(unknown).getByText("Manual review")).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith(`${ROUTE}?page=1&pageSize=10`, expect.anything());
  });

  test("an entity in no scope shows the empty note", async () => {
    serve(() => jsonResponse(200, pageOf([])));
    renderWithProviders(<EntityRules entityId={5} />);
    expect(await screen.findByText("No ADR rule applies to this entity.")).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("a failed load is a red alert, never the empty note", async () => {
    serve(() => jsonResponse(500, { title: "x", status: 500 }));
    renderWithProviders(<EntityRules entityId={5} />);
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
    renderWithProviders(<EntityRules entityId={5} />);
    await screen.findByRole("link", { name: "ADR-0001" });

    await user.click(screen.getByRole("button", { name: "2" }));
    expect(await screen.findByRole("link", { name: "ADR-0011" })).toBeInTheDocument();
    expect(fetchStub).toHaveBeenCalledWith(`${ROUTE}?page=2&pageSize=10`, expect.anything());
  });

  test("the query sits inside the entities prefix, so an entity save or sync refreshes it", async () => {
    serve(() => jsonResponse(200, pageOf([entityConformanceRow()])));
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(<EntityRules entityId={5} />, { queryClient });
    await screen.findByRole("link", { name: "ADR-0042" });

    expect(queryClient.getQueryCache().find({ queryKey: ["entities", "conformance", 5, 1] })).toBeDefined();
    await queryClient.invalidateQueries({ queryKey: ["entities"] });
    await waitFor(() => expect(globalThis.fetch).toHaveBeenCalledTimes(2));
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
      renderWithProviders(<EntityRules entityId={5} />);

      const table = await screen.findByRole("table", { name: "Rules" });
      expect(within(table).getByRole("columnheader", { name: "Review" })).toBeInTheDocument();
      const manual = within(table).getByRole("link", { name: "ADR-0007" }).closest("tr")!;
      expect(within(manual).getByText("Passed")).toBeInTheDocument();
      expect(within(manual).getByText(/by Grace Hopper/)).toBeInTheDocument();
      expect(within(manual).getByRole("link", { name: "Evidence (ev.example.com), opens in a new tab" })).toBeInTheDocument();
      expect(within(manual).getByText("Review due in 4 days")).toBeInTheDocument();
      expect(within(manual).getByRole("button", { name: "Attest ADR-0007" })).toBeInTheDocument();
      const automated = within(table).getByRole("link", { name: "ADR-0042" }).closest("tr")!;
      expect(within(automated).queryByRole("button")).not.toBeInTheDocument();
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
      renderWithProviders(<EntityRules entityId={5} />);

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
      renderWithProviders(<EntityRules entityId={5} />);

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
});
