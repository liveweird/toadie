import { describe, expect, test } from "vitest";
import { screen } from "@testing-library/react";
import Fact from "./Fact";
import { renderWithProviders } from "../test/render";

const stackAlign = () => screen.getByText("A").parentElement?.style.getPropertyValue("--stack-align");

describe("Fact", () => {
  test("renders the caption above its value", () => {
    renderWithProviders(
      <Fact label="Status">
        <span>Ready</span>
      </Fact>,
    );
    expect(screen.getByText("Status").parentElement).toHaveTextContent(/^StatusReady$/);
  });

  test("stretches the value by default and aligns it only when asked", () => {
    const { rerender } = renderWithProviders(<Fact label="A">x</Fact>);
    expect(stackAlign()).toBe("stretch");
    rerender(
      <Fact label="A" align="flex-start">
        x
      </Fact>,
    );
    expect(stackAlign()).toBe("flex-start");
  });
});
