import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { screen, waitFor } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { useBlueprintSave } from "./useBlueprintSave";
import { emptyBlueprintForm, type BlueprintFormValues } from "../utils/blueprintFormModel";
import { ApiError } from "../api/http";
import { renderWithProviders } from "../test/render";

function PathProbe() {
  const location = useLocation();
  return <div data-testid="probe">{location.pathname}</div>;
}

function Harness({
  saveRequest,
  values = emptyBlueprintForm(),
  stored,
}: {
  saveRequest: (body: unknown) => Promise<unknown>;
  values?: BlueprintFormValues;
  stored?: string;
}) {
  const save = useBlueprintSave({
    saveRequest: saveRequest as never,
    toastKey: "blueprints.toast.created",
    storedSourceUrl: stored,
  });
  return (
    <div>
      <button onClick={() => void save.onSubmit(values)}>submit</button>
      {save.submitting && <span data-testid="submitting" />}
      {save.error && <span data-testid="error">{save.error}</span>}
    </div>
  );
}

function renderHarness(saveRequest: (body: unknown) => Promise<unknown>, values?: BlueprintFormValues, stored?: string) {
  return renderWithProviders(
    <Routes>
      <Route path="/blueprints/new" element={<Harness saveRequest={saveRequest} values={values} stored={stored} />} />
      <Route path="/blueprints" element={<PathProbe />} />
    </Routes>,
    { route: "/blueprints/new" },
  );
}

describe("useBlueprintSave", () => {
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
  });

  afterEach(() => {
    localStorage.clear();
  });

  test("on success it navigates back to the list — no waiver step", async () => {
    const saveRequest = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderHarness(saveRequest);

    await user.click(screen.getByRole("button", { name: "submit" }));

    await waitFor(() => expect(screen.getByTestId("probe")).toHaveTextContent("/blueprints"));
    expect(saveRequest).toHaveBeenCalledOnce();
  });

  test("a 409 renders the fixed conflict message inline and stays on the page", async () => {
    const saveRequest = vi.fn().mockRejectedValue(new ApiError(409, null));
    const user = userEvent.setup();
    renderHarness(saveRequest);

    await user.click(screen.getByRole("button", { name: "submit" }));

    expect(await screen.findByTestId("error")).toHaveTextContent("A blueprint with this identifier already exists");
    expect(screen.queryByTestId("probe")).not.toBeInTheDocument();
  });

  test("a blank sourceUrl is sent as undefined, a filled one trimmed", async () => {
    const saveRequest = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderHarness(saveRequest, { ...emptyBlueprintForm(), sourceUrl: "  https://example.com/a.json  " });

    await user.click(screen.getByRole("button", { name: "submit" }));

    await waitFor(() => expect(saveRequest).toHaveBeenCalledOnce());
    expect(saveRequest).toHaveBeenCalledWith(expect.objectContaining({ sourceUrl: "https://example.com/a.json" }));
  });

  test("a blank sourceUrl omits the field entirely", async () => {
    const saveRequest = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderHarness(saveRequest);

    await user.click(screen.getByRole("button", { name: "submit" }));

    await waitFor(() => expect(saveRequest).toHaveBeenCalledOnce());
    const body = saveRequest.mock.calls[0][0] as Record<string, unknown>;
    expect(body.sourceUrl).toBeUndefined();
  });

  const BLOB = "https://github.com/acme/service/blob/main/blueprint.json";
  const RAW = "https://raw.githubusercontent.com/acme/service/main/blueprint.json";
  test.each([
    ["a newly entered browser link is stored in its raw spelling", ` ${BLOB} `, undefined, RAW],
    ["a changed reference is stored in its raw spelling", BLOB, "https://example.com/old.json", RAW],
    // Respelling an untouched reference would read as a new one and reset the sync state.
    ["an untouched browser link is sent back verbatim", BLOB, BLOB, BLOB],
    ["a cleared reference is omitted", "", RAW, undefined],
  ])("%s", async (_name, typed, stored, expected) => {
    const saveRequest = vi.fn().mockResolvedValue(undefined);
    const user = userEvent.setup();
    renderHarness(saveRequest, { ...emptyBlueprintForm(), sourceUrl: typed }, stored);

    await user.click(screen.getByRole("button", { name: "submit" }));

    await waitFor(() => expect(saveRequest).toHaveBeenCalledOnce());
    expect((saveRequest.mock.calls[0][0] as { sourceUrl?: string }).sourceUrl).toBe(expected);
  });
});
