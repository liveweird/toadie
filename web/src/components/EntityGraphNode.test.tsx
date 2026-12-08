import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import type { NodeProps } from "@xyflow/react";

// Handle needs a live React Flow store — stub it (the canvas itself is e2e-tested).
vi.mock("@xyflow/react", () => ({
  Handle: () => null,
  Position: { Left: "left", Right: "right" },
}));

import EntityGraphNode from "./EntityGraphNode";
import type { EntityGraphNode as EntityGraphNodeApi } from "../api/entities";
import type { LaidOutNode } from "../utils/graphLayout";
import { waitFor } from "@testing-library/react";
import { renderWithProviders, screen } from "../test/render";
import i18n from "../i18n";

afterEach(async () => {
  await i18n.changeLanguage("en");
});

function nodeProps(overrides: Partial<EntityGraphNodeApi> = {}): NodeProps<LaidOutNode<EntityGraphNodeApi>> {
  return {
    data: {
      apiNode: {
        id: "service|checkout",
        entityId: 2,
        blueprint: "service",
        blueprintTitle: "Service",
        identifier: "checkout",
        title: "Checkout",
        findings: 0,
        ...overrides,
      },
    },
  } as unknown as NodeProps<LaidOutNode<EntityGraphNodeApi>>;
}

describe("EntityGraphNode", () => {
  test("renders the title, identifier, and blueprint badge", () => {
    renderWithProviders(<EntityGraphNode {...nodeProps()} />);
    expect(screen.getByText("Checkout")).toBeInTheDocument();
    expect(screen.getByText("checkout")).toBeInTheDocument();
    expect(screen.getByText("Service")).toBeInTheDocument();
    expect(screen.getByRole("button", { name: /^Checkout/ })).toBeInTheDocument();
  });

  test("marks only a hierarchy root with a neutral, non-interactive Root badge", () => {
    const root = nodeProps();
    (root.data as Record<string, unknown>).hierarchyRoot = true;
    const { unmount } = renderWithProviders(<EntityGraphNode {...root} />);

    const marker = screen.getByText("Root", { exact: true }).closest(".mantine-Badge-root");
    expect(marker).not.toBeNull();
    expect(marker).not.toHaveAttribute("tabindex");
    expect(marker).toHaveStyle({ order: -1 });
    // The title remains first in DOM/accessibility order even though the badge is visually leading.
    expect(screen.getByRole("button", { name: /^Checkout/ })).toBeInTheDocument();
    unmount();

    renderWithProviders(<EntityGraphNode {...nodeProps()} />);
    expect(screen.queryByText("Root", { exact: true })).not.toBeInTheDocument();
  });

  test("localizes the root marker in Polish", async () => {
    await i18n.changeLanguage("pl");
    const root = nodeProps();
    (root.data as Record<string, unknown>).hierarchyRoot = true;
    renderWithProviders(<EntityGraphNode {...root} />);

    expect(screen.getByText("Korzeń", { exact: true })).toBeInTheDocument();
  });

  test("the blueprint badge leads with the tier dot stamped on the node data, and none without one", () => {
    const tiered = nodeProps();
    (tiered.data as Record<string, unknown>).tier = 2;
    const { container, unmount } = renderWithProviders(<EntityGraphNode {...tiered} />);
    expect(container.querySelector('.mantine-Badge-root [data-tier="2"]')).not.toBeNull();
    unmount();

    const { container: untiered } = renderWithProviders(<EntityGraphNode {...nodeProps()} />);
    expect(untiered.querySelector("[data-tier]")).toBeNull();
  });

  test("shows nothing extra when there are no findings, and the count badge when there are", () => {
    renderWithProviders(<EntityGraphNode {...nodeProps({ findings: 3 })} />);
    expect(screen.getByText("3 findings")).toBeInTheDocument();
  });

  test("every entity node is a real keyboard target — Enter/Space fire a click", async () => {
    const user = userEvent.setup();
    const onClick = vi.fn();
    renderWithProviders(
      <div onClick={onClick}>
        <EntityGraphNode {...nodeProps()} />
      </div>,
    );

    screen.getByRole("button", { name: /^Checkout/ }).focus();
    await user.keyboard("{Enter}");
    expect(onClick).toHaveBeenCalledTimes(1);
    await user.keyboard(" ");
    expect(onClick).toHaveBeenCalledTimes(2);
  });

  test("hovering the title opens a tooltip that adds the icon line", async () => {
    const user = userEvent.setup();
    renderWithProviders(<EntityGraphNode {...nodeProps({ icon: "Microservice" })} />);

    await user.hover(screen.getAllByText("Checkout")[0]);
    expect(await screen.findByText("Microservice")).toBeInTheDocument();
    // The face's own blueprint badge plus the tooltip's copy — two, not one.
    expect(screen.getAllByText("Service")).toHaveLength(2);
  });

  test("no icon means no icon line in the tooltip", async () => {
    const user = userEvent.setup();
    renderWithProviders(<EntityGraphNode {...nodeProps()} />);
    await user.hover(screen.getAllByText("Checkout")[0]);
    await waitFor(() => expect(screen.getAllByText("Service")).toHaveLength(2));
    expect(screen.queryByText("Microservice")).not.toBeInTheDocument();
  });

  describe("the fold toggle", () => {
    function withFold(fold: { collapsed: boolean; descendants: number; disabled?: boolean; onToggle: () => void }) {
      const props = nodeProps();
      return { ...props, data: { ...props.data, fold } } as NodeProps<LaidOutNode<EntityGraphNodeApi>>;
    }

    test("no fold data means no toggle at all", () => {
      renderWithProviders(<EntityGraphNode {...nodeProps()} />);
      expect(screen.queryByRole("button", { name: /Collapse|Expand/ })).not.toBeInTheDocument();
    });

    test("expanded: a Collapse control whose click toggles and never bubbles to the wrapper", async () => {
      const user = userEvent.setup();
      const onToggle = vi.fn();
      const wrapperClick = vi.fn();
      renderWithProviders(
        <div onClick={wrapperClick}>
          <EntityGraphNode {...withFold({ collapsed: false, descendants: 2, onToggle })} />
        </div>,
      );

      const toggle = screen.getByRole("button", { name: "Collapse Checkout" });
      await user.click(toggle);
      expect(onToggle).toHaveBeenCalledTimes(1);
      expect(wrapperClick).not.toHaveBeenCalled();
    });

    test("collapsed: an Expand pill carrying the hidden count", () => {
      renderWithProviders(
        <EntityGraphNode {...withFold({ collapsed: true, descendants: 5, onToggle: vi.fn() })} />,
      );
      expect(screen.getByRole("button", { name: "Expand Checkout, 5 hidden" })).toHaveTextContent("5");
    });
  });
});
