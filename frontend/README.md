# Poker Analytics Platform — Frontend

React + TypeScript UI (Vite), packaged as a desktop app with Tauri. It talks to the Spring Boot backend in `../backend` over local HTTP (`/api/v1`, see [`docs/10-api-design.md`](../docs/10-api-design.md)) and contains no business logic of its own.

## Commands

```
npm install
npm run dev        # Vite dev server on http://localhost:1420; /api is proxied to the backend on :8080
npm run build      # tsc type-check + production build
npm run tauri dev  # full desktop app (requires the Rust toolchain)
```

Start the backend first (`mvn spring-boot:run` in `../backend`) so the pages have data. There is no `test` or `lint` script yet.

## Layout

- `src/pages/` — one component per screen: Overview, Hands (+ hand detail and replay modals), Players, Live Session, Session History, Import; Statistics and Reports are still placeholders.
- `src/components/` — shared UI components.
- `src/api/` — the API client and the response types mirroring the backend DTOs.
- `src/theme.css` — design tokens of the approved UI design system ([`docs/12-ui-designs.md`](../docs/12-ui-designs.md)).
- `src-tauri/` — the Tauri desktop shell.

Routing uses `HashRouter`, which the packaged app's `file://` origin needs. Fonts and icons come from npm packages (`@fontsource/inter`, `@phosphor-icons/react`), not CDNs, so the app works offline.
