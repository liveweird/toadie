import { useContext } from "react";
import userEvent from "@testing-library/user-event";
import { useLocation, useNavigate } from "react-router-dom";
import { expect, test, vi } from "vitest";
import { renderWithProviders, screen, waitFor, within } from "../test/render";
import { TutorialContext } from "../tutorials/context";
import type { NavFeature } from "../utils/navigation";
import PageHeader from "./PageHeader";
import TutorialButton from "./TutorialButton";
import TutorialProvider from "./TutorialProvider";

vi.mock("./TutorialRunner", () => ({
  default: ({ feature, onClose }: { feature: boolean; onClose: () => void }) => (
    <button type="button" onClick={onClose}>{feature ? "End feature guide" : "End app tour"}</button>
  ),
}));

function DemoShell() {
  const { pathname } = useLocation();
  const navigate = useNavigate();
  const tutorials = useContext(TutorialContext);
  return (
    <>
      <button type="button" onClick={(event) => tutorials?.openLibrary(event.currentTarget)}>Choose a guide</button>
      <button type="button" onClick={() => void navigate(-1)}>Go back</button>
      <header><TutorialButton /></header>
      <PageHeader title={pathname} />
    </>
  );
}

test.each([
  { admin: false, conformance: false },
  { admin: false, conformance: true },
  { admin: true, conformance: false },
])("the library mirrors navigation gates ($admin admin, $conformance conformance)", async ({ admin, conformance }) => {
  const features = new Set<NavFeature>(conformance ? ["conformance"] : []);
  renderWithProviders(<TutorialProvider admin={admin} features={features}><DemoShell /></TutorialProvider>, { route: "/ontology/conformance" });
  const user = userEvent.setup();
  expect(Boolean(screen.queryByRole("button", { name: "How this page works" }))).toBe(conformance);
  expect(screen.queryByRole("button", { name: "End feature guide" })).not.toBeInTheDocument();
  await user.click(screen.getByRole("button", { name: "Choose a guide" }));
  const library = within(screen.getByRole("dialog", { name: "Tutorials" }));
  expect(library.getByRole("button", { name: "Hierarchy" })).toBeVisible();
  expect(library.getByRole("button", { name: "Entity matrix" })).toBeVisible();
  expect(Boolean(library.queryByRole("heading", { name: "Administration" }))).toBe(admin);
  expect(Boolean(library.queryByRole("button", { name: "Integration clients" }))).toBe(admin);
  expect(Boolean(library.queryByRole("button", { name: "Conformance" }))).toBe(conformance);
});

test("starting a guide by route allows its launch navigation and dismisses on browser Back", async () => {
  renderWithProviders(<TutorialProvider admin={false} features={new Set()}><DemoShell /></TutorialProvider>, { route: "/changelog" });
  const user = userEvent.setup();
  expect(screen.queryByRole("button", { name: "How this page works" })).not.toBeInTheDocument();
  await user.click(within(screen.getByRole("banner")).getByRole("button", { name: "Tutorials" }));
  await user.click(within(screen.getByRole("dialog", { name: "Tutorials" })).getByRole("button", { name: "Entity matrix" }));
  expect(await screen.findByRole("heading", { name: "/entity-matrix" })).toBeVisible();
  expect(await screen.findByRole("button", { name: "End feature guide" })).toBeVisible();
  await user.click(screen.getByRole("button", { name: "Go back" }));
  expect(screen.getByRole("heading", { name: "/changelog" })).toBeVisible();
  expect(screen.queryByRole("button", { name: "End feature guide" })).not.toBeInTheDocument();
  await waitFor(() => expect(within(screen.getByRole("banner")).getByRole("button", { name: "Tutorials" })).toHaveFocus());
});

test("the help button in the app header starts the current guide in place", async () => {
  renderWithProviders(<TutorialProvider admin={false} features={new Set()}><DemoShell /></TutorialProvider>, { route: "/entity-matrix" });
  const user = userEvent.setup();
  const help = within(screen.getByRole("banner")).getByRole("button", { name: "How this page works" });
  await user.click(help);
  await user.click(await screen.findByRole("button", { name: "End feature guide" }));
  expect(screen.getByRole("heading", { name: "/entity-matrix" })).toBeVisible();
});
