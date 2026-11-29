import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor, within } from "@testing-library/react";
import { QueryClient } from "@tanstack/react-query";
import EntityRules from "./EntityRules";
import { entityConformanceRow, pageOf } from "../test/fixtures";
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
});
