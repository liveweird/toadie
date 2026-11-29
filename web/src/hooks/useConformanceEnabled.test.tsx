import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { waitFor } from "@testing-library/react";
import { useConformanceEnabled, useConformanceStatus } from "./useConformanceEnabled";
import { useNavFeatures } from "./useNavFeatures";
import { jsonResponse } from "../test/http";
import { renderWithProviders } from "../test/render";

function Probe() {
  const { enabled, loading } = useConformanceStatus();
  const flag = useConformanceEnabled();
  const features = [...useNavFeatures()].join(",");
  return <div data-testid="probe" data-enabled={enabled} data-loading={loading} data-flag={flag} data-features={features} />;
}

function serve(response: () => Response | Promise<Response>) {
  const fetchStub = vi.fn(() => Promise.resolve(response()));
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

describe("useConformanceEnabled", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("is false while the probe is loading, then true once the server says enabled", async () => {
    let release!: (response: Response) => void;
    const pending = new Promise<Response>((resolve) => {
      release = resolve;
    });
    const fetchStub = vi.fn(() => pending);
    vi.stubGlobal("fetch", fetchStub);
    const { getByTestId } = renderWithProviders(<Probe />);

    expect(getByTestId("probe")).toHaveAttribute("data-loading", "true");
    expect(getByTestId("probe")).toHaveAttribute("data-enabled", "false");
    expect(getByTestId("probe")).toHaveAttribute("data-features", "");

    release(jsonResponse(200, { enabled: true }));
    await waitFor(() => expect(getByTestId("probe")).toHaveAttribute("data-enabled", "true"));
    expect(getByTestId("probe")).toHaveAttribute("data-loading", "false");
    expect(getByTestId("probe")).toHaveAttribute("data-flag", "true");
    expect(getByTestId("probe")).toHaveAttribute("data-features", "conformance");
    expect(fetchStub).toHaveBeenCalledWith("/api/v1/conformance/status", expect.anything());
  });

  test("stays false when the server answers enabled:false", async () => {
    serve(() => jsonResponse(200, { enabled: false }));
    const { getByTestId } = renderWithProviders(<Probe />);
    await waitFor(() => expect(getByTestId("probe")).toHaveAttribute("data-loading", "false"));
    expect(getByTestId("probe")).toHaveAttribute("data-enabled", "false");
    expect(getByTestId("probe")).toHaveAttribute("data-features", "");
  });

  test("stays false after an error, never showing the feature", async () => {
    serve(() => jsonResponse(500, { title: "x", status: 500 }));
    const { getByTestId } = renderWithProviders(<Probe />);
    await waitFor(() => expect(getByTestId("probe")).toHaveAttribute("data-loading", "false"));
    expect(getByTestId("probe")).toHaveAttribute("data-enabled", "false");
    expect(getByTestId("probe")).toHaveAttribute("data-flag", "false");
  });

  test("a malformed answer does not enable it", async () => {
    serve(() => jsonResponse(200, { enabled: "yes" }));
    const { getByTestId } = renderWithProviders(<Probe />);
    await waitFor(() => expect(getByTestId("probe")).toHaveAttribute("data-loading", "false"));
    expect(getByTestId("probe")).toHaveAttribute("data-enabled", "false");
  });
});
