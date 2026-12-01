import { StrictMode } from "react";
import { afterEach, beforeEach, describe, expect, test, vi } from "vitest";
import { Route, Routes, useLocation } from "react-router-dom";
import { RedirectIfAuthed } from "../auth";
import SessionBoundary from "../components/SessionBoundary";
import { clearSession } from "../api/session";
import { jsonResponse } from "../test/http";
import { renderWithProviders, screen, waitFor } from "../test/render";
import SsoCallback from "./SsoCallback";

const SESSION = {
  token: "access-sso",
  expiresAt: 1,
  refreshToken: "refresh-sso",
  refreshExpiresAt: 2,
  userId: 9,
  roles: [],
  disabledFeatures: ["MFA"],
  language: "en",
};

function LocationProbe() {
  const location = useLocation();
  return <output data-testid="location">{location.pathname + location.search + location.hash}</output>;
}

function renderCallback(hash = "#code=hand-off-1", productionBoundary = false) {
  const callback = productionBoundary
    ? <RedirectIfAuthed><SsoCallback /></RedirectIfAuthed>
    : <><SsoCallback /><LocationProbe /></>;
  const routes = (
    <Routes>
      <Route path="/login/sso" element={callback} />
      <Route path="*" element={<LocationProbe />} />
    </Routes>
  );
  return renderWithProviders(
    <StrictMode>
      {productionBoundary ? <SessionBoundary>{routes}</SessionBoundary> : routes}
    </StrictMode>,
    { route: `/login/sso${hash}` },
  );
}

describe("SsoCallback", () => {
  beforeEach(() => vi.stubGlobal("fetch", vi.fn()));
  afterEach(() => {
    vi.unstubAllGlobals();
    localStorage.clear();
    sessionStorage.clear();
  });
  const fetchMock = () => vi.mocked(globalThis.fetch);

  test("exchanges once in StrictMode, scrubs the fragment and restores a safe saved path", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem("flow.sso.returnTo", "/teams?page=2#row");
    renderCallback();

    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/teams?page=2#row"));
    expect(fetchMock()).toHaveBeenCalledTimes(1);
    const [url, init] = fetchMock().mock.calls[0];
    expect(url).toBe("/api/v1/login/sso/exchange");
    expect(JSON.parse((init as { body: string }).body)).toEqual({ code: "hand-off-1" });
    expect(localStorage.getItem("flow.auth.token")).toBe("access-sso");
    expect(sessionStorage.getItem("flow.sso.returnTo")).toBeNull();
  });

  test("strips the one-time code before a pending exchange resolves", async () => {
    fetchMock().mockReturnValue(new Promise(() => undefined));
    renderCallback();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login\/sso$/));
  });

  test("opens the deep link after publishing credentials remounts the app", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem("flow.sso.returnTo", "/teams?page=2#row");
    renderCallback(undefined, true);

    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent("/teams?page=2#row"));
    expect(fetchMock()).toHaveBeenCalledOnce();
    expect(screen.queryByText(/single sign-on link is no longer valid/i)).not.toBeInTheDocument();
  });

  test("rejects an external saved return location", async () => {
    fetchMock().mockResolvedValue(jsonResponse(200, SESSION));
    sessionStorage.setItem("flow.sso.returnTo", "//evil.example/steal");
    renderCallback();
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/$/));
  });

  test("does not replace a newer session when the exchange completes late", async () => {
    let respond!: (response: Response) => void;
    fetchMock().mockReturnValue(new Promise<Response>((resolve) => { respond = resolve; }));
    renderCallback();
    await waitFor(() => expect(fetchMock()).toHaveBeenCalledTimes(1));
    clearSession();
    respond(jsonResponse(200, SESSION));
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login$/));
    expect(localStorage.getItem("flow.auth.token")).toBeNull();
  });

  test("does not replace a session created while reading the exchange body", async () => {
    let finishBody!: (body: typeof SESSION) => void;
    const response = jsonResponse(200, {});
    const parseBody = vi.spyOn(response, "json").mockReturnValue(new Promise((resolve) => { finishBody = resolve; }));
    fetchMock().mockResolvedValue(response);
    renderCallback();
    await waitFor(() => expect(parseBody).toHaveBeenCalledOnce());
    localStorage.setItem("flow.auth.token", "newer-access");
    finishBody(SESSION);
    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login$/));
    expect(localStorage.getItem("flow.auth.token")).toBe("newer-access");
  });

  test("does not spend the hand-off over a session established while the browser was at Okta", async () => {
    localStorage.setItem("flow.auth.token", "newer-access");
    localStorage.setItem("flow.auth.refreshToken", "newer-refresh");
    renderCallback();

    await waitFor(() => expect(screen.getByTestId("location")).toHaveTextContent(/^\/login$/));
    expect(fetchMock()).not.toHaveBeenCalled();
    expect(localStorage.getItem("flow.auth.token")).toBe("newer-access");
  });

  test("401 reports an invalid hand-off and offers the sign-in page", async () => {
    fetchMock().mockResolvedValue(jsonResponse(401, { title: "Unauthorized", status: 401 }));
    renderCallback();
    expect(await screen.findByText(/single sign-on link is no longer valid/i)).toBeInTheDocument();
    expect(screen.getByRole("link", { name: "Back to sign in" })).toHaveAttribute("href", "/login");
  });

  test("429 reports throttling", async () => {
    fetchMock().mockResolvedValue(jsonResponse(429, { title: "Too Many Requests", status: 429 }));
    renderCallback();
    expect(await screen.findByText("Too many attempts. Try again shortly.")).toBeInTheDocument();
  });

  test.each(["", "#code=", "#other=1"])("a missing code (%s) does not call the exchange", async (hash) => {
    renderCallback(hash);
    expect(await screen.findByText(/single sign-on link is no longer valid/i)).toBeInTheDocument();
    expect(fetchMock()).not.toHaveBeenCalled();
  });
});
