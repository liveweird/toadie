import { afterEach, describe, expect, test, vi } from "vitest";
import userEvent from "@testing-library/user-event";
import { Menu } from "@mantine/core";
import { renderWithProviders, screen, waitFor } from "../test/render";
import { showSuccessToast } from "../utils/toast";
import EntityLinkMenuItems from "./EntityLinkMenuItems";

vi.mock("../utils/toast", () => ({ showSuccessToast: vi.fn() }));

function renderMenu() {
  return renderWithProviders(
    <Menu opened withinPortal={false}>
      <Menu.Target>
        <button type="button">trigger</button>
      </Menu.Target>
      <Menu.Dropdown>
        <EntityLinkMenuItems blueprint="repository" identifier="org/repo" />
      </Menu.Dropdown>
    </Menu>,
  );
}

describe("EntityLinkMenuItems", () => {
  afterEach(() => vi.clearAllMocks());

  test("Open links to the entity page (the query form for a slash), Copy link writes the absolute address and toasts", async () => {
    const user = userEvent.setup();
    renderMenu();

    expect(screen.getByRole("menuitem", { name: "Open" })).toHaveAttribute(
      "href",
      "/entities/view?blueprint=repository&identifier=org%2Frepo",
    );
    expect(screen.getByRole("menuitem", { name: "Versions" })).toHaveAttribute(
      "href",
      "/entities/versions?blueprint=repository&identifier=org%2Frepo",
    );
    await user.click(screen.getByRole("menuitem", { name: "Copy link" }));

    await waitFor(() => expect(showSuccessToast).toHaveBeenCalledWith("Link copied"));
    expect(await navigator.clipboard.readText()).toBe(
      `${window.location.origin}/entities/view?blueprint=repository&identifier=org%2Frepo`,
    );
  });

  test("omits Copy link when the browser has no Clipboard API, and never toasts", () => {
    const original = Object.getOwnPropertyDescriptor(window.navigator, "clipboard");
    Object.defineProperty(window.navigator, "clipboard", { value: undefined, configurable: true });
    try {
      renderMenu();
      expect(screen.getByRole("menuitem", { name: "Open" })).toBeInTheDocument();
      expect(screen.getByRole("menuitem", { name: "Versions" })).toBeInTheDocument();
      expect(screen.queryByRole("menuitem", { name: "Copy link" })).not.toBeInTheDocument();
      expect(showSuccessToast).not.toHaveBeenCalled();
    } finally {
      if (original) Object.defineProperty(window.navigator, "clipboard", original);
      else Reflect.deleteProperty(window.navigator, "clipboard");
    }
  });

  test("a clipboard write the browser refuses shows nothing", async () => {
    const user = userEvent.setup();
    renderMenu();
    vi.spyOn(navigator.clipboard, "writeText").mockRejectedValue(new Error("denied"));

    await user.click(screen.getByRole("menuitem", { name: "Copy link" }));
    await Promise.resolve();
    expect(showSuccessToast).not.toHaveBeenCalled();
  });
});
