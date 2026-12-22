import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { useForm } from "@mantine/form";
import userEvent from "@testing-library/user-event";
import { screen } from "@testing-library/react";
import EntitySourceFieldset from "./EntitySourceFieldset";
import { entitySourceResponse, pageOf } from "../test/fixtures";
import { jsonResponse, mockFetch } from "../test/http";
import { renderWithProviders } from "../test/render";
import type { EntityFormValues } from "../utils/entityForm";

const RAW = "https://raw.githubusercontent.com/acme/catalog/main/services.json";
const BLOB = "https://github.com/acme/catalog/blob/main/services.json";
const TEAMS = "https://example.test/teams.json";

function Host({ initial = "" }: { initial?: string }) {
  const form = useForm<EntityFormValues>({ initialValues: { sourceUrl: initial } as EntityFormValues });
  return <EntitySourceFieldset form={form} />;
}

describe("EntitySourceFieldset", () => {
  let stub: ReturnType<typeof mockFetch>;
  beforeEach(() => {
    localStorage.setItem("toadie.auth.token", "fake-token");
    stub = mockFetch([
      {
        match: "/api/v1/entity-sources",
        respond: () =>
          jsonResponse(
            200,
            pageOf([
              entitySourceResponse({ key: "a".repeat(64), sourceUrl: RAW, entityCount: 3 }),
              entitySourceResponse({ key: "b".repeat(64), sourceUrl: TEAMS, entityCount: 1 }),
            ]),
          ),
      },
    ]);
    vi.stubGlobal("fetch", stub);
  });
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
  });
  const field = () => screen.getByRole("combobox", { name: "Source URL" });

  test("asks for the addresses in use only when opened, and picking one says who else uses it", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    expect(stub).not.toHaveBeenCalled();
    await user.click(field());
    const option = await screen.findByRole("option", { name: new RegExp(RAW) });
    expect(option).toHaveTextContent("3 entities");
    await user.click(option);
    expect(field()).toHaveValue(RAW);
    expect(await screen.findByText(/3 entities already use this source/)).toBeInTheDocument();
  });

  test("typing narrows the list in the browser: the text is never sent", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(field());
    await screen.findByRole("option", { name: new RegExp(RAW) });
    await user.type(field(), "teams");
    expect(screen.getAllByRole("option")).toHaveLength(1);
    expect(stub.mock.calls).toHaveLength(1);
    expect(String(stub.mock.calls[0][0])).not.toContain("teams");
  });

  test("a browser link that will be stored as a known raw address joins it too; a new address joins nothing", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host />);
    await user.click(field());
    await screen.findByRole("option", { name: new RegExp(RAW) });
    await user.paste(BLOB);
    expect(await screen.findByText(/3 entities already use this source/)).toBeInTheDocument();
    await user.clear(field());
    await user.paste("https://example.test/new.json");
    expect(screen.queryByText(/already use/)).not.toBeInTheDocument();
  });

  test("the entity's own stored address joins nothing, and the open list still offers the others", async () => {
    const user = userEvent.setup();
    renderWithProviders(<Host initial={RAW} />);
    await user.click(field());
    expect(await screen.findAllByRole("option")).toHaveLength(2);
    expect(screen.queryByText(/already use/)).not.toBeInTheDocument();
  });
});
