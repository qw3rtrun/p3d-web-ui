---
name: vue-ui-dev
description: >-
  Write or review the user interface of this repo - the Thymeleaf pages in
  `frontend/web-ui/src/main/resources/templates`, the TypeScript and Vue sources in
  `frontend/web-ui/src/frontend`, and the controllers that render them. Use for pages, Vue
  components, the SSE-driven dashboard and monitor views, the TS client that talks to
  `/api-*`, CSRF and sign-in handling in the browser, role-aware rendering, and the
  Vite/Gradle build that produces the assets. Enforces that the server is the authority on
  what a user may do, that the dashboard holds one stream and not one per printer, and that a
  control with no backend command is a backend change rather than a UI workaround.
---

# UI development

This skill covers the browser half of `frontend/web-ui`: the Thymeleaf templates, the
TypeScript/Vue sources under `src/frontend`, the static assets, and the controllers whose only job
is to render a page. The REST and SSE endpoints themselves are `spring-backend-dev`'s - **if the
task needs an endpoint that does not exist, that is a backend change, not something to work around
in the browser.** See *When a control has no command* below; it is the most common way this layer
goes wrong.

## The architecture, and what it is not

**Server-side rendering with interactive islands.** Thymeleaf renders the page - navigation,
layout, the data that is true at request time - and Vue components are mounted into it where the
page needs to *keep changing*: temperatures, connection state, job progress. 

**It is not a single-page application.** There is no client-side router, no client-side session, and
no "load an empty shell and fetch everything". Navigation is a normal HTTP request to a Thymeleaf
controller, which is what makes the server the authority on what each page may show, and what keeps
an unauthenticated visitor from ever receiving a page they cannot use.

Three consequences worth stating, because each one is a thing people reflexively add:

- **No client-side auth state.** The browser never holds a token, decodes a JWT, or decides whether
  somebody is logged in. A session cookie is sent automatically and the server answers 401 or a
  redirect; see *Signing in* below.
- **No duplicate model in the browser.** The vocabulary is `api`'s - `Descriptor`, `EventMessage`,
  `ConnectionStateChanged`. TypeScript types mirror those; they do not invent their own.
- **A component owns a region, not the page.** Mount points are explicit. If a whole page would be
  one Vue component, the page probably wanted to be a Thymeleaf template with one island in it.

**An island is not the same thing as a component.** Only what a page names in `data-p3d` goes in
`main.ts`'s `ISLANDS` map; everything else is an ordinary child. `CalibrationTab` is the worked
example - it is one island holding an accordion of calibrations, and each calibration
(`LevelBedCorners` today, more later) is a child mounted with **`v-if` on its row being open, never
`v-show`**. That is load-bearing rather than cosmetic: Bootstrap keeps every tab pane in the DOM
from page load, so a panel that subscribes to a stream and asks the machine where it is would do
both while nobody is looking at it. The open row is a Vue `ref` and not Bootstrap's `Collapse`,
because `Collapse` animates by measuring the element it opens and with `v-if` that element does not
exist yet - the two fight over it. Bootstrap's accordion *classes* are still used, driven by
`:class`.

## Where things live

```
frontend/web-ui/
  build.gradle                       the siouan frontend plugin drives npm; assembleScript = "run build"
  src/frontend/                      the TypeScript and Vue sources - this is the real UI source
    package.json                     vue 3.5, vite 8, typescript 6, vue-tsc
    vite.config.ts                   one entry -> build/dist/assets/p3d-ui.js, names NOT hashed
    src/
      main.ts                        entry: imports the theme CSS and Bootstrap, then mounts islands
      theme.ts                       the two sidebar controls nav.html hooks into, without jQuery
      theme/style.css                the admin theme, bundled into assets/p3d-ui.css
      api/types.ts                   the `api` vocabulary, mirrored in TypeScript
      api/client.ts                  the one place that talks to the server
      components/*.vue               the islands
  src/main/resources/templates/      Thymeleaf pages: container, nav, sidebar, dashboard,
                                     monitor, add, edit, login, profile
  src/main/resources/static/         images/ and NOTHING ELSE - four files the pages link by path
  src/main/java/.../frontend/
    mvc/MvcPrinterController         renders the pages
    *Controller                      REST and SSE - spring-backend-dev's half
    security/                        the filter chain, login page, CSRF model advice
```

**The build**: `./gradlew :frontend:web-ui:assembleFrontend` runs Vite, which writes
`build/dist`; `copyVueFiles` copies that into `build/resources/main/static`, so a built asset is
served from the same origin as the pages - which matters, because the session and CSRF cookies are
same-origin.

**Everything a page loads is either `/assets/**` or a webjar.** Vite emits exactly two files,
`assets/p3d-ui.js` (Vue, Bootstrap, the islands, the theme behaviour) and `assets/p3d-ui.css`, so
a template links one stylesheet and one script. `src/main/resources/static` holds four images and
is otherwise empty; nothing is generated into it, and nothing new should be added to it - a new
asset belongs in `src/frontend`, where the build can see it.

## IMPORTANT - the server decides, the UI reflects

Roles are VIEWER, OPERATOR and ADMIN (plan item D3). The filter chain enforces them; **the UI must
never be the enforcement**. Hiding a button is a courtesy to the user, not a control: anybody can
issue the request anyway, and the server answers 403.

So:

- **Render what the user may do, and let the server refuse the rest.** A viewer should not see a
  "heat nozzle" control, because offering an action that will fail is a bad interface - but the
  reason it is safe is the filter chain, not the `v-if`.
- **The current user reaches a template as `${currentUser}` and `${currentRole}`**, put there by
  `PageModelAdvice`, not an endpoint the browser calls - the no-client-side-auth-state rule above,
  applied to rendering.
- **A 403 is a bug in the UI, not in the user.** It means the page offered something the role
  cannot do. A 401 is different and normal - the session expired.

## Talking to the server

**One module does it.** `src/frontend/src/api/client.ts` is where `fetch` and `EventSource` live, and
every component goes through it. That is what keeps the three rules below from having to be
remembered at each call site.

### CSRF: every write carries a header

The farm authenticates with a **session cookie**, because `EventSource` cannot set an
`Authorization` header - a bearer token would mean credentials in a query string. A
cookie-authenticated API needs CSRF protection, so:

- the server issues a readable `XSRF-TOKEN` cookie;
- every non-GET request must echo it back as the `X-XSRF-TOKEN` header;
- a Thymeleaf `<form>` must carry the hidden field by hand -
  `th:name="${_csrf.parameterName}" th:value="${_csrf.token}"` - because WebFlux has no
  `RequestDataValueProcessor` and Thymeleaf will *not* add it for you. A form without it is
  rejected 403 by the very filter that issued the token, on a page that looks completely normal.

A page on another origin can make the browser send the cookie but cannot read it to build the
header; that is the whole mechanism, and it is why the token must travel in a header and not only
in a cookie.

### Signing in, and the 401

Sign-in is a normal form POST to `/login` handled by Spring Security. There is nothing for the UI
to implement beyond the page.

**A `fetch` that receives 401 must send the browser to `/login`.** It must not try to render the
response: the entry point answers machine callers (`/api-*`, `/actuator`) with a bare 401 precisely
so a fetch does not follow a redirect and receive *200 and a page of HTML* that it then tries to
parse as JSON. `client.ts` handles this once, centrally.

Sign-out is a **POST** to `/logout` with the CSRF field, never a link - a GET would let any page on
the internet sign a user out with an `<img>` tag.

### Streams: one for the farm, one per open monitor page

| Page | Stream | Why |
|---|---|---|
| Dashboard | `GET /api-farm/stream` | **One** subscription for every printer |
| Monitor (one printer) | `GET /api-printer/{id}/stream` | That machine only |

**Never open one `EventSource` per printer on the dashboard.** That is the mistake plan item D2
exists to undo: `PrinterControl.updates(id)` instantiates a reactor as a side effect, so forty
rows on a page would dial forty printers that nobody asked to connect. The farm stream opens
nothing.

**The rule for the Monitor page is not "one stream per tab" either: it is one `/stream`
subscription per printer page, shared across every island that watches it.** `monitor.html`
mounts `PrinterMonitor.vue` (Overview), `StorageTab.vue` and `SettingsTab.vue` as three separate
Vue islands, but Bootstrap keeps every tab pane in the DOM from load - CSS-hidden, not
conditionally rendered - so all three `onMounted` hooks fire immediately regardless of which tab
is showing, and until #166 each one called `watchPrinter(uuid, ...)` on its own, opening three
identical `EventSource`s at the *same* `/api-printer/{id}/stream` from one page load. `watchPrinter`
in `client.ts` now pools by uuid and reference-counts the listeners on it: the first caller opens
the connection, every later caller for that uuid only adds a listener to it, and it closes only
when the last of them unsubscribes. A component still calls `watchPrinter` and still owns closing
what it opened in `onUnmounted` exactly as before - the sharing is invisible at the call site by
design, so a fourth island can be added later without anyone having to remember the pool exists.

**A persistent `EventSource` is a connection that never gives its slot back, and this app has no
TLS - count them per origin, not per page.** Issue #162: one Monitor page tab was already holding
three identical connections to `/stream` (Overview, Storage, Settings, before #166 pooled them) and
opened a fourth, unconditionally on mount, to `TerminalTab.vue`'s own `/terminal/stream`. Two
browser tabs on the *same* printer therefore held eight permanently-open SSE connections to one
origin at once - not four, which is what #162 counted at the time by looking at `PrinterMonitor.vue`
alone and missing that Storage and Settings each already contributed their own copy of `/stream` -
which can exceed a browser's own per-origin HTTP/1.1 connection cap (Chrome's is about six) and hang
the second tab's own page load behind them - confirmed by live reproduction: `curl`, which pools
nothing, served the same five concurrent connections (two tabs' worth of both streams, plus a page
load) instantly, and a thread dump taken at that moment showed the printer's own
`p3d-printer-<uuid>`/`p3d-listener-<uuid>` threads idle, not blocked - so the server was never the
bottleneck. Confirmed separately: this app serves plain HTTP/1.1 cleartext (no `server.ssl`, no
`server.http2.enabled` in `application.properties`), and a browser will not negotiate h2c without
TLS, so enabling h2c server-side would not have helped even if it were configured.

**The fix has two parts, and each closes a different gap.** `TerminalTab.vue` opens
`/terminal/stream` lazily - the first time the Terminal pane is actually shown (`shown.bs.tab`), not
on mount - and leaves it open for the rest of the page's life rather than closing it again on hide,
for one line of reasoning: closing and reopening would re-trigger the console's
`replay().limit(256)` scrollback on every revisit, and `TerminalTab.vue`'s transcript is not cleared
on resubscribe, so repeated close/open would duplicate lines rather than merely cost a connection.
That answers *when* to open a per-printer stream. `watchPrinter`'s pool (#166) answers a different
question - *how many* copies of the same stream a page opens regardless of timing - and the two
together cut the worst case (both tabs' operators viewing every tab) from eight connections to two:
one shared `/stream` per tab plus one `/terminal/stream` per tab, each opened once no matter how
many islands or panes ask for it. **Any new per-printer stream this page grows needs both questions
asked before it ships**: does it need to be open before the user looks, or can it wait for the
tab/panel that uses it to actually be shown - and if more than one island on the page will want it,
does it go through a pool like `watchPrinter`'s rather than each island dialling its own.

**The farm stream opens with a snapshot** - the current state of every machine - and then carries
live events, so a page can draw itself from the stream alone instead of fetching a list and then
subscribing, which has a gap where an event goes missing.

Both carry the same envelope, so one handler shape works for both:

```ts
type EventMessage = { id: string; type: string; event: unknown }
```

`id` is the machine, `type` is the event's simple class name, `event` is its payload.

### The event type names are a contract with code the compiler cannot see

`EventStreamContractTest` in `frontend/web-ui/src/test/java` pins the JSON. It exists because this
broke once already in production-shaped silence: the UI switched on `"TemperatureReported"` while
the stream had started carrying `"OkTemperatureRs"`, so every reading fell through the `if` and the
page simply stopped updating. Nothing in the build noticed.

**Add a case to that test whenever the UI starts depending on a new `type` string.** It is the only
thing that will fail when somebody renames an event class.

**The five `PidTune*` strings are the worked example of doing that** (#178):
`theAutotuneRepliesCarryTheirNamesAndTheFieldsTheUiReads` and the three tests beside it pin all five
type strings and every field `PidAutotune.vue` reads, including which of `ku`/`tu` and `cycle`/`of`
are null and when. Note the order it happened in - the UI was written against a contract fixed in
the issue, *ahead* of the `:gcode` decoder, so for a while those strings existed only in `types.ts`
and in one component's `case` labels. **That gap is the window in which a rename is free and
silent**; the rows close it, and a UI built ahead of its decoder is not finished until they exist.

**A reply arrives under `:gcode`'s own class name (no duplicate model, per above), and one reading
can have two of them.** The stream carries `BareTemperatureRs` (an `M155` auto-report) and
`OkTemperatureRs` (the answer to an `M105`) for the same thing, plus `PositionRs`, `ErrorRs` and so
on. Match a family with a helper - `isTemperature(type)` in `types.ts` - rather than writing one of
the names, which is the exact shape of the bug above.

**The farm's own events are the facts no firmware has a word for, and this page deliberately no
longer lists them.** Anything a machine said comes back as a `GRs`; what is left for `api.msg` to
name is what only the host knows - a connection moving, a session boundary, a block accepted or a
window's worth abandoned, how far an upload to a card has got, a machine joining or leaving the
farm. **The enumeration is `EventMessageCatalogueTest` in `:backend:api`**, which reads the
*compiled* package - `ManagementEvents.kt` is one file holding several types - and fails the build
when something there is classified as neither travelling as an `EventMessage.event` nor explicitly
not travelling, with a reason. Read that test; a list in prose here is the thing that keeps being
wrong. `EventMessage`'s javadoc and `api.msg`'s `package-info` both went stale on
`SdUploadProgressed` (#69), `MockPrinter`'s census went stale (#61), `spring-backend-dev`'s own
sentence was a fifth copy (#72), and **the sentence that used to be in this spot named three of
what was then six members and is seven today** (#74) - while `StorageTab.vue` was already
switching on one of the three it omitted.

**What this layer owes is the consequence, not the list: a new member there needs a `case` here or
a written decision not to have one** - a type in `types.ts`, the `case` in a component, and a row
in `EventStreamContractTest` pinning the `type` string, or a paragraph like the one below saying
why not and where it will go instead. A member with neither is the silent failure the whole
arrangement exists to catch.

**The two block events have no `case`, and that is decided rather than forgotten.**
`BlockAcknowledged` **never reaches a browser at all**: `PrinterState.on(BlockAcknowledged)`
consumes it - it sets `blocksInFlight` and is the one reply that moves `ONLINE -> IDLE` - and does
not republish it, so a `case` would be dead code with no `type` string for the contract test to
pin. What it exists to disambiguate is already here in a renderable form: acknowledgements stopping
is a machine that stays `BUSY` or never reaches `IDLE`, which arrives as `ConnectionStateChanged`;
and `inFlight` reaches a person as `JobProgress.inFlight` and `blocksAccepted()`, carried on
`JobProgressed`, which `JobFeeder` publishes on a timer **because per-block is faster than anything
should render** - four blocks in flight on a hundred-thousand-block file is a frame per few
milliseconds per machine, on the one stream the whole farm shares.

`BlocksAbandoned` *is* republished, so a `case` would fire - and would say the same thing twice.
The `Error:`/`Resend:` that always precedes it has already faulted the connection, which the page
shows, and `JobFeeder.watchForAbandonedBlocks` already fails the job with the sentence an operator
needs - *"N block(s) this host had already framed were abandoned and never reached the machine"* -
which lands on `Job.reason`. On the monitor page, raw, it is a block count with no job to attach it
to.

**Both belong to a jobs surface that does not exist yet.** `JobController` is mounted at
`/api-jobs` and nothing under `src/frontend/src` mentions it: no client method, no type, no
component. When it is built, the queue and a failed job's reason come from `GET /api-jobs`, and
live progress **needs a backend change before the browser can have it** - `JobProgressed` lives in
`api.jobs`, travels on the Spring bus only, is never wrapped in an `EventMessage`, and is outside
what `EventMessageCatalogueTest` covers, so putting it on the farm or per-printer stream is
`spring-backend-dev`'s work. Do not reach around that with a `case` for the raw block events; see
*When a control has no command* for the same rule in the outbound direction.

**Still true as of #147, and do not mistake the feature below for it closing.** `SdPrinting`/
`SdNotPrinting` - `M27`'s two answers, with a `case` in `PrinterMonitor.vue` and `FarmDashboard.vue`
now - are a *different* print entirely: whatever is already on the card, started by `/sd/print`
(`M23`+`M24`) or by the printer's own screen, which the farm polls for every three seconds
(`spring-backend-dev`'s `SdStatusPoll`) because nothing on this farm's firmware reports it
unasked. A `Job` is a row created by a host `POST`, fed line by line by `JobFeeder`, and cannot be
what a printer's own screen started - the two are structurally different prints, not one feature in
two states of completion. `/api-jobs` is still unmounted here. Pause/Resume/Stop on the monitor page
are `M25`/`M24`/`M524`, the firmware's own card-print verbs, and not `JobService.pause`/`resume`/
`cancel` - **there is no event that distinguishes a paused card print from a running one** (`M27`
answers the same `SD printing byte` either way), so Resume is offered whenever a print is open and
Pause/Stop whenever one is, with no sharper gate invented for either. Elapsed/remaining time on the
bar are watched-since-this-tab-opened, not since the print started - Marlin's `M31` arrives as an
unstructured `EchoMessage` with no typed reply behind it yet, so a correct elapsed figure starts with
a `ReportPrintTime` reply in `:gcode`, not with more arithmetic here.

**A reading's `target` and `power` are nullable, and null is not zero.** A build that reports no
target has not been asked for one; a target of zero is a heater on its way off. The server used to
flatten the first into the second before the browser saw it and no longer does, so a control that
renders `target` has to handle null itself.

**A panel showing what the server holds about a session marks itself stale on `SessionStarted`,
and never re-reads by itself.** That event - empty payload, one per established link, ahead of the
`ConnectionStateChanged` announcing the link - is the only thing that says the server has forgotten
the previous session. Do not infer it from a state: a dropped link that is still wanted is retried,
so the journey across a pulled cable is `IDLE -> CONNECTING -> ONLINE -> IDLE` and `OFFLINE` never
arrives. The rule and the reasoning live once, in `useSessionScope` (`src/session.ts`), with
`PreviousSession.vue` as the words it shows; a panel keeps its values rather than blanking them,
and offers its existing Read/Refresh rather than firing one - `POST /api-printer/**` is
OPERATOR/ADMIN, so an automatic re-read is a 403 for the viewer who most needs the mark, and N open
tabs would be N `M503`/`M20` bursts on one serial line. A new such panel writes four lines:
`useSessionScope(props.uuid, () => ...)` naming what it must discard (a half-typed edit, a request
whose answer will never come), `observe(message)` at the top of its stream handler, `renewed()`
where fresh data lands, and `<PreviousSession v-if="stale" what="…"/>`.

## The controls that exist

`client.ts` carries the whole command surface, and it is the application's vocabulary rather than
G-code: temperature (hotend, bed, on-demand read, auto-report), `home`, `move`, `moveToBedCorner`,
`setFanSpeed`, `storeSettings`, `requestPosition`, and the two halves of a PID autotune -
`startPidAutotune` and `applyPidConstants`.

Three things a control has to get right, because the browser is where the unit is chosen:

- **Fan speed is Marlin's 0..255, not a percentage.** Show a percentage to the person and convert
  at the control, so only one unit travels.
- **An omitted axis is not zero.** Send only the axes being moved: zero in relative mode means "do
  not move this axis" and in absolute mode means "go to the origin".
- **`relative: true` is what a jog button means.** The operator knows nothing about where the
  machine is, and the server sends the mode switch around the move so the browser never has to.

**The answer to `requestPosition` arrives on the event stream** as `PositionRs`, not from the
call. There is no auto-report for position the way `M155` auto-reports temperature, so ask on
demand and after a move - never on a timer, which fills a busy printer's command queue with
questions while it is trying to print.

**`moveToBedCorner` is one call carrying three moves, and splitting it into three `move` calls is a
bug** (#175). Hop to `travelZ`, cross to `(x, y)` at that height, descend to `checkZ`: the server
applies the list as one task, and between three separate calls another tab's jog can be scheduled -
leaving the nozzle crossing the bed at the check height. So when a sequence is only correct in
order, it belongs in one endpoint; a browser cannot hold that lock. Send whole numbers whole - the
server stringifies the bound `BigDecimal` straight into the G-code, so `5` becomes `Z5` where `5.0`
becomes `Z5.0`.

**A long-running operation with no cancel is a thing this surface now has, and `startPidAutotune` is
the shape of it** (#178). `POST /pid/autotune` with `{heater, target, cycles}` begins an `M303`; the
POST resolving means accepted-and-queued, and everything it has to say arrives on the printer stream
as `PidTuneStarted`, `PidTuneCycle`, `PidTuneResult` and then `PidTuneFinished` or `PidTuneFailed`
(all five declared in `types.ts`). Four facts a control over it must respect, each measured by
`PidAutotuneProbe` against MarlinSim on 2026-11-30:

- **Nothing cancels it.** `M108` and `M104 S0` were both written into a live run; neither aborted it,
  and both were queued and acknowledged *after* it ended. So **do not render a Cancel button** - warn
  beforehand and name `emergencyStop()` (`M112`, out of band past the send window), which halts the
  whole machine and needs a reconnect. A run also blocks the queue for its whole duration, so other
  controls are gated while one is open.
- **A result is not applied by itself.** `M503`'s stored `M301` was byte-identical before and after a
  *completed* run, so `POST /pid/apply` with `{kp, ki, kd}` is a separate, explicit operator action -
  and one that must disable again once used, since the constants describe the thermal state they were
  measured in. That endpoint carries the `M500` as well as the `M301`, measured through it: `M503`
  before read `M301 P46.30 I15.23 D35.19`, the POST was answered `Settings Stored`, and `M503` after
  read `M301 P44.56 I14.28 D34.75` - so a control over it may honestly say "and save".
- **Count the events, do not read the counters.** `PidTuneCycle.cycle`/`of` are null on the later
  cycles (the numbering comes from an `//action:` notice glued to the `bias:` line, which the last
  cycle does not carry), and `PidTuneResult` arrives once per cycle from cycle 3 onward, converging -
  the latest is the estimate, and only `PidTuneFinished` makes it applicable.
- **The hotend and nothing else, permanently** (#180): `M303 E-1` answers `Bad heater id` and `M304`
  is an unknown command on this firmware, so there is no heater selector and no stubbed bed option.

`PidAutotune.vue` is the worked example, and the one panel whose own progress readout shows a
**current temperature with no target**: an autotune drives the heater without setting one, so the
reading says `/0.00` for the whole run and a "current of target" bar has nothing to draw.

**There is no homed flag on this wire.** `M114` answers a plausible-looking position before any
`G28` with nothing saying it is untrusted, so a panel that issues *absolute* moves has to track
homing itself, from the `PositionRs` that `G28` sends just before its own `ok` (measured: three
`echo:busy: processing` keepalives then the position, 6778 ms end to end). That attribution is a
heuristic - the stream says nothing about which command a position answers - so the gate must also
close when the link does, and the badge is the host's belief rather than a firmware fact.

## Your own account, and everybody else's

`/api-users` is ADMIN-only on purpose: reading the list of accounts is reconnaissance and creating
one is privilege granting. That left a farm where a viewer could not change their own password at
all, so `/profile` is the one narrow hole in it - **your own password, and nothing else**.

**The current password is verified, and that is not ceremony.** Without it a session someone walked
away from is not merely a session, it is the account: whoever holds it sets a new password and the
owner is locked out. Requiring the old one means a borrowed session expires instead of becoming
permanent.

The profile page is Thymeleaf, not an island: a username, a role and a form, none of which keep
changing.

## When a control has no command

The detail page's controls - homing, moving an axis, a fan, saving settings - are **application
commands**, not raw G-code. A browser never sends G-code text.

The chain is: a request-body record in `frontend/command` whose `toMarlin()` builds the `:gcode`
command -> a `POST` endpoint on `PrinterController` -> an arm in `PrinterState.onCommand` that
actually sends it -> the transport.

`frontend/command` carries the same six commands listed under *The controls that exist* above -
`storeSettings` travels as `M500`. **Anything beyond that needs the backend chain built first**,
and `:gcode` almost certainly already has the command - what is missing is the endpoint and the
aggregate's arm.

Note that nothing in the chain is compiler-checked end to end: a payload that translates correctly
but hits no arm in `PrinterState.onCommand` compiles and is dropped at runtime with one WARN line.
The same is true inbound - a reply the transport propagates still never reaches a browser unless
the aggregate has a case for it. Both are written up in `spring-backend-dev`.

**Do not work around this in the browser.** There is no endpoint that accepts G-code text and there
must not be one: it would hand any operator the ability to send arbitrary commands to a heater,
bypassing every check the endpoints exist to make. The payload records are the browser's shape on
purpose - the server speaks G-code behind them, and the browser does not. If a control needs a
command that does not exist, say so and build it on the backend - that is `spring-backend-dev`'s
work.

## TypeScript and Vue rules

- **Vue 3 `<script setup lang="ts">`** with the Composition API - the now-removed POC's global-build
  `defineComponent` style (see *Known debt*) is not a pattern to copy.
- **`vue-tsc` must pass.** It is part of `npm run build`, so a type error fails the Gradle build.
  That is the UI's equivalent of the backend's compiler check and it is the reason the islands are
  TypeScript rather than JavaScript.
- **Props and events are typed.** `defineProps<{...}>()` and `defineEmits<{...}>()`, never the
  runtime-array forms, or the types stop being checked.
- **No `any` on anything that came from the server.** Parse into a declared type at the boundary -
  in `client.ts` - so a shape change is a type error in one place rather than an undefined at
  render time.
- **A component unsubscribes what it subscribed.** `onUnmounted` closes listeners it added; this
  repository's rule that everything created has an owner that releases it applies to an
  `EventSource` listener as much as to a socket.
- **Keep the theme's markup.** The pages are built on an existing Bootstrap admin theme; a
  component that renders into one should use the same classes rather than bringing its own styling,
  or the page ends up half in one design and half in another.

## Documentation duty

The code should document itself; the comment block must not be the obstacle to reading it.

- **One block, at the top of `<script setup>`.** A component's rationale - why it exists, what it
  gates on, what it got wrong in the POC - belongs in a single doc comment before the imports settle,
  not spread one paragraph per ref and handler. A `const open = ref(false)` earns no comment; a
  `watch` that exists only to stop a reading fighting an operator's drag (`TemperatureControl.vue`)
  earns one line saying why, not a paragraph.
- **A prop's type annotation is its documentation.** `canControl?: boolean` says what it is; it does
  not need a sentence repeating that. Comment a prop only when the type cannot carry the fact -
  `target: number | null` where null and zero mean different things to the firmware.
- **The facts worth writing down, in this layer, are the ones nothing else checks:** the `type`
  string an `EventMessage` carries (`types.ts`, pinned by `EventStreamContractTest`), the
  `/api-printer/{id}` and `/api-manager` paths a client file documents, and the one-stream-per-farm
  rule - say each once, where the contract lives, not again at every call site.
- **A `//` one-liner for a single unusual line** - a unit conversion, a reason a field is sent as a
  flag and not a value - is worth more than a paragraph above the function it sits in.

## Which side a thing belongs on

The test is **does it keep changing**, not "is it data".

- **Firmware, capabilities and the declared spec are rendered by Thymeleaf.** They are true at
  request time and static afterwards, so an island there would open a fetch to re-learn what the
  server already knew when it rendered the page. The monitor page's machine panel is plain
  `th:each` over `printer.profile.firmware()`.
- **Temperature, connection state, position and job progress are islands.** They change while
  somebody is looking.

### Two Thymeleaf traps, each of which cost a 500

**A derived boolean on a record is `isX()` to Thymeleaf and `x` in JSON.** `MachineProfile` has
`isKnown()`; the JSON says `"known": false`, so a template written from the payload says
`${printer.profile.known()}` and the page answers 500 - *"Method known() cannot be found on type
MachineProfile"*. Read the record, not the payload.

**`${param.x}` is an empty list when the parameter is absent, not null - and Thymeleaf reads that
as true.** So `th:if="${param.error}"` renders the block on a URL with no query string at all, and
`param.error[0]` inside it throws *"The collection has '0' elements"*. Check emptiness explicitly:
`th:if="${not #lists.isEmpty(param.error)}"`.

**A redirect is not evidence the page works.** Both of those sat behind passing tests, because the
tests drove the POST and asserted its `Location` and never rendered what it pointed at. When a
controller redirects with a result in the query string, assert the **rendered page** for every
value it can carry.

## Testing

- **`vue-tsc`** on every build - see above.
- **Vitest** (`*.test.ts`) in `check`, as `:frontend:web-ui:testFrontend`.
- **`EventStreamContractTest`** for anything the UI reads out of the stream by name.
- **The pages are verified by running.** This repository's convention is that findings are proved
  with real output, and for the UI that means the assembled application, a browser or `curl`, and a
  printer or the simulator - not a screenshot of a component in isolation. A control is done when
  it has moved a real machine.

## Known debt

- ~~**The POC and the real UI exist side by side.**~~ **Gone.** `static/js/component/*.js`,
  `static/js/lib/client.js` and `printer-state.js` are deleted, and the
  `printer`/`connection`/`client`/`vue` entries are out of `container.html`'s import map, which now
  carries Bootstrap only. The entry is kept because the *shape* of the mistake is worth
  remembering: the two static pages that appeared to block removal, `pages/index_old.html` and
  `pages/index_new.html`, turned out to import `./js/printer.js` and `./js/component/printer.js` -
  paths that resolve under `/pages/` and **have never existed**. They had been dead since the POC
  moved, and a grep for the filename made them look like live callers. **Check that a reference
  resolves before treating it as a dependency.**
- ~~**There is no test runner for the TypeScript.**~~ **Gone.** Vitest suites sit beside the
  sources (`*.test.ts`) and `check` runs them as `:frontend:web-ui:testFrontend` (#221), so CI
  fails on a broken one. A component with real logic in it wants a suite there.
- **The theme ships a lot of dead markup.** Unused dropdowns, fake notification counts and demo
  charts came with it. Leave them alone unless the task touches them; removing them wholesale is
  its own change.
- **The bundled theme stylesheet is 598 KB and most of it is unreachable.** It styles an auth
  flow, a chat panel, a calendar and an email client none of which exist here, and it asks for
  background images under `/images/auth/` and `/images/dashboard/` that were never shipped - so
  those `url()`s 404 today exactly as they did when it was served from `/static`. Tree-shaking CSS
  needs a tool that can see the Thymeleaf templates, which Vite cannot.
- **No user-management page beyond `/profile`'s own-password hole** (see *Your own account, and
  everybody else's*) - creating an operator or resetting somebody else's password is still
  `/api-users` over `curl`.
- **Changing a password does not sign out that user's other sessions.** Sessions are rows now, so
  the fix is reachable - delete the user's other rows on a change - but it is not done, and until
  it is, a password change does not evict whoever prompted it.
- **The machine panel goes stale while the page is open.** It is server-rendered (see *Which side a
  thing belongs on*), and firmware/capabilities are only learned when a machine first connects, so
  connecting a machine while looking at its page leaves the panel empty until a reload. The honest
  fix is to re-render on `MachineJoinedFarm`-style news rather than to poll, and it is not worth it
  until somebody is actually bothered.
- **A fan speed is what this page last asked for, not a reading.** Marlin does not report fan speed
  the way it reports a temperature, so the control is labelled "requested" and is wrong the moment
  a print's own `M106` changes it.
- **Nothing stops a jog driving the toolhead into a frame.** The backend does not validate a move
  against the declared bed volume and neither does the UI, so the step buttons will happily walk a
  machine past its limits. Checking it needs tracked position for relative moves; see the backend
  skill's debt.
