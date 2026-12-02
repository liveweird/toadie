import { afterEach, describe, expect, test, vi } from "vitest";
import RuleInstructions from "./RuleInstructions";
import { optionalChunkLoading } from "../utils/optionalChunk";
import { renderWithProviders, screen } from "../test/render";

// The hashed chunk is gone (a tab loaded before a redeploy): the dynamic import rejects.
vi.mock("./RuleInstructionsMarkdown", () => {
  throw new Error("Failed to fetch dynamically imported module");
});

afterEach(() => {
  vi.restoreAllMocks();
});

describe("RuleInstructions when its chunk cannot be loaded", () => {
  test("shows the instructions as plain pre-wrapped text, uninterpreted, instead of failing the page", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    const text = "Rotate the <service-name>-tls secret\n\n* not a list [x](https://a.example/)";
    renderWithProviders(<RuleInstructions text={text} />);
    const shown = await screen.findByText(/Rotate the <service-name>-tls secret/);
    expect(shown.textContent).toBe(text);
    expect(shown).toHaveStyle({ whiteSpace: "pre-wrap" });
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(screen.queryByRole("listitem")).not.toBeInTheDocument();
    expect(screen.queryByText("Something went wrong")).not.toBeInTheDocument();
  });

  test("the global chunk-reload recovery has stood aside by then, and is armed again once the load settled", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    renderWithProviders(<RuleInstructions text="plain" />);
    await screen.findByText("plain");
    expect(optionalChunkLoading()).toBe(false);
  });
});
