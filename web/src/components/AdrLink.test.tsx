import { describe, expect, test } from "vitest";
import AdrLink from "./AdrLink";
import { renderWithProviders, screen } from "../test/render";

describe("AdrLink", () => {
  test("an https address is an anchor opening a new tab without an opener or referrer", () => {
    renderWithProviders(<AdrLink url="https://hammurabi.example/adr/42" adrKey="ADR-0042" />);
    const link = screen.getByRole("link", { name: "Open ADR-0042 in a new tab" });
    expect(link).toHaveAttribute("href", "https://hammurabi.example/adr/42");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
  });

  test.each(["javascript:alert(1)", "data:text/html,<b>x</b>", "/relative/path", "not a url", "https://user:secret@hammurabi.example/adr"])(
    "%s is shown as plain text, never as a link",
    (url) => {
      renderWithProviders(<AdrLink url={url} adrKey="ADR-0042" />);
      expect(screen.queryByRole("link")).not.toBeInTheDocument();
      expect(screen.getByText(url)).toBeInTheDocument();
    },
  );
});
