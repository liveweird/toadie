import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import ConformanceGate from "./ConformanceGate";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen } from "../test/render";

function serve(response: Response) {
  vi.stubGlobal("fetch", vi.fn(() => Promise.resolve(response)));
}

describe("ConformanceGate", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("shows the page once conformance is enabled", async () => {
    serve(jsonResponse(200, { enabled: true }));
    renderWithProviders(
      <ConformanceGate>
        <p>the page</p>
      </ConformanceGate>,
    );
    expect(await screen.findByText("the page")).toBeInTheDocument();
  });

  test("shows a status spinner, not the page, while the probe is pending", () => {
    vi.stubGlobal("fetch", vi.fn(() => new Promise<Response>(() => undefined)));
    renderWithProviders(
      <ConformanceGate>
        <p>the page</p>
      </ConformanceGate>,
    );
    expect(screen.getByRole("status", { name: "Loading…" })).toBeInTheDocument();
    expect(screen.queryByText("the page")).not.toBeInTheDocument();
  });

  test("a failed probe is a retryable 'could not check' note, never 'not enabled', and a retry that succeeds shows the page", async () => {
    const user = userEvent.setup();
    const fetchStub = vi
      .fn()
      .mockResolvedValueOnce(jsonResponse(500, { title: "x", status: 500 }))
      .mockResolvedValue(jsonResponse(200, { enabled: true }));
    vi.stubGlobal("fetch", fetchStub);
    renderWithProviders(
      <ConformanceGate>
        <p>the page</p>
      </ConformanceGate>,
    );
    expect(await screen.findByText("Could not check whether ADR conformance is enabled")).toBeInTheDocument();
    expect(screen.queryByText("ADR conformance is not enabled on this deployment.")).not.toBeInTheDocument();
    expect(screen.queryByText("the page")).not.toBeInTheDocument();

    await user.click(screen.getByRole("button", { name: "Try again" }));
    expect(await screen.findByText("the page")).toBeInTheDocument();
  });

  test("disabled: a plain not-enabled note instead of the page", async () => {
    const response = jsonResponse(200, { enabled: false });
    serve(response);
    renderWithProviders(
      <ConformanceGate>
        <p>the page</p>
      </ConformanceGate>,
    );
    expect(await screen.findByText("ADR conformance is not enabled on this deployment.")).toBeInTheDocument();
    expect(screen.queryByText("the page")).not.toBeInTheDocument();
  });
});
