import { fireEvent, renderWithProviders, screen, within } from "../test/render";
import { Link, useLocation } from "react-router-dom";
import { describe, expect, test } from "vitest";
import TutorialButton from "./TutorialButton";
import PageHeader from "./PageHeader";
import { activeNavPath, visibleSections } from "../utils/navigation";

function Shell({ admin = false }: { admin?: boolean }) {
  const { pathname, search } = useLocation();
  const sections = visibleSections(admin);
  const active = activeNavPath(pathname, sections.flatMap((section) => section.items));
  return (
    <>
      <TutorialButton sections={sections} activeTo={active} />
      <PageHeader title="Current page" />
      <Link to="/changelog">Leave page</Link>
      <output>{pathname}{search}</output>
    </>
  );
}

describe("tutorials in the shell", () => {
  test("opens the group's tutorial on a report tab without changing the route or filters", async () => {
    renderWithProviders(<Shell />, { route: "/reports/backlog?touchedWithinDays=7" });
    const help = screen.getByRole("button", { name: "How this page works" });
    fireEvent.click(help);
    const step = await screen.findByRole("dialog", { name: "Find work that is waiting" });
    fireEvent.click(within(step).getByRole("button", { name: "Next" }));
    expect(await screen.findByRole("figure", { name: /work item moving through stages/ })).toBeVisible();
    expect(screen.getByText("/reports/backlog?touchedWithinDays=7")).toBeInTheDocument();
    fireEvent.click(screen.getByRole("button", { name: "Back" }));
    expect(await screen.findByRole("dialog", { name: "Find work that is waiting" })).toBeVisible();
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("the library lists only the viewer's pages and opens a different route before its guide", async () => {
    renderWithProviders(<Shell />, { route: "/changelog" });
    fireEvent.click(screen.getByRole("button", { name: "Tutorials" }));
    const library = screen.getByRole("dialog", { name: "Tutorials" });
    expect(within(library).queryByRole("button", { name: "Data sources" })).not.toBeInTheDocument();
    expect(within(library).queryByRole("button", { name: "Service tokens" })).not.toBeInTheDocument();
    fireEvent.click(within(library).getByRole("button", { name: "Teams" }));
    expect(screen.getByText("/teams")).toBeInTheDocument();
    const step = await screen.findByRole("dialog", { name: "Teams organize flow reporting" });
    fireEvent.click(within(step).getByRole("button", { name: "Exit tutorial" }));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  });

  test("a route change dismisses the active guide", async () => {
    renderWithProviders(<Shell admin />, { route: "/data-sources/42/profile" });
    fireEvent.click(screen.getByRole("button", { name: "How this page works" }));
    const step = await screen.findByRole("dialog", { name: "Connect Flow to delivery data" });
    expect(step).toBeVisible();
    fireEvent.click(screen.getByText("Leave page"));
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Tutorials" })).toBeInTheDocument();
  });
});
