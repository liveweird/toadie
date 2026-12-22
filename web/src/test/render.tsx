/* eslint-disable react-refresh/only-export-components */
// -- test scaffolding: the wrapper exports helpers beside the component; fast-refresh is irrelevant under vitest
import { type ReactElement } from "react";
import { render, screen, within, type RenderOptions } from "@testing-library/react";
import { expect } from "vitest";
import { MantineProvider } from "@mantine/core";
import { MemoryRouter, type MemoryRouterProps } from "react-router-dom";
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { theme } from "../theme";

/** The app theme with reduced motion respected — paired with setup.ts's `matchMedia` wrapper (which answers the reduced-motion query Mantine's real `useReducedMotion` reads), every Transition completes synchronously. */
const TEST_THEME = { ...theme, respectReducedMotion: true };

interface Options extends Omit<RenderOptions, "wrapper"> {
  route?: NonNullable<MemoryRouterProps["initialEntries"]>[number];
  /** A client the test owns, to inspect its cache or observers; default a fresh one with retries off. */
  queryClient?: QueryClient;
}

export function renderWithProviders(ui: ReactElement, options: Options = {}) {
  const { route = "/", queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } }), ...rest } = options;
  return render(ui, {
    wrapper: ({ children }) => (
      <MantineProvider env="test" theme={TEST_THEME}>
        <QueryClientProvider client={queryClient}>
          <MemoryRouter initialEntries={[route]}>{children}</MemoryRouter>
        </QueryClientProvider>
      </MantineProvider>
    ),
    ...rest,
  });
}

/** The footer **Close** of a dialog: its header × has the same name (the theme gives it) and comes first. */
export function footerClose(dialog: HTMLElement = screen.getByRole("dialog")): HTMLElement {
  const [, footer, ...rest] = within(dialog).getAllByRole("button", { name: "Close" });
  expect(footer, "a dialog with a header × and one footer Close").toBeDefined();
  expect(rest).toEqual([]);
  return footer;
}

export * from "@testing-library/react";
