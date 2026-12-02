import { describe, expect, test } from "vitest";
import { renderWithProviders, screen } from "../test/render";
import EntityPropertyValue from "./EntityPropertyValue";

describe("EntityPropertyValue", () => {
  test("an unset value is a dimmed dash", () => {
    renderWithProviders(<EntityPropertyValue value={undefined} definition={{ type: "string" }} />);
    expect(screen.getByText("—")).toBeInTheDocument();
  });

  test("an http(s) url is an anchor that opens in a new tab with no opener", () => {
    renderWithProviders(<EntityPropertyValue value="https://docs.example/x" definition={{ type: "string", format: "url" }} />);
    const link = screen.getByRole("link", { name: "https://docs.example/x (docs.example), opens in a new tab" });
    expect(link).toHaveAttribute("href", "https://docs.example/x");
    expect(link).toHaveAttribute("target", "_blank");
    expect(link).toHaveAttribute("rel", "noreferrer");
  });

  test.each([
    ["a url string", "javascript:alert(1)", { type: "string", format: "url" } as const],
    ["a data uri", "data:text/html,<b>x</b>", { type: "string", format: "url" } as const],
    ["a labeled-url", { url: "javascript:alert(1)", displayText: "Click me" }, { type: "object", format: "labeled-url" } as const],
    ["an item of a url array", ["javascript:alert(1)"], { type: "array", items: { type: "string", format: "url" } } as const],
  ])("%s with a javascript: address yields no anchor", (_name, value, definition) => {
    const { container } = renderWithProviders(<EntityPropertyValue value={value} definition={definition} />);
    expect(container.querySelector("a")).toBeNull();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });

  test("a labeled-url shows its display text", () => {
    renderWithProviders(
      <EntityPropertyValue
        value={{ url: "https://a.example/run", displayText: "Runbook" }}
        definition={{ type: "object", format: "labeled-url" }}
      />,
    );
    expect(screen.getByRole("link", { name: "Runbook (a.example), opens in a new tab" })).toHaveAttribute("href", "https://a.example/run");
  });

  test("a labeled-url naming another site still shows the real host beside its text", () => {
    renderWithProviders(
      <EntityPropertyValue
        value={{ url: "https://evil.example/x", displayText: "https://bank.example/login" }}
        definition={{ type: "object", format: "labeled-url" }}
      />,
    );
    const link = screen.getByRole("link", { name: "https://bank.example/login (evil.example), opens in a new tab" });
    expect(link).toHaveTextContent("https://bank.example/login(evil.example)");
  });

  test("a plain url shows no host hint, since its text is the address itself", () => {
    renderWithProviders(<EntityPropertyValue value="https://a.example/run" definition={{ type: "string", format: "url" }} />);
    expect(screen.getByRole("link")).toHaveTextContent(/^https:\/\/a\.example\/run$/);
  });

  test("format team values link to the team page; format user stays text", () => {
    renderWithProviders(
      <>
        <EntityPropertyValue value="payments" definition={{ type: "string", format: "team" }} />
        <EntityPropertyValue value="ada@example.com" definition={{ type: "string", format: "user" }} />
      </>,
    );
    expect(screen.getByRole("link", { name: "payments" })).toHaveAttribute("href", "/entities/_team/payments");
    expect(screen.getByText("ada@example.com")).toBeInTheDocument();
    expect(screen.queryByRole("link", { name: "ada@example.com" })).not.toBeInTheDocument();
  });

  test.each(["yaml", "markdown", "proto"])("format %s is shown as source text in a code block", (format) => {
    const { container } = renderWithProviders(<EntityPropertyValue value={"# title\n*x*"} definition={{ type: "string", format }} />);
    expect(container.querySelector("pre")).not.toBeNull();
    expect(container.querySelector("h1, em")).toBeNull();
  });

  test("a colourised enum value is a badge, a boolean a True/False badge, an array its entries", () => {
    renderWithProviders(
      <>
        <EntityPropertyValue value="gold" definition={{ type: "string", enum: ["gold"], enumColors: { gold: "gold" } }} />
        <EntityPropertyValue value={false} definition={{ type: "boolean" }} />
        <EntityPropertyValue value={["a", "b"]} definition={{ type: "array", items: { type: "string" } }} />
      </>,
    );
    expect(screen.getByText("gold")).toBeInTheDocument();
    expect(screen.getByText("False")).toBeInTheDocument();
    expect(screen.getByText("a")).toBeInTheDocument();
    expect(screen.getByText("b")).toBeInTheDocument();
  });

  test("a value with a finding is dimmed text and never a link", () => {
    renderWithProviders(
      <EntityPropertyValue plain value="https://docs.example/x" definition={{ type: "string", format: "url" }} />,
    );
    expect(screen.getByText("https://docs.example/x")).toBeInTheDocument();
    expect(screen.queryByRole("link")).not.toBeInTheDocument();
  });
});
