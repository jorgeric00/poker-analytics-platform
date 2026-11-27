# Poker Analytics Platform

A local-first desktop poker tracker and analysis tool: import your hand histories, get professional statistics, replay hands, and follow your sessions live — without needing the cloud.

## Vision

Compete with established trackers (PokerTracker, Hand2Note) through:

- A modern, fast user experience
- Professional cash and tournament statistics, always recalculable from the raw hand histories
- Hand replay
- Live session tracking
- AI-assisted insights and optional cloud features later on — never required

Raw hand histories are the single source of truth; every statistic, report and graph is reproducible from them. See [`docs/03-product-vision.md`](docs/03-product-vision.md).

## Status

**Phase 9 — Implementation, in progress.** The design phases (product map, query catalog, analytics engine, storage strategy, data model, API design) are written; see the [roadmap](docs/00-development-roadmap.md) and the task-level [development tracking](docs/11-development-tracking.md).

Working today:

- **Import** of hand histories, with the room auto-detected from each file:
  - cash games from 6 rooms (PokerStars, Winamax, PartyPoker, 888/Pacific, iPoker, Winning Poker Network);
  - Winamax tournaments (MTT and Expresso) and Winamax tournament summaries (buy-in, finish place, winnings);
  - PokerStars tournaments (MTT/SNG) — hands only, since PokerStars exports no summary document.
- **All 10 MVP statistics**:
  - cash: VPIP, PFR, 3-Bet, Flop C-Bet, Fold vs Flop C-Bet, Hands, Stack in BB, BB/100;
  - tournaments: ROI% and an approximated ICM Bubble Factor.
- **Five screens**: Overview, Hands (with Hand Replay), Players, Live Session (real-time detection of new PokerStars cash hands) and Session History.

Not built yet: the Statistics and Reports screens, the HUD / table overlay, desktop packaging (backend as a Tauri sidecar), PokerStars tournament results (ROI), and tournaments for the other rooms. The five screens have been checked in a real browser (not yet inside the packaged Tauri window); the global filter bar on top of them is not functional yet.

### Support by room and game type

| Room | Cash | Tournaments (MTT/SNG) | Spin&Go-style |
|---|---|---|---|
| PokerStars | ✅ imported — validated with real hands | ✅ imported — public sample hands only; no summary document, so no ROI yet | ❌ not distinguishable yet |
| Winamax | ✅ imported — reference fixtures only | ✅ imported with summaries — validated with real hands | ✅ Expresso imported — real hands |
| PartyPoker | ✅ imported — reference fixtures only | ❌ | ❌ |
| 888 / Pacific | ✅ imported — reference fixtures only | ❌ | ❌ |
| iPoker Network | ✅ imported — reference fixtures only | ❌ | ❌ |
| Winning Poker Network | ✅ imported — reference fixtures only | ❌ | ❌ |

"Reference fixtures" are sample hands ported from the parser library credited below; "real hands" are actual exported hand histories. Details per room and format: [`docs/11-development-tracking.md`](docs/11-development-tracking.md).

## Tech stack

- **Backend**: Java 25, Spring Boot 3.5 (modular monolith), Maven
- **Storage**: DuckDB (hands and analytics) + SQLite (application data), both embedded, migrated with Flyway
- **Frontend**: React + TypeScript (Vite), packaged as a desktop app with Tauri

Architecture decisions are recorded as ADRs in [`docs/decisions/`](docs/decisions/).

## Repository layout

```
backend/    Spring Boot application: import (parsers + import engine), storage, analytics, REST API
frontend/   React + TypeScript UI, Tauri desktop shell
docs/       Roadmap, product and technical design documents, ADRs, development tracking
```

## Running locally

### Backend (`backend/`)

```
mvn compile
mvn test                      # full test suite
mvn test -Dtest=ClassName     # a single test class
mvn spring-boot:run           # API on http://localhost:8080
```

Requires JDK 25. If several JDKs are installed and Maven complains about `JAVA_HOME`, point it at JDK 25 for the command, e.g. `JAVA_HOME="/path/to/jdk-25" mvn test`.

Configuration lives in `backend/src/main/resources/application.yml`:

- database file locations (`app.storage.*`);
- the folder watched for live sessions (`app.live-session.*`, off by default);
- your own nicknames per room (`app.hero.nicknames.<room>`). With a list set for a room, hands exported by other nicknames are imported with that player as an opponent, and their tournament summaries are skipped.

### Frontend (`frontend/`)

```
npm install
npm run dev        # Vite dev server on http://localhost:1420, proxies /api to the backend on 8080
npm run build      # type-check + production build
npm run tauri dev  # full desktop app (requires the Rust toolchain)
```

## Documentation

All design lives in [`docs/`](docs/), as a dependency chain from vision to API (see [`docs/01-documentation-structure.md`](docs/01-documentation-structure.md)):

- [Development roadmap](docs/00-development-roadmap.md) and [development tracking](docs/11-development-tracking.md)
- [Product vision](docs/03-product-vision.md), [architecture](docs/04-architecture.md), [product map](docs/05-product-map.md)
- [Query catalog](docs/06-query-catalog.md), [analytics engine](docs/07-analytics-engine.md), [storage strategy](docs/08-storage-strategy.md), [data model](docs/09-data-model.md), [API design](docs/10-api-design.md)
- [Architecture decision records](docs/decisions/)

## Development workflow

The project is **design-first** ([`docs/02-development-workflow.md`](docs/02-development-workflow.md)): a change is documented before it is implemented, and a change isn't done until its documentation matches it. Larger decisions get a new ADR; accepted ADRs are never edited. Work happens on `develop` (feature branches for larger changes) and reaches `main` only through pull requests.

## Credits

The hand-history parsers are a Java re-implementation based on the parsing behavior and sample fixtures of [HHSmithy/PokerHandHistoryParser](https://github.com/HHSmithy/PokerHandHistoryParser) (MIT License). See [`THIRD-PARTY-NOTICES.md`](THIRD-PARTY-NOTICES.md).
