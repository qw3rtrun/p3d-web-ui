# p3d-web-ui

A self-hosted web UI for a farm of Marlin 3D printers. One Spring Boot application talks G-code to
each printer over TCP, keeps the state of each one, and serves a browser UI with a live farm
dashboard and a monitor page for each printer.

## Features

- **Farm dashboard**: every printer's connection, temperatures and job progress, live over a single
  SSE stream.
- **Printer monitor**: heaters and fan, a jog pad for X/Y/Z and the extruder, a raw G-code terminal,
  and the current print with pause, resume, cancel and emergency stop.
- **Storage**: G-code files on the server and on the printer's SD card in one list, with slicer
  thumbnails and metadata. Uploads can go straight to SD over Marlin's binary transfer.
- **Calibration**: corner levelling, probe-based bed levelling with the mesh drawn as a heatmap,
  and hotend PID autotune (`M303`), which you review before it is applied.
- **Slicer upload**: enough of OctoPrint's REST API is emulated that PrusaSlicer, OrcaSlicer and Cura
  can upload and print directly. Each printer has its own API key, and the key decides which
  printer gets the job.
- **Users and roles**: form sign-in, CSRF protection, and an ADMIN-only `/actuator`.

## Requirements

- JDK 25
- Nothing else. The Gradle wrapper is included, and the frontend build downloads its own Node.js.
- A Marlin printer (or emulator) reachable over TCP, e.g. through a serial-to-TCP bridge.

## Quick start

```bash
./gradlew :app:bootRun          # Windows: .\gradlew.bat :app:bootRun
```

Open <http://localhost:8080> and sign in as `admin` / `admin`. That account is created only when the
user table is empty. Change the password after you first sign in, or set your own before the first
start:

```bash
./gradlew :app:bootRun --args='--p3d.security.initial-admin.password=<password>'
```

Add a printer with a name, host and port. State is stored in an H2 file database at
`./data/printersdb`.

For local development, the `local` Spring profile signs every request in as admin:

```bash
./gradlew :app:bootRun --args='--spring.profiles.active=local'
```

### Building a jar

```bash
./gradlew :app:bootJar
java -jar app/build/libs/app-0.0.1-SNAPSHOT.jar
```

When a tag is pushed on `master`, CI builds the jar and attaches it to the GitHub release.

### Slicer setup

In the slicer, add an **OctoPrint** physical printer:

- **Host**: `http://<server>:8080/octoprint`
- **API key**: the key on the printer's edit page (sent as `X-Api-Key`)

## Modules

| Module | What it is |
|---|---|
| `:gcode` | Portable G-code core in dependency-free Kotlin: tokenizer, line framing, checksums, encoders, firmware-reply decoders, a strict dialect, a builder DSL, and Marlin's command set, generated from its docs (see `tools/marlin`) |
| `:backend:terminal` | Reactor Netty TCP transport: send window, backpressure, and reply framing |
| `:backend:core` | Domain: the printer aggregate and its lifecycle, command/event buses, jobs and scheduling, identity, JPA + Liquibase |
| `:backend:api` | Spring WebFlux REST and SSE endpoints |
| `:frontend:web-ui` | Thymeleaf pages with Vue 3 / TypeScript islands built by Vite, security, and the OctoPrint emulation |
| `:app` | The Spring Boot executable and the end-to-end integration tests |

## Development

```bash
./gradlew build                      # everything
./gradlew test                       # all tests
./gradlew :gcode:test --tests "*BlockReader*"
```

- `doc/specs/` holds the specs: [G-code](doc/specs/GCODE_spec.md),
  [strict G-code](doc/specs/STRICT_GCODE_spec.md) and
  [integration tests](doc/specs/INTEGRATION_TESTS_spec.md).
- Facts about the wire protocol are measured against a Marlin emulator on `localhost:8099`. The
  probes are `main` classes under `backend/terminal/src/test/java`, for example
  `./gradlew :backend:terminal:probeTemperature`.
- [`.junie/AGENTS.md`](.junie/AGENTS.md) is the developer guide: build, test and code conventions.
- [`.agents/`](.agents/README.md) holds the Claude Code agents and skills for each layer. After
  cloning, run `scripts\link-claude-config.cmd` to link them.
- Workflow: each task starts as a GitHub issue and gets its own branch, named with the issue number.
  It is merged to `master` by pull request.
