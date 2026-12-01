import { describe, expect, test } from "vitest";
import AdrLink from "./AdrLink";
import { renderWithProviders, screen } from "../test/render";

describe("AdrLink", () => {
  test("an https address is an anchor showing its host and opening a new tab without an opener or referrer", () => {
    renderWithProviders(<AdrLink url="https://hammurabi.example/adr/42" adrKey="ADR-0042" />);
    const link = screen.getByRole("link", { name: "Open ADR (hammurabi.example): ADR-0042, opens in a new tab" });
    expect(link).toHaveAttribute("href", "https://hammurabi.example/adr/42");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
    expect(link).toHaveTextContent("Open ADR (hammurabi.example)");
  });

  test("the address itself is never shown, only the host", () => {
    renderWithProviders(<AdrLink url="https://hammurabi.example:8443/adr/42?secret=1" adrKey="ADR-0042" />);
    expect(screen.getByRole("link")).toHaveTextContent("Open ADR (hammurabi.example:8443)");
    expect(screen.queryByText(/secret/)).not.toBeInTheDocument();
  });

  test.each([
    "javascript:alert(1)",
    "data:text/html,<b>x</b>",
    "/relative/path",
    "not a url",
    "https:hammurabi.example/adr",
    " https://hammurabi.example/adr",
    "https://user:secret@hammurabi.example/adr",
  ])("%s renders no link and no text", (url) => {
    const { container } = renderWithProviders(<AdrLink url={url} adrKey="ADR-0042" />);
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
    expect(container.querySelector("a, button, [href]")).toBeNull();
    expect(screen.queryByText(/hammurabi|alert|relative|not a url/i)).not.toBeInTheDocument();
  });
});
