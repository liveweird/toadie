import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import { focusManager, QueryClient } from "@tanstack/react-query";
import { Link } from "react-router-dom";
import EntityVersionComparison from "./EntityVersionComparison";
import type { EntityVersion } from "../api/entityVersions";
import { blueprintResponse, entityVersion } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import { ENTITY_VERSION_STALE_MS } from "../hooks/useEntityVersions";

const blueprint = blueprintResponse({
  schema: { properties: { notes: { type: "string", format: "markdown", title: "Notes" }, tier: { type: "number", title: "Tier" } }, required: [] },
});

function stub(versions: Record<number, EntityVersion | number>) {
  const fetchStub = mockFetch([
    {
      match: /\/api\/v1\/entities\/5\/versions\/\d+$/,
      respond: (url) => {
        const found = versions[Number(url.split("/").at(-1))];
        if (found === undefined) return jsonResponse(404, { type: "about:blank", title: "Not Found", status: 404 });
        return typeof found === "number" ? jsonResponse(found, { type: "about:blank", title: "x", status: found }) : jsonResponse(200, found);
      },
    },
  ]);
  vi.stubGlobal("fetch", fetchStub);
  return fetchStub;
}

function renderComparison(resolved: { older: number | null; newer: number | null; missing?: number[] }, stored = [1, 2, 3], route = "/x") {
  return renderWithProviders(
    <>
      <Link to="/x?to=2">go</Link>
      <EntityVersionComparison
        onRestore={() => undefined}
        entityId={5}
        blueprint={blueprint}
        identifier="checkout"
        storedVersions={stored}
        resolved={{ older: resolved.older, newer: resolved.newer, missing: resolved.missing ?? [] }}
      />
    </>,
    { route },
  );
}

describe("EntityVersionComparison", () => {
  beforeEach(() => localStorage.setItem("toadie.auth.token", "fake-token"));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });

  test("two identical versions say that no field differs, with the reason a saved version can look the same", async () => {
    stub({ 1: entityVersion({ version: 1 }), 2: entityVersion({ version: 2 }) });
    renderComparison({ older: 1, newer: 2 });
    expect(await screen.findByText("No field differs between these versions.")).toBeInTheDocument();
    expect(screen.getByText(/such as 1 and 1\.0, or an empty value and a missing one/)).toBeInTheDocument();
    expect(screen.getByText("Comparing version 1 with version 2: 0 fields differ")).toHaveAttribute("role", "status");
  });

  test("a version the server no longer has reads as not stored, not as a failure", async () => {
    stub({ 1: entityVersion({ version: 1 }) });
    renderComparison({ older: 1, newer: 2 });
    expect(await screen.findByText("Version 2 is no longer stored.")).toBeInTheDocument();
  });

  test("a version deleted meanwhile turns into the not-stored note when the window regains focus, not before it is stale", async () => {
    const versions: Record<number, EntityVersion> = { 1: entityVersion({ version: 1 }), 2: entityVersion({ version: 2 }) };
    const fetchStub = stub(versions);
    const countOf = () => fetchStub.mock.calls.filter(([url]) => String(url).endsWith("/versions/1")).length;
    const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    renderWithProviders(
      <EntityVersionComparison
        onRestore={() => undefined}
        entityId={5}
        blueprint={blueprint}
        identifier="checkout"
        storedVersions={[1, 2]}
        resolved={{ older: 1, newer: 2, missing: [] }}
      />,
      { route: "/x", queryClient },
    );
    expect(await screen.findByText("No field differs between these versions.")).toBeInTheDocument();
    expect(countOf()).toBe(1);
    vi.useFakeTimers({ toFake: ["Date"] });
    try {
      delete versions[1]; // another administrator deleted it
      // Still fresh: a focus change fetches nothing.
      focusManager.setFocused(true);
      await Promise.resolve();
      expect(countOf()).toBe(1);
      expect(screen.queryByText("Version 1 is no longer stored.")).not.toBeInTheDocument();
      // Stale (longer than the window): the next focus fetches it again and the note replaces the old content.
      vi.setSystemTime(Date.now() + ENTITY_VERSION_STALE_MS + 1000);
      focusManager.setFocused(false);
      focusManager.setFocused(true);
      expect(await screen.findByText("Version 1 is no longer stored.")).toBeInTheDocument();
      expect(screen.queryByText("No field differs between these versions.")).not.toBeInTheDocument();
    } finally {
      vi.useRealTimers();
      focusManager.setFocused(undefined);
    }
  });

  test("a load failure is a red alert in words, never a blank comparison", async () => {
    stub({ 1: entityVersion({ version: 1 }), 2: 500 });
    renderComparison({ older: 1, newer: 2 });
    expect(await screen.findByText("Load failed (500)")).toBeInTheDocument();
    expect(screen.queryByRole("table")).not.toBeInTheDocument();
  });

  test("a document above the line-diff limit shows two complete named panes with an explanation", async () => {
    const big = Array.from({ length: 2_100 }, (_, i) => `line ${i}`).join("\n");
    stub({
      1: entityVersion({ version: 1, properties: { notes: big } }),
      2: entityVersion({ version: 2, properties: { notes: `${big}\nmore` } }),
    });
    renderComparison({ older: 1, newer: 2 });
    expect(await screen.findByText("This value is too large to compare line by line. Both versions are shown in full.")).toBeInTheDocument();
    expect(screen.getByRole("group", { name: "Version 1" })).toBeInTheDocument();
    expect(screen.getByRole("group", { name: "Version 2" })).toBeInTheDocument();

  });

  test("the JSON view of two documents above the character limit shows both in full", async () => {
    stub({
      1: entityVersion({ version: 1, properties: { notes: "a".repeat(150_000) } }),
      2: entityVersion({ version: 2, properties: { notes: "b".repeat(150_000) } }),
    });
    const user = userEvent.setup();
    renderComparison({ older: 1, newer: 2 });
    await user.click(await screen.findByRole("radio", { name: "JSON" }));
    expect(await screen.findByText("These versions are too large to compare line by line. Both are shown in full.")).toBeInTheDocument();
    expect(screen.getByRole("group", { name: "Version 1" })).toBeInTheDocument();
    expect(screen.getByRole("group", { name: "Version 2" })).toBeInTheDocument();
  });

  test("a navigation moves focus to the comparison heading; the first render and a re-render do not", async () => {
    stub({ 1: entityVersion({ version: 1 }), 2: entityVersion({ version: 2 }) });
    const user = userEvent.setup();
    renderComparison({ older: 1, newer: 2 });
    const heading = await screen.findByRole("heading", { level: 3, name: "Comparison" });
    expect(heading).not.toHaveFocus();
    await user.click(screen.getByRole("link", { name: "go" }));
    await waitFor(() => expect(heading).toHaveFocus());
  });

  test("a missing number is named above the pickers", async () => {
    stub({ 1: entityVersion({ version: 1 }), 2: entityVersion({ version: 2 }) });
    renderComparison({ older: 1, newer: 2, missing: [9] });
    expect(await screen.findByText("Version 9 is no longer stored.")).toBeInTheDocument();
  });
});
