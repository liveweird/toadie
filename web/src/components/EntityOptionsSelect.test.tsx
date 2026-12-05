import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import { useForm } from "@mantine/form";
import { QueryClient } from "@tanstack/react-query";
import EntityOptionsSelect from "./EntityOptionsSelect";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

type FetchMock = ReturnType<typeof vi.fn>;

type Row = { id: number; identifier: string; title: string };

/** Answers every list call with the rows whose identifier/title contain `q` (the server's rule),
 *  `total` overridable to model a target pool larger than the page. */
function serveEntities(mockFetch: FetchMock, rows: Row[], total?: number) {
  mockFetch.mockImplementation((url: string) => {
    const q = (new URL(url, "http://test").searchParams.get("q") ?? "").toLowerCase();
    const items = rows.filter((r) => `${r.identifier} ${r.title}`.toLowerCase().includes(q));
    return Promise.resolve(jsonResponse(200, { items, page: 1, pageSize: 50, total: total ?? items.length }));
  });
}

/** The `q` of every list request so far (null = none sent). */
function requestedQueries(mockFetch: FetchMock): (string | null)[] {
  return mockFetch.mock.calls.map(([url]) => new URL(url as string, "http://test").searchParams.get("q"));
}

const pillLabels = () => Array.from(document.querySelectorAll(".mantine-Pill-label")).map((e) => e.textContent);

const PLATFORM: Row = { id: 1, identifier: "platform", title: "Platform" };
const PAYMENTS: Row = { id: 2, identifier: "payments", title: "Payments Team" };

function SingleHarness({ initial = "", description }: { initial?: string; description?: string }) {
  const form = useForm({ initialValues: { value: initial } });
  return (
    <div>
      <EntityOptionsSelect
        mode="single"
        target="_team"
        label="Team"
        description={description}
        failedHint="Team options failed to load"
        emptyHint="No teams yet"
        inputProps={form.getInputProps("value")}
      />
      <div data-testid="value">{form.values.value}</div>
    </div>
  );
}

function MultiHarness({ initial = [] as string[] }: { initial?: string[] }) {
  const form = useForm({ initialValues: { value: initial } });
  return (
    <div>
      <EntityOptionsSelect
        mode="multi"
        target="_team"
        label="Teams"
        failedHint="Team options failed to load"
        emptyHint="No teams yet"
        inputProps={form.getInputProps("value")}
      />
      <div data-testid="value">{JSON.stringify(form.values.value)}</div>
    </div>
  );
}

describe("EntityOptionsSelect", () => {
  let mockFetch: FetchMock;

  beforeEach(() => {
    mockFetch = vi.fn();
    vi.stubGlobal("fetch", mockFetch);
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("nothing is requested on mount; opening the dropdown asks for the first page of the target", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    expect(mockFetch).not.toHaveBeenCalled();

    await user.click(select);
    expect(await screen.findByRole("option", { name: "platform — Platform" })).toBeInTheDocument();
    expect(mockFetch).toHaveBeenCalledTimes(1);
    const params = new URL(mockFetch.mock.calls[0][0] as string, "http://test").searchParams;
    expect(Object.fromEntries(params)).toEqual({ blueprint: "_team", page: "1", pageSize: "50", sort: "identifier" });
  });

  test("single mode: picking an option sets the value", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    await user.click(await screen.findByRole("option", { name: "platform — Platform" }));
    expect(screen.getByTestId("value")).toHaveTextContent("platform");
  });

  test("typing is debounced into ONE server search and shows the matches", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    await user.click(select);
    await screen.findByRole("option", { name: "payments — Payments Team" });
    await user.type(select, "pay");

    await waitFor(() => expect(requestedQueries(mockFetch)).toEqual([null, "pay"]));
    expect(await screen.findByRole("option", { name: "payments — Payments Team" })).toBeInTheDocument();
    expect(screen.queryByRole("option", { name: "platform — Platform" })).not.toBeInTheDocument();
  });

  test("a selected value shows its bare identifier before the picker is opened, labelled after", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness initial="platform" />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    expect(select).toHaveValue("platform");
    expect(mockFetch).not.toHaveBeenCalled();

    await user.click(select);
    await waitFor(() => expect(select).toHaveValue("platform — Platform"));
  });

  test("single mode never sends the selected option's label as the query", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    await user.click(await screen.findByRole("option", { name: "platform — Platform" }));
    await waitFor(() => expect(screen.getByRole("combobox", { name: "Team" })).toHaveValue("platform — Platform"));
    // Reopen with the label sitting in the box; let any debounce settle.
    await user.click(screen.getByRole("combobox", { name: "Team" }));
    await new Promise((resolve) => setTimeout(resolve, 400));

    expect(requestedQueries(mockFetch).every((q) => q === null)).toBe(true);
  });

  test("a result larger than the page shows the first-N-of-total hint", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS], 10000);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    expect(screen.queryByText(/type to search/)).not.toBeInTheDocument();
    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    expect(await screen.findByText("First 2 of 10000 — type to search")).toBeInTheDocument();
  });

  test("the hint joins an explicit description instead of replacing it", async () => {
    serveEntities(mockFetch, [PLATFORM], 80);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness description="Owning team" />);

    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    expect(await screen.findByText(/First 1 of 80/)).toBeInTheDocument();
    expect(screen.getByText(/Owning team/)).toBeInTheDocument();
  });

  test("single mode's failed-load hint shows once opened", async () => {
    mockFetch.mockResolvedValue(jsonResponse(500, null));
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    expect(screen.queryByText("Team options failed to load")).not.toBeInTheDocument();
    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    expect(await screen.findByText("Team options failed to load")).toBeInTheDocument();
  });

  test("the empty hint shows for an opened, unsearched target with no entities", async () => {
    serveEntities(mockFetch, []);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    expect(screen.queryByText("No teams yet")).not.toBeInTheDocument();
    await user.click(await screen.findByRole("combobox", { name: "Team" }));
    expect(await screen.findByText("No teams yet")).toBeInTheDocument();
  });

  test("an empty SEARCH result is not the empty-target hint", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    await user.click(select);
    await screen.findByRole("option", { name: "platform — Platform" });
    await user.type(select, "zzz");
    await waitFor(() => expect(requestedQueries(mockFetch)).toContain("zzz"));
    await waitFor(() => expect(screen.queryByRole("option")).not.toBeInTheDocument());
    expect(screen.queryByText("No teams yet")).not.toBeInTheDocument();
  });

  test("single mode keeps a stale stored value displayed", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    renderWithProviders(<SingleHarness initial="gone" />);
    expect(await screen.findByRole("combobox", { name: "Team" })).toHaveValue("gone");
  });

  test("single mode: a stale value is still shown after opening, and clearing it works", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness initial="gone" />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    await user.click(select);
    await screen.findByRole("option", { name: "platform — Platform" });
    expect(select).toHaveValue("gone");
    await user.click(document.querySelector(".mantine-InputClearButton-root") as HTMLElement);
    expect(screen.getByTestId("value")).toBeEmptyDOMElement();
  });

  test("multi mode renders a MultiSelect and keeps a stale value as a deselectable pill", async () => {
    serveEntities(mockFetch, [PLATFORM]);
    const user = userEvent.setup();
    renderWithProviders(<MultiHarness initial={["gone"]} />);

    expect(await screen.findByRole("combobox", { name: "Teams" })).toBeInTheDocument();
    expect(screen.getByText("gone")).toBeInTheDocument();
    await user.click(document.querySelector(".mantine-Pill-remove") as HTMLElement);
    expect(screen.getByTestId("value")).toHaveTextContent("[]");
  });

  test("multi mode: picking adds to the array and the pill keeps its label after the next search", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS]);
    const user = userEvent.setup();
    renderWithProviders(<MultiHarness />);

    const select = await screen.findByRole("combobox", { name: "Teams" });
    await user.click(select);
    await user.click(await screen.findByRole("option", { name: "platform — Platform" }));
    expect(screen.getByTestId("value")).toHaveTextContent('["platform"]');

    await user.type(select, "pay");
    await waitFor(() => expect(requestedQueries(mockFetch)).toContain("pay"));
    await screen.findByRole("option", { name: "payments — Payments Team" });
    // platform is not in the "pay" results, yet its pill keeps the remembered label.
    expect(screen.getByText("platform — Platform")).toBeInTheDocument();
  });

  test("single mode: a result that upgrades the selected label never overwrites what is being typed", async () => {
    const zeta: Row = { id: 3, identifier: "zeta", title: "Zeta Service" };
    // Page 1 (no q) holds only alpha and beta, so the selected zeta is outside it.
    mockFetch.mockImplementation((url: string) => {
      const q = (new URL(url, "http://test").searchParams.get("q") ?? "").toLowerCase();
      const all = [{ id: 1, identifier: "alpha", title: "Alpha" }, { id: 2, identifier: "beta", title: "Beta" }, zeta];
      const items = q ? all.filter((r) => `${r.identifier} ${r.title}`.toLowerCase().includes(q)) : all.slice(0, 2);
      return Promise.resolve(jsonResponse(200, { items, page: 1, pageSize: 50, total: q ? items.length : 3 }));
    });
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness initial="zeta" />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    expect(select).toHaveValue("zeta");
    await user.click(select);
    await screen.findByRole("option", { name: "alpha — Alpha" });
    await user.clear(select);
    await user.type(select, "z");

    await waitFor(() => expect(requestedQueries(mockFetch).at(-1)).toBe("z"));
    await screen.findByRole("option", { name: "zeta" });
    // The q=z page carried zeta's title, yet the box still holds the typed text.
    expect(select).toHaveValue("z");
    await new Promise((resolve) => setTimeout(resolve, 400));
    expect(select).toHaveValue("z");
    expect(requestedQueries(mockFetch).at(-1)).toBe("z");
  });

  test("single mode: typing the selected identifier while its label is shown IS a search", async () => {
    serveEntities(mockFetch, [
      { id: 1, identifier: "svc-a", title: "Service A" },
      { id: 2, identifier: "svc-b", title: "Service B" },
    ]);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness initial="svc-a" />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    await user.click(select);
    await waitFor(() => expect(select).toHaveValue("svc-a — Service A"));
    await user.clear(select);
    await user.type(select, "svc-a");

    await waitFor(() => expect(requestedQueries(mockFetch)).toContain("svc-a"));
  });

  test("rows already cached before the picker opens still lend their labels to later searches", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS]);
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    queryClient.setQueryData(["entities", "options", "_team", "search", ""], { items: [PLATFORM], page: 1, pageSize: 50, total: 1 });
    const user = userEvent.setup();
    renderWithProviders(<MultiHarness initial={["platform"]} />, { queryClient });

    const select = await screen.findByRole("combobox", { name: "Teams" });
    expect(pillLabels()).toEqual(["platform — Platform"]);
    expect(mockFetch).not.toHaveBeenCalled();

    await user.click(select);
    await user.type(select, "pay");
    await waitFor(() => expect(requestedQueries(mockFetch)).toContain("pay"));
    await screen.findByRole("option", { name: "payments — Payments Team" });
    // The "pay" page does not carry platform; its pill keeps the label from the warm cache.
    expect(pillLabels()).toEqual(["platform — Platform"]);
  });

  test("a search with more matches than the page says so without inviting a new search", async () => {
    serveEntities(mockFetch, [PLATFORM, PAYMENTS], 60);
    const user = userEvent.setup();
    renderWithProviders(<SingleHarness />);

    const select = await screen.findByRole("combobox", { name: "Team" });
    await user.click(select);
    await screen.findByText("First 2 of 60 — type to search");
    await user.type(select, "p");
    expect(await screen.findByText("First 2 of 60 matches — refine the search")).toBeInTheDocument();
  });
});
