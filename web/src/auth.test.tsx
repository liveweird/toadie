import { afterEach, describe, expect, test, vi } from "vitest";
import { act } from "@testing-library/react";
import { Route, Routes, useLocation } from "react-router-dom";
import { QueryClient } from "@tanstack/react-query";
import { renderWithProviders, screen } from "./test/render";
import {
  RedirectIfAuthed,
  RequireAuth,
  bindQueryCacheToAuthBoundary,
  consumeSignedOut,
  flagSignedOut,
  persistSignedOutFlag,
  notifyAuthChange,
} from "./auth";

const TOKEN_KEY = "toadie.auth.token";

function Secret() {
  const location = useLocation();
  return <div>secret page <output>{location.pathname + location.search + location.hash}</output></div>;
}

function TestRoutes() {
  return (
    <Routes>
      <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      <Route element={<RequireAuth />}>
        <Route path="/secret" element={<Secret />} />
        <Route path="/entities/view" element={<Secret />} />
        <Route path="/entities/:blueprint/:identifier" element={<Secret />} />
      </Route>
    </Routes>
  );
}

describe("route guards", () => {
  afterEach(() => sessionStorage.clear());

  test("RequireAuth redirects an anonymous visitor to /login", () => {
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("login page")).toBeInTheDocument();
  });

  test("restores the complete internal deep link after authentication", () => {
    renderWithProviders(<TestRoutes />, { route: "/secret?blueprint=_team#quality-probe" });
    expect(screen.getByText("login page")).toBeInTheDocument();

    act(() => {
      localStorage.setItem(TOKEN_KEY, "token");
      notifyAuthChange();
    });

    expect(screen.getByText("secret page")).toBeInTheDocument();
    expect(screen.getByText("/secret?blueprint=_team#quality-probe")).toBeInTheDocument();
  });

  // The entity page's two public addresses (2.44.0) carry hostile characters in the path or the query: they must come back byte for byte.
  test.each([
    ["the encoded path form", "/entities/service/it%27s%2B1%3D2%3A3%40x"],
    ["a trailing-dot identifier", "/entities/service/v1%2E"],
    ["the query form", "/entities/view?blueprint=repository&identifier=org%2Frepo%5Cx%27s"],
  ])("restores %s verbatim after authentication", (_name, link) => {
    renderWithProviders(<TestRoutes />, { route: link });
    expect(screen.getByText("login page")).toBeInTheDocument();

    act(() => {
      localStorage.setItem(TOKEN_KEY, "token");
      notifyAuthChange();
    });

    expect(screen.getByText("secret page")).toBeInTheDocument();
    expect(screen.getByText(link)).toBeInTheDocument();
  });

  test("RequireAuth renders the outlet for an authenticated visitor", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(<TestRoutes />, { route: "/secret" });
    expect(screen.getByText("secret page")).toBeInTheDocument();
  });

  test("RedirectIfAuthed bounces an authenticated visitor off /login", () => {
    localStorage.setItem(TOKEN_KEY, "token");
    renderWithProviders(
      <Routes>
        <Route path="/" element={<div>home page</div>} />
        <Route path="/login" element={<RedirectIfAuthed><div>login page</div></RedirectIfAuthed>} />
      </Routes>,
      { route: "/login" },
    );
    expect(screen.getByText("home page")).toBeInTheDocument();
  });

  test("the signed-out flag is one-shot", () => {
    flagSignedOut();
    expect(consumeSignedOut()).toBe(true);
    expect(consumeSignedOut()).toBe(false);
  });

  test("a flag persisted by an earlier page is read and removed once", () => {
    // The page that left for the provider wrote its own mark; this document's differs.
    sessionStorage.setItem("toadie.signedOut", "an-earlier-page");
    expect(consumeSignedOut()).toBe(true);
    expect(sessionStorage.getItem("toadie.signedOut")).toBeNull();
    expect(consumeSignedOut()).toBe(false);
  });

  test("the leaving page never eats the flag it persisted for the returning one", () => {
    flagSignedOut();
    persistSignedOutFlag();
    // The SPA's own redirect to /login may render Login more than once before the page unloads.
    expect(consumeSignedOut()).toBe(true);
    expect(consumeSignedOut()).toBe(false);
    expect(consumeSignedOut()).toBe(false);
    expect(sessionStorage.getItem("toadie.signedOut")).not.toBeNull();
    sessionStorage.removeItem("toadie.signedOut");
  });

  test("blocked storage reads as no flag and never throws", () => {
    const blocked = () => {
      throw new Error("blocked");
    };
    vi.stubGlobal("sessionStorage", { getItem: blocked, setItem: blocked, removeItem: blocked });
    try {
      expect(() => persistSignedOutFlag()).not.toThrow();
      expect(consumeSignedOut()).toBe(false);
    } finally {
      vi.unstubAllGlobals();
    }
  });
});

describe("bindQueryCacheToAuthBoundary", () => {
  test("clears the query cache when the auth lifecycle fires, and stops once unsubscribed", () => {
    const client = new QueryClient();
    client.setQueryData(["thing"], { hello: "world" });
    expect(client.getQueryData(["thing"])).toEqual({ hello: "world" });

    const unsubscribe = bindQueryCacheToAuthBoundary(client);
    notifyAuthChange();
    expect(client.getQueryData(["thing"])).toBeUndefined();

    unsubscribe();
    client.setQueryData(["thing"], { hello: "again" });
    notifyAuthChange();
    expect(client.getQueryData(["thing"])).toEqual({ hello: "again" });
  });
});
