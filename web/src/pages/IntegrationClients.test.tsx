import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { act, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { notifications } from "@mantine/notifications";
import { QueryClient } from "@tanstack/react-query";
import { useLocation } from "react-router-dom";
import IntegrationClients from "./IntegrationClients";
import { TOKEN_KEY, USER_ID_KEY } from "../api/session";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

type FetchMock = ReturnType<typeof vi.fn>;

function tokenFor(familyId: string, userId: number): string {
  return `header.${btoa(JSON.stringify({ sid: familyId, userId }))}.signature`;
}

function replaceSession(familyId: string, userId: number) {
  const oldValue = localStorage.getItem(TOKEN_KEY);
  const newValue = tokenFor(familyId, userId);
  act(() => {
    localStorage.setItem(TOKEN_KEY, newValue);
    localStorage.setItem(USER_ID_KEY, String(userId));
    window.dispatchEvent(new StorageEvent("storage", { key: TOKEN_KEY, oldValue, newValue }));
  });
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason?: unknown) => void;
  const promise = new Promise<T>((fulfil, fail) => {
    resolve = fulfil;
    reject = fail;
  });
  return { promise, resolve, reject };
}

const CLIENTS = [
  {
    id: 1,
    name: "warehouse-sync",
    createdAt: 1_700_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: 1_700_000_100_000,
    revoked: false,
    scope: "read" as const,
  },
  {
    id: 2,
    name: "old-reporting",
    createdAt: 1_600_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: null,
    revoked: true,
    revokedAt: null,
    scope: "write" as const,
  },
];

/** Three Report keys: bound, unrestricted (created before 2.45.0), and a revoked discounted one. */
const REPORT_KEYS = [
  {
    id: 31,
    name: "runner-bound",
    createdAt: 1_700_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: null,
    revoked: false,
    scope: "report" as const,
    checkIds: ["archunit-di", "sonar-gate"],
    resultsDiscountedAt: null,
  },
  {
    id: 32,
    name: "runner-legacy",
    createdAt: 1_600_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: null,
    revoked: false,
    scope: "report" as const,
    checkIds: null,
    resultsDiscountedAt: null,
  },
  {
    id: 33,
    name: "runner-retired",
    createdAt: 1_500_000_000_000,
    createdByName: "Ada Admin",
    lastUsedAt: null,
    revoked: true,
    revokedAt: 1_600_000_000_000,
    scope: "report" as const,
    checkIds: ["archunit-di"],
    resultsDiscountedAt: 1_650_000_000_000,
  },
];

const CREATED = {
  client: {
    id: 3,
    name: "bi-export",
    createdAt: 1_700_000_200_000,
    createdByName: "Ada Admin",
    revoked: false,
    scope: "read" as const,
  },
  apiKey: "toadie_int_abcdefghij0123456789abcdefghij0123456789abc",
};

function LocationProbe() {
  return <div data-testid="location">{useLocation().pathname}</div>;
}

describe("IntegrationClients page", () => {
  let fetchMock: FetchMock;

  beforeEach(() => {
    fetchMock = vi.fn();
    vi.stubGlobal("fetch", fetchMock);
    localStorage.setItem("toadie.auth.token", "fake-token");
    localStorage.setItem("toadie.auth.roles", JSON.stringify(["ADMIN"]));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  function serve({ createStatus = 201, revokeStatus = 204, conformance = false, putStatus = 200, items = CLIENTS as unknown[] } = {}) {
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: conformance }));
      if (method === "PUT") {
        return Promise.resolve(
          putStatus === 200
            ? jsonResponse(200, REPORT_KEYS[0])
            : jsonResponse(putStatus, { title: "Failed", status: putStatus }),
        );
      }
      if (method === "POST" && url.endsWith("/revoke")) {
        return Promise.resolve(
          revokeStatus === 204
            ? new Response(null, { status: 204 })
            : jsonResponse(revokeStatus, { title: "Conflict", status: revokeStatus }),
        );
      }
      if (method === "POST") {
        return Promise.resolve(
          createStatus === 201
            ? jsonResponse(201, CREATED)
            : jsonResponse(createStatus, { title: "Invalid", status: createStatus }),
        );
      }
      return Promise.resolve(
        jsonResponse(200, { items, page: 1, pageSize: 20, total: items.length }),
      );
    });
  }

  /** The recorded calls with this method (`PUT` by default), as `[url, parsed body]`. */
  function callsWith(method: string): Array<[string, unknown]> {
    return fetchMock.mock.calls
      .filter(([, init]) => (init as RequestInit | undefined)?.method === method)
      .map(([url, init]) => [url as string, JSON.parse(((init as RequestInit).body as string | undefined) ?? "null")]);
  }

  test("non-admins are redirected without fetching", async () => {
    localStorage.setItem("toadie.auth.roles", "[]");
    serve();
    renderWithProviders(
      <>
        <IntegrationClients />
        <LocationProbe />
      </>,
      { route: "/integration-clients" },
    );

    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/"));
    expect(fetchMock).not.toHaveBeenCalled();
  });

  test("renders the paged list and offers revoke only for active keys", async () => {
    serve();
    renderWithProviders(<IntegrationClients />);

    expect(await screen.findByText("warehouse-sync")).toBeInTheDocument();
    expect(screen.getByRole("table", { name: "Integration clients" })).toBeInTheDocument();
    expect(screen.getByText("old-reporting")).toBeInTheDocument();
    expect(screen.getByText("Active")).toBeInTheDocument();
    expect(screen.getByText("Revoked")).toBeInTheDocument();
    expect(screen.getByText("Never used")).toBeInTheDocument();
    expect(screen.getByText("2 total")).toBeInTheDocument();
    const table = screen.getByRole("table");
    expect(within(table).getByText("Read")).toBeInTheDocument();
    expect(within(table).getByText("Write")).toBeInTheDocument();
    expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients?page=1&pageSize=20",
      expect.any(Object),
    );

    const user = userEvent.setup();
    await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
    expect(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" })).toBeInTheDocument();
    await user.keyboard("{Escape}");
    expect(screen.queryByRole("button", { name: "Operations for old-reporting" })).not.toBeInTheDocument();
  });

  test("creates a client and reveals its API key only in the one-time panel", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));

    expect(await screen.findByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument();
    await user.click(screen.getByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();
    const post = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((post?.[1] as RequestInit).body as string)).toEqual({ name: "bi-export", scope: "read" });
  });

  test("creates a client with the write scope after choosing it in the Select", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Write" }));
    await user.click(screen.getByRole("button", { name: "Add client" }));

    await screen.findByText("API key for “bi-export” — shown only once");
    const post = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((post?.[1] as RequestInit).body as string)).toEqual({ name: "bi-export", scope: "write" });
  });

  test("every stored scope has its own badge — a rules or report key never reads as Read", async () => {
    const all = [
      { ...CLIENTS[0], id: 11, name: "reader", scope: "read" as const },
      { ...CLIENTS[0], id: 12, name: "writer", scope: "write" as const },
      { ...CLIENTS[0], id: 13, name: "hammurabi", scope: "rules" as const },
      { ...CLIENTS[0], id: 14, name: "runner", scope: "report" as const },
    ];
    fetchMock.mockImplementation(() =>
      Promise.resolve(jsonResponse(200, { items: all, page: 1, pageSize: 20, total: all.length })),
    );
    renderWithProviders(<IntegrationClients />);

    await screen.findByText("hammurabi");
    const table = screen.getByRole("table", { name: "Integration clients" });
    const scopeOf = (name: string) => within(within(table).getByText(name).closest("tr")!).getAllByText(/^(Read|Write|Rules|Report)$/);
    expect(scopeOf("reader").map((el) => el.textContent)).toEqual(["Read"]);
    expect(scopeOf("writer").map((el) => el.textContent)).toEqual(["Write"]);
    expect(scopeOf("hammurabi").map((el) => el.textContent)).toEqual(["Rules"]);
    expect(scopeOf("runner").map((el) => el.textContent)).toEqual(["Report"]);
  });

  test.each([
    ["Rules", "rules", "hammurabi"],
  ])("the create form offers Rules and Report while conformance is enabled, and a %s key posts its scope", async (label, scope, name) => {
    serve({ conformance: true });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));

    await user.type(screen.getByLabelText("Client name"), name);
    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    await waitFor(() =>
      expect(screen.getAllByRole("option").map((option) => option.textContent)).toEqual(["Read", "Write", "Rules", "Report"]),
    );
    await user.click(screen.getByRole("option", { name: label }));
    await user.click(screen.getByRole("button", { name: "Add client" }));

    await screen.findByText("API key for “bi-export” — shown only once");
    const post = fetchMock.mock.calls.find(([, init]) => (init as RequestInit | undefined)?.method === "POST");
    expect(JSON.parse((post?.[1] as RequestInit).body as string)).toEqual({ name, scope });
  });

  test("the scope hint names the Report scope", async () => {
    serve({ conformance: true });
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    expect(screen.getByText(/Report: only the conformance runner's/)).toBeInTheDocument();
  });

  test("without conformance the create form offers only Read and Write, never Rules or Report", async () => {
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));

    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    expect((await screen.findAllByRole("option")).map((option) => option.textContent)).toEqual(["Read", "Write"]);
  });

  test("a scope this build does not know shows its raw text in a neutral badge instead of crashing the page", async () => {
    fetchMock.mockImplementation((url: string) =>
      Promise.resolve(
        url === "/api/v1/conformance/status"
          ? jsonResponse(200, { enabled: false })
          : jsonResponse(200, { items: [{ ...CLIENTS[0], id: 21, name: "from-the-future", scope: "future" }], page: 1, pageSize: 20, total: 1 }),
      ),
    );
    renderWithProviders(<IntegrationClients />);

    const row = (await screen.findByText("from-the-future")).closest("tr")!;
    expect(within(row).getByText("future")).toBeInTheDocument();
  });

  test("a second create remounts the API-key panel masked", async () => {
    let createCount = 0;
    const second = {
      client: { ...CREATED.client, id: 4, name: "dashboard" },
      apiKey: "toadie_int_secondsecondsecondsecondsecondsecond987654",
    };
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
      if ((init?.method ?? "GET") === "POST") {
        createCount += 1;
        return Promise.resolve(jsonResponse(201, createCount === 1 ? CREATED : second));
      }
      return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await user.click(await screen.findByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();

    await user.type(screen.getByLabelText("Client name"), "dashboard");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await screen.findByText("API key for “dashboard” — shown only once");
    expect(screen.queryByText(second.apiKey)).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Show password" })).toHaveAttribute("aria-pressed", "false");
  });

  test.each([
    { replacement: "another admin account", userId: 2 },
    { replacement: "a fresh login for the same admin", userId: 1 },
  ])("clears a revealed key when $replacement replaces the current login", async ({ userId }) => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    serve();
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    await user.click(await screen.findByRole("button", { name: "Show password" }));
    expect(screen.getByText(CREATED.apiKey)).toBeInTheDocument();

    replaceSession("admin-b", userId);
    await waitFor(() => expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument());
    expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
    expect(screen.getByLabelText("Client name")).toHaveValue("");
  });

  test("ignores a create response that completes after the session boundary", async () => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    const create = deferred<Response>();
    let listRequests = 0;
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
      if ((init?.method ?? "GET") === "POST") return create.promise;
      listRequests += 1;
      return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    replaceSession("admin-b", 1);
    expect(screen.getByLabelText("Client name")).toHaveValue("");

    await act(async () => { create.resolve(jsonResponse(201, CREATED)); });
    await waitFor(() => expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument());
    expect(screen.queryByText(CREATED.apiKey)).not.toBeInTheDocument();
    expect(listRequests).toBe(1);
  });

  test("ignores a create failure that completes after the session boundary", async () => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    const create = deferred<Response>();
    fetchMock.mockImplementation((_url: string, init?: RequestInit) =>
      (init?.method ?? "GET") === "POST"
        ? create.promise
        : Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 })),
    );
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "admin-a-client");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    replaceSession("admin-b", 1);
    await user.type(screen.getByLabelText("Client name"), "admin-b-client");

    await act(async () => { create.reject(new Error("admin A network failure")); });
    await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
    expect(screen.queryByText(/Client creation failed/)).not.toBeInTheDocument();
    expect(screen.queryByText("API key for “bi-export” — shown only once")).not.toBeInTheDocument();
  });

  test.each(["success", "failure"] as const)(
    "ignores stale revoke %s after replacement session opens its own modal",
    async (outcome) => {
      localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
      localStorage.setItem(USER_ID_KEY, "1");
      const revoke = deferred<Response>();
      let listRequests = 0;
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
        if ((init?.method ?? "GET") === "POST" && url.endsWith("/revoke")) return revoke.promise;
        listRequests += 1;
        return Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }));
      });
      const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await screen.findByText("warehouse-sync");

      await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
      await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" }));
      let dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
      await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

      replaceSession("admin-b", 2);
      await user.type(screen.getByLabelText("Client name"), "admin-b-client");
      await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
      await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" }));
      dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });

      await act(async () => {
        if (outcome === "success") revoke.resolve(new Response(null, { status: 204 }));
        else revoke.reject(new Error("admin A network failure"));
      });

      await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
      expect(screen.getByRole("dialog", { name: "Revoke this API key?" })).toBeInTheDocument();
      expect(within(dialog).queryByText(/API key revocation failed/)).not.toBeInTheDocument();
      expect(toast).not.toHaveBeenCalled();
      expect(listRequests).toBe(1);
      toast.mockRestore();
    },
  );

  test("reveals the one-time key without waiting for the list refetch", async () => {
    const refresh = deferred<Response>();
    let listRequests = 0;
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
      if ((init?.method ?? "GET") === "POST") return Promise.resolve(jsonResponse(201, CREATED));
      listRequests += 1;
      return listRequests === 1
        ? Promise.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 }))
        : refresh.promise;
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bi-export");
    await user.click(screen.getByRole("button", { name: "Add client" }));

    expect(await screen.findByText("API key for “bi-export” — shown only once")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add client" })).not.toHaveAttribute("data-loading");
    expect(screen.getByLabelText("Client name")).toHaveValue("");
    expect(listRequests).toBe(2);
    await act(async () => { refresh.resolve(jsonResponse(200, { items: CLIENTS, page: 1, pageSize: 20, total: 2 })); });
  });

  test("confirms a revoke, POSTs it, and shows success", async () => {
    serve();
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" }));
    const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));

    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith(
      "/api/v1/integration-clients/1/revoke",
      expect.objectContaining({ method: "POST" }),
    ));
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "API key revoked", color: "teal" }));
    toast.mockRestore();
  });

  test("maps create and revoke failures inline", async () => {
    serve({ createStatus: 400, revokeStatus: 409 });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");

    await user.type(screen.getByLabelText("Client name"), "bad");
    await user.click(screen.getByRole("button", { name: "Add client" }));
    expect(await screen.findByText(/non-empty, single-line client name/)).toBeInTheDocument();

    await user.type(screen.getByLabelText("Client name"), "-edited");
    expect(screen.queryByText(/non-empty, single-line client name/)).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" }));
    const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    expect(await within(dialog).findByText("This API key has already been revoked.")).toBeInTheDocument();
  });

  test("a Report key is created with its check ids: the field appears for Report only and the button waits for a valid list", async () => {
    serve({ conformance: true });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("warehouse-sync");
    await waitFor(() => expect(fetchMock).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything()));
    expect(screen.queryByLabelText("Check ids", { selector: "input" })).not.toBeInTheDocument();

    await user.type(screen.getByLabelText("Client name"), "runner");
    await user.click(screen.getByLabelText("Scope", { selector: "input" }));
    await user.click(await screen.findByRole("option", { name: "Report" }));
    const field = await screen.findByLabelText("Check ids", { selector: "input" });
    expect(screen.getByRole("button", { name: "Add client" })).toBeDisabled();

    // An invalid id is flagged and keeps the button off; a valid list enables it.
    await user.type(field, "BadId,");
    expect(await screen.findByText(/Check ids start with a lowercase letter or digit/)).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Add client" })).toBeDisabled();
    await user.type(field, "{Backspace}");
    await user.type(field, "archunit-di,sonar-gate,");
    await waitFor(() => expect(screen.getByRole("button", { name: "Add client" })).toBeEnabled());
    await user.click(screen.getByRole("button", { name: "Add client" }));

    await screen.findByText("API key for “bi-export” — shown only once");
    const [[, body]] = callsWith("POST");
    expect(body).toEqual({ name: "runner", scope: "report", checkIds: ["archunit-di", "sonar-gate"] });
  });

  test("the Check ids column shows a bound key's ids, flags an unrestricted Report key, and the Status column flags a discounted one", async () => {
    serve({ items: REPORT_KEYS });
    renderWithProviders(<IntegrationClients />);

    const bound = (await screen.findByText("runner-bound")).closest("tr")!;
    expect(within(bound).getByText("archunit-di")).toBeInTheDocument();
    expect(within(bound).getByText("sonar-gate")).toBeInTheDocument();
    expect(within(bound).queryByText("Unrestricted")).not.toBeInTheDocument();
    const legacy = screen.getByText("runner-legacy").closest("tr")!;
    const badge = within(legacy).getByText("Unrestricted");
    expect(badge.closest("[title]")).toHaveAttribute("title", expect.stringContaining("Created before check ids existed"));
    const retired = screen.getByText("runner-retired").closest("tr")!;
    expect(within(retired).getByText("Revoked")).toBeInTheDocument();
    expect(within(retired).getByText("Results discounted")).toBeInTheDocument();
    expect(within(bound).queryByText("Results discounted")).not.toBeInTheDocument();
    // A non-Report key has no check ids: a dash, never "Unrestricted".
    expect(screen.queryAllByText("Unrestricted")).toHaveLength(1);
  });

  test("Edit check ids is offered on live Report keys only, PUTs the whole list and toasts", async () => {
    serve({ items: [...REPORT_KEYS, CLIENTS[0]] });
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("runner-bound");

    await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
    expect(screen.queryByRole("menuitem", { name: /Edit check ids/ })).not.toBeInTheDocument();
    await user.keyboard("{Escape}");
    await user.click(screen.getByRole("button", { name: "Operations for runner-retired" }));
    expect(screen.queryByRole("menuitem", { name: /Edit check ids/ })).not.toBeInTheDocument();
    await user.keyboard("{Escape}");

    await user.click(screen.getByRole("button", { name: "Operations for runner-legacy" }));
    await user.click(await screen.findByRole("menuitem", { name: "Edit check ids of runner-legacy" }));
    const dialog = await screen.findByRole("dialog", { name: "Check ids of this key" });
    expect(within(dialog).getByRole("button", { name: "Save" })).toBeDisabled();
    await user.type(within(dialog).getByLabelText("Check ids", { selector: "input" }), "only-this,");
    await user.click(within(dialog).getByRole("button", { name: "Save" }));

    await waitFor(() => expect(callsWith("PUT")).toHaveLength(1));
    expect(callsWith("PUT")[0]).toEqual(["/api/v1/integration-clients/32/check-ids", { checkIds: ["only-this"] }]);
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "Check ids of this key" })).not.toBeInTheDocument());
    expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "Check ids saved" }));
  });

  test("a refused check-ids save shows its sentence inline and keeps the dialog open", async () => {
    serve({ items: REPORT_KEYS, putStatus: 409 });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("runner-bound");
    await user.click(screen.getByRole("button", { name: "Operations for runner-bound" }));
    await user.click(await screen.findByRole("menuitem", { name: "Edit check ids of runner-bound" }));
    const dialog = await screen.findByRole("dialog", { name: "Check ids of this key" });
    expect(within(dialog).getByText("archunit-di")).toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Save" }));
    expect(await within(dialog).findByText("Only a live Report key can be edited.")).toBeInTheDocument();
  });

  test.each([
    ["runner-bound", "Discount the results of runner-bound", "Discount this key's results?", "Discount results", true],
    ["runner-retired", "Count the results of runner-retired again", "Count this key's results again?", "Count results again", false],
  ])("%s: the discount action confirms, then PUTs the flag (a revoked key too)", async (name, itemName, title, confirm, discounted) => {
    serve({ items: REPORT_KEYS });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText(name);
    await user.click(screen.getByRole("button", { name: `Operations for ${name}` }));
    await user.click(await screen.findByRole("menuitem", { name: itemName }));
    const dialog = await screen.findByRole("dialog", { name: title });
    expect(callsWith("PUT")).toHaveLength(0);
    await user.click(within(dialog).getByRole("button", { name: confirm }));
    await waitFor(() => expect(callsWith("PUT")).toHaveLength(1));
    expect(callsWith("PUT")[0]).toEqual([expect.stringMatching(/\/integration-clients\/\d+\/results-discount$/), { discounted }]);
  });

  test("revoking a Report key can discount its results after the revoke, and the checkbox is offered for Report keys only", async () => {
    serve({ items: [...REPORT_KEYS, CLIENTS[0]] });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await screen.findByText("runner-bound");

    // A Read key: no checkbox.
    await user.click(screen.getByRole("button", { name: "Operations for warehouse-sync" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for warehouse-sync" }));
    let dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    expect(within(dialog).queryByRole("checkbox")).not.toBeInTheDocument();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));

    // A Report key: unchecked by default; plain revoke sends no discount.
    await user.click(screen.getByRole("button", { name: "Operations for runner-legacy" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for runner-legacy" }));
    dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    expect(within(dialog).getByRole("checkbox", { name: "Also discount the results this key reported" })).not.toBeChecked();
    await user.click(within(dialog).getByRole("button", { name: "Cancel" }));

    // Checked: the revoke POST comes first, the discount PUT second.
    await user.click(screen.getByRole("button", { name: "Operations for runner-bound" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for runner-bound" }));
    dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("checkbox", { name: "Also discount the results this key reported" }));
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    await waitFor(() => expect(callsWith("POST").some(([url]) => url.endsWith("/31/revoke"))).toBe(true));
    expect(callsWith("PUT")).toEqual([["/api/v1/integration-clients/31/results-discount", { discounted: true }]]);
    const order = fetchMock.mock.calls
      .map(([url, init]) => `${(init as RequestInit | undefined)?.method ?? "GET"} ${url as string}`)
      .filter((call) => call.includes("/31/"));
    expect(order).toEqual(["POST /api/v1/integration-clients/31/revoke", "PUT /api/v1/integration-clients/31/results-discount"]);
  });

  /** Opens the revoke dialog of the Report key `runner-bound` (id 31) with "also discount" ticked, and confirms. */
  async function revokeRunnerBoundWithDiscount(user: ReturnType<typeof userEvent.setup>) {
    await screen.findByText("runner-bound");
    await user.click(screen.getByRole("button", { name: "Operations for runner-bound" }));
    await user.click(await screen.findByRole("menuitem", { name: "Revoke API key for runner-bound" }));
    const dialog = await screen.findByRole("dialog", { name: "Revoke this API key?" });
    await user.click(within(dialog).getByRole("checkbox", { name: "Also discount the results this key reported" }));
    await user.click(within(dialog).getByRole("button", { name: "Revoke" }));
    return dialog;
  }

  test("a discount that fails after the revoke says the key IS revoked and its results are still counted, and refreshes everything", async () => {
    serve({ items: REPORT_KEYS, putStatus: 500 });
    const invalidate = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await revokeRunnerBoundWithDiscount(user);

    const notice = await screen.findByText(/“runner-bound” is revoked, but its results are still counted/);
    expect(notice).toHaveTextContent("Use “Discount results” in the key's row menu.");
    await waitFor(() => expect(screen.queryByRole("dialog", { name: "Revoke this API key?" })).not.toBeInTheDocument());
    expect(callsWith("POST").filter(([url]) => url.endsWith("/31/revoke"))).toHaveLength(1);
    expect(callsWith("PUT")).toHaveLength(1);
    // The revoke committed, so the registry and the status readers are refreshed all the same; no "revoked" success toast contradicts the notice.
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["integrationClients"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["conformance"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities", "conformance"] });
    expect(toast).not.toHaveBeenCalled();
    invalidate.mockRestore();
    toast.mockRestore();
  });

  test("a revoke that fails discounts nothing: no discount call, the error stays in the dialog", async () => {
    serve({ items: REPORT_KEYS, revokeStatus: 409 });
    const invalidate = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const dialog = await revokeRunnerBoundWithDiscount(user);

    expect(await within(dialog).findByText("This API key has already been revoked.")).toBeInTheDocument();
    expect(callsWith("PUT")).toHaveLength(0);
    expect(invalidate).not.toHaveBeenCalledWith({ queryKey: ["conformance"] });
    invalidate.mockRestore();
  });

  test("a revoke with a discount that succeeds invalidates the registry and both conformance prefixes, and toasts the revoke", async () => {
    serve({ items: REPORT_KEYS });
    const invalidate = vi.spyOn(QueryClient.prototype, "invalidateQueries");
    const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await revokeRunnerBoundWithDiscount(user);

    await waitFor(() => expect(toast).toHaveBeenCalledWith(expect.objectContaining({ message: "API key revoked" })));
    expect(callsWith("PUT")).toHaveLength(1);
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["integrationClients"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["conformance"] });
    expect(invalidate).toHaveBeenCalledWith({ queryKey: ["entities", "conformance"] });
    expect(screen.queryByText(/its results are still counted/)).not.toBeInTheDocument();
    invalidate.mockRestore();
    toast.mockRestore();
  });

  test("a session change between the revoke and the discount sends no discount under the new login, and says so", async () => {
    localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
    localStorage.setItem(USER_ID_KEY, "1");
    const revoke = deferred<Response>();
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: true }));
      if ((init?.method ?? "GET") === "POST" && url.endsWith("/revoke")) return revoke.promise;
      return Promise.resolve(jsonResponse(200, { items: REPORT_KEYS, page: 1, pageSize: 20, total: REPORT_KEYS.length }));
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    await revokeRunnerBoundWithDiscount(user);

    replaceSession("admin-b", 2);
    await act(async () => { revoke.resolve(new Response(null, { status: 204 })); });

    expect(await screen.findByText(/“runner-bound” is revoked, but its results are still counted/)).toBeInTheDocument();
    expect(callsWith("PUT")).toHaveLength(0);
  });

  /** Opens a Report key's row menu item and returns the dialog it opens. */
  async function openReportDialog(user: ReturnType<typeof userEvent.setup>, key: string, item: string, title: string) {
    await user.click(screen.getByRole("button", { name: `Operations for ${key}` }));
    await user.click(await screen.findByRole("menuitem", { name: item }));
    return screen.findByRole("dialog", { name: title });
  }

  test.each([
    {
      write: "create",
      match: (url: string, method: string) => method === "POST" && url === "/api/v1/integration-clients",
      open: async (user: ReturnType<typeof userEvent.setup>) => {
        await screen.findByText("runner-bound");
        await user.type(screen.getByLabelText("Client name"), "bi-export");
        return screen.getByRole("button", { name: "Add client" });
      },
    },
    {
      write: "revoke",
      match: (url: string, method: string) => method === "POST" && url.endsWith("/31/revoke"),
      open: async (user: ReturnType<typeof userEvent.setup>) => {
        await screen.findByText("runner-bound");
        const dialog = await openReportDialog(user, "runner-bound", "Revoke API key for runner-bound", "Revoke this API key?");
        return within(dialog).getByRole("button", { name: "Revoke" });
      },
    },
    {
      write: "edit check ids",
      match: (url: string, method: string) => method === "PUT" && url.endsWith("/31/check-ids"),
      open: async (user: ReturnType<typeof userEvent.setup>) => {
        await screen.findByText("runner-bound");
        const dialog = await openReportDialog(user, "runner-bound", "Edit check ids of runner-bound", "Check ids of this key");
        return within(dialog).getByRole("button", { name: "Save" });
      },
    },
    {
      write: "discount",
      match: (url: string, method: string) => method === "PUT" && url.endsWith("/31/results-discount"),
      open: async (user: ReturnType<typeof userEvent.setup>) => {
        await screen.findByText("runner-bound");
        const dialog = await openReportDialog(
          user,
          "runner-bound",
          "Discount the results of runner-bound",
          "Discount this key's results?",
        );
        return within(dialog).getByRole("button", { name: "Discount results" });
      },
    },
  ])("two synchronous clicks on $write send exactly one request", async ({ match, open }) => {
    // Held open: the first request is still in flight when the second click lands. `isPending` reaches the page a scheduler tick
    // after `mutate()`, so only the page's synchronous in-flight guard can stop the second.
    const held = deferred<Response>();
    fetchMock.mockImplementation((url: string, init?: RequestInit) => {
      const method = init?.method ?? "GET";
      if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
      if (method === "GET") {
        return Promise.resolve(jsonResponse(200, { items: REPORT_KEYS, page: 1, pageSize: 20, total: REPORT_KEYS.length }));
      }
      return held.promise;
    });
    const user = userEvent.setup();
    renderWithProviders(<IntegrationClients />);
    const button = await open(user);

    act(() => {
      fireEvent.click(button);
      fireEvent.click(button);
    });

    const sent = () =>
      fetchMock.mock.calls.filter(([url, init]) => match(url as string, (init as RequestInit | undefined)?.method ?? "GET"));
    await waitFor(() => expect(sent()).toHaveLength(1));
    // Let a second request, if one was started, reach `fetch` too.
    await act(async () => { await new Promise((resolve) => setTimeout(resolve, 30)); });
    expect(sent()).toHaveLength(1);
    await act(async () => { held.resolve(jsonResponse(500, { title: "Failed", status: 500 })); });
  });

  test.each(["success", "failure"] as const)(
    "ignores a late edit-check-ids %s after a replacement session opens its own dialog",
    async (outcome) => {
      localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
      localStorage.setItem(USER_ID_KEY, "1");
      const save = deferred<Response>();
      let listRequests = 0;
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
        if ((init?.method ?? "GET") === "PUT") return save.promise;
        listRequests += 1;
        return Promise.resolve(jsonResponse(200, { items: REPORT_KEYS, page: 1, pageSize: 20, total: REPORT_KEYS.length }));
      });
      const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await screen.findByText("runner-bound");

      let dialog = await openReportDialog(user, "runner-bound", "Edit check ids of runner-bound", "Check ids of this key");
      await user.click(within(dialog).getByRole("button", { name: "Save" }));

      replaceSession("admin-b", 2);
      await user.type(screen.getByLabelText("Client name"), "admin-b-client");
      dialog = await openReportDialog(user, "runner-bound", "Edit check ids of runner-bound", "Check ids of this key");

      await act(async () => {
        if (outcome === "success") save.resolve(jsonResponse(200, REPORT_KEYS[0]));
        else save.reject(new Error("admin A network failure"));
      });

      await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
      expect(screen.getByRole("dialog", { name: "Check ids of this key" })).toBeInTheDocument();
      expect(within(dialog).queryByText(/Saving failed/)).not.toBeInTheDocument();
      expect(toast).not.toHaveBeenCalled();
      expect(listRequests).toBe(1);
      toast.mockRestore();
    },
  );

  test.each(["success", "failure"] as const)(
    "ignores a late discount %s after a replacement session opens its own dialog",
    async (outcome) => {
      localStorage.setItem(TOKEN_KEY, tokenFor("admin-a", 1));
      localStorage.setItem(USER_ID_KEY, "1");
      const discount = deferred<Response>();
      let listRequests = 0;
      fetchMock.mockImplementation((url: string, init?: RequestInit) => {
        if (url === "/api/v1/conformance/status") return Promise.resolve(jsonResponse(200, { enabled: false }));
        if ((init?.method ?? "GET") === "PUT") return discount.promise;
        listRequests += 1;
        return Promise.resolve(jsonResponse(200, { items: REPORT_KEYS, page: 1, pageSize: 20, total: REPORT_KEYS.length }));
      });
      const toast = vi.spyOn(notifications, "show").mockReturnValue("toast");
      const user = userEvent.setup();
      renderWithProviders(<IntegrationClients />);
      await screen.findByText("runner-bound");

      const title = "Discount this key's results?";
      let dialog = await openReportDialog(user, "runner-bound", "Discount the results of runner-bound", title);
      await user.click(within(dialog).getByRole("button", { name: "Discount results" }));

      replaceSession("admin-b", 2);
      await user.type(screen.getByLabelText("Client name"), "admin-b-client");
      dialog = await openReportDialog(user, "runner-bound", "Discount the results of runner-bound", title);

      await act(async () => {
        if (outcome === "success") discount.resolve(jsonResponse(200, REPORT_KEYS[0]));
        else discount.reject(new Error("admin A network failure"));
      });

      await waitFor(() => expect(screen.getByLabelText("Client name")).toHaveValue("admin-b-client"));
      expect(screen.getByRole("dialog", { name: title })).toBeInTheDocument();
      expect(within(dialog).queryByText(/Saving failed/)).not.toBeInTheDocument();
      expect(toast).not.toHaveBeenCalled();
      expect(listRequests).toBe(1);
      toast.mockRestore();
    },
  );
});
