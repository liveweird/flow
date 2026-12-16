# Guided tutorials from the app header

- **Spec**: [tests/tutorials.spec.ts](../tests/tutorials.spec.ts)
- **Actors**: the seed administrator (`admin@flow.local`), whose access exposes every sidebar tutorial
- **Owns** (exclusive server-side state): nothing — tutorials and their locale check are read-only; the Polish check writes only this browser context's localStorage

## Scenario: tutorials explain every sidebar section from the header without changing application data

1. The administrator opens Home at a 320 px viewport.
   - *Expected*: **How this page works** fits in the header immediately before search and the account menu; it opens Home's two-step guide with progress, a focused **Next** action, **Exit tutorial**, and **All tutorials**.
2. They advance to Home's second step.
   - *Expected*: it adds a visual aid and offers **Back** and **Done**.
3. They open **All tutorials**.
   - *Expected*: the **Tutorials** library contains **Quick app tour** and one button for every seed administrator-visible sidebar leaf, in the shared Overview, Reports, and Administration order.
4. They start the quick app tour, exit it with Escape, then replay and complete it.
   - *Expected*: its four steps explain the shell's welcome, navigation, search, and account controls; either exit path closes the tour and returns focus to the header help button.
5. They reopen the library and choose **Data sources**, a lazy route not visited in this browser context.
   - *Expected*: the page loads before its two-step guide appears; one step includes a visual explanation, completion closes it, and focus returns to the header help button.
6. They open Estimated backlog with the shared fixture's team and a seven-day recency filter, then start the current-page guide.
   - *Expected*: the Flow metrics group's two-step tutorial opens in place, its second step has a visual aid, and the child report path plus its query remain unchanged throughout.
7. They open Changelog, which is outside the sidebar, and press the header's **Tutorials** button.
   - *Expected*: it opens the complete library directly; Escape closes it and returns focus to the launcher.
8. They set this browser context's locale to Polish and open the Flow metrics guide again.
   - *Expected*: the launcher reads **Jak działa ta strona**, progress reads **Krok 1 z 2**, and Escape returns focus without syncing the seed administrator's language.
9. The journey inspects API traffic after sign-in.
   - *Expected*: tutorials made no application-data mutation.

## Scenario: the illustrated guide and library are accessible on a short dark viewport

1. The administrator opens WIP in dark mode at 320 by 256 pixels and starts its guide.
   - *Expected*: Next is focused and fully visible. The search shortcut leaves the tutorial as the only open dialog.
2. They advance to the illustrated step.
   - *Expected*: Done is focused and fully visible. Axe reports no WCAG A/AA violations in the guide.
3. They open All tutorials.
   - *Expected*: Axe reports no WCAG A/AA violations in the library. Escape returns focus to the header help button.

## Not covered here (and why)

- **Every tutorial sentence and diagram label** — EN/PL locale parity checks that each string has a translation. This blackbox journey samples visual aids and checks that every sidebar entry appears in the library.
- **A regular user's reduced library** — tutorial availability is derived from the same permission-filtered navigation model; its unit coverage pins the filtering, while this administrator journey is the only session that can prove all sidebar sections in one read-only test.

## Reference views

These screenshots use an example workspace.

![The desktop tutorial library with Overview, Reports, and Administration guides](images/tutorial-library.png)

![A dark-mode mobile guide with a diagram showing active work, waiting, and resumed work](images/tutorial-flow-mobile.png)
