import { Alert, Drawer, Modal } from "@mantine/core";
import { Notifications, notifications } from "@mantine/notifications";
import { useTranslation } from "react-i18next";
import { afterEach, describe, expect, it } from "vitest";
import i18n from "../i18n";
import { act, renderWithProviders, screen } from "./render";

// Mantine's close button (the ×) has no accessible name of its own. The ONE place that names it is the theme, for every
// dialog, drawer, toast and alert, so no call site passes a name and none can forget it.

const noop = () => {};
const SURFACES = {
  dialog: <Modal opened onClose={noop} title="Title" />,
  "dialog without a title": <Modal opened onClose={noop} />,
  drawer: <Drawer opened onClose={noop} title="Title" />,
  alert: <Alert title="Title" withCloseButton onClose={noop} />,
};

describe("accessible close button names", () => {
  afterEach(async () => {
    act(() => notifications.clean());
    await act(() => i18n.changeLanguage("en"));
  });

  it.each(Object.entries(SURFACES))("names the close button of a %s", (_, surface) => {
    renderWithProviders(surface);
    expect(screen.getByRole("button", { name: "Close" })).toBeInTheDocument();
  });

  it("names the close button of a toast", async () => {
    renderWithProviders(<Notifications />);
    act(() => {
      notifications.show({ message: "Saved" });
    });
    expect(await screen.findByRole("button", { name: "Close" })).toBeInTheDocument();
  });

  it("follows a language change while a dialog is open", async () => {
    function OpenDialog() {
      const { t } = useTranslation();
      return <Modal opened onClose={noop} title={t("common.action.save")} />;
    }
    renderWithProviders(<OpenDialog />);
    expect(screen.getByRole("button", { name: "Close" })).toBeInTheDocument();
    await act(() => i18n.changeLanguage("pl"));
    expect(screen.getByRole("button", { name: "Zamknij" })).toBeInTheDocument();
  });
});
