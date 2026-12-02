import { useState } from "react";
import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import RuleInstructions from "./RuleInstructions";
import { renderWithProviders, screen } from "../test/render";

// The renderer loads, then throws while rendering.
vi.mock("./RuleInstructionsMarkdown", () => ({
  default: () => {
    throw new Error("renderer crashed");
  },
}));

afterEach(() => {
  vi.restoreAllMocks();
});

describe("RuleInstructions when the renderer throws", () => {
  test("its own boundary shows the plain text and the surrounding dialog keeps working", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    const user = userEvent.setup();
    function Dialog() {
      const [note, setNote] = useState("");
      return (
        <div>
          <input aria-label="note" value={note} onChange={(event) => setNote(event.currentTarget.value)} />
          <RuleInstructions text={"Check **this**"} />
        </div>
      );
    }
    renderWithProviders(<Dialog />);
    const shown = await screen.findByText("Check **this**");
    expect(shown).toHaveStyle({ whiteSpace: "pre-wrap" });
    // Not the app-wide crash screen: the rest of the dialog is alive.
    expect(screen.queryByText("Something went wrong")).not.toBeInTheDocument();
    await user.type(screen.getByRole("textbox", { name: "note" }), "ok");
    expect(screen.getByRole("textbox", { name: "note" })).toHaveValue("ok");
  });
});
