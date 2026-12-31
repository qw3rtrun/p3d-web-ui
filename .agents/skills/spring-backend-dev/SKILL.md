---
name: spring-backend-dev
description: >-
  Write or review the Spring application submodels of this repo - `api`, `core`,
  `printer-management`, `frontend` and `app`. Use for WebFlux controllers and SSE/WebSocket endpoints, Spring
  wiring and configuration, JPA entities and repositories, Liquibase changelogs, Spring Modulith
  module boundaries and their verification, the command/query and event buses, the printer aggregate
  and its lifecycle, and anything that joins a blocking persistence layer to a non-blocking web
  layer. Enforces the rule that nothing blocking runs on an event loop, that a module boundary is
  declared and verified rather than assumed, and that routing a message is the business of whatever
  acts on it. Does NOT cover `:gcode` (that is `low-level-protocol-dev`) or `:backend:terminal` (that is
  `reactive-transport-dev`).
---

# Spring backend development

This skill covers the five submodels of `doc/sub_boundaries.txt`: `api`, `core`,
`printer-management`, `frontend` and `app`. It is Java 25 with Spring Boot 4.1, WebFlux, Spring Data JPA,
Liquibase, Spring Modulith 2.1 and Lombok, with Kotlin available and used in one file so far.

The two modules it does *not* cover have their own skills and their own, different rules.
`:gcode` is dependency-free portable Kotlin where malformed input is a value and nothing throws;
`:backend:terminal` is plain Reactor with no Spring in it at all. **If the task is in either, stop
and say so** rather than applying this skill's rules to them.

## The layering rule

**A Gradle module is not a Modulith module, and after the merge most of them are not.** There are
six Gradle modules and eight Modulith modules; the table below is the build, and the one in
*Spring Modulith - the declared structure* is the architecture. Do not confuse them.

| Gradle module | Holds | May depend on |
|---|---|---|
| `:backend:api` | `org.qw3rtrun.p3d.api` | nothing. **Not even Spring**, at compile time or runtime |
| `:backend:core` | `core`, `management`, `files`, `jobs`, `scheduling`, `identity` | `api`, `:backend:terminal`, `:gcode`, Spring, JPA, Liquibase, Reactor |
| `:frontend:web-ui` | `org.qw3rtrun.p3d.frontend` | `api`, WebFlux, Thymeleaf, the Vue build |
| `:app` | `org.qw3rtrun.p3d` | everything. Assembly only |
| *library* | `:gcode` — `org.qw3rtrun.p3d.g` | the Kotlin stdlib. **Nothing else** (`low-level-protocol-dev`) |
| *library* | `:backend:terminal` — `org.qw3rtrun.p3d.terminal` | `:gcode`, `api`, Reactor (`reactive-transport-dev`) |

**Six packages share one Gradle module now, and that moved a guarantee.** Each of them used to be
a module of its own, so `files` naming `jobs` would not have *compiled*. It compiles today, and
`ApplicationModulesTest` is the only thing that catches it - which it does: the merge was not
trusted until a deliberate `files -> jobs` import was shown to compile cleanly and fail that test.
**When you touch a package boundary here, run `:app:test` - the compiler will not tell you.**

**`api` stays a Gradle module of its own, for two reasons.** It cannot merge: `:backend:terminal`
is written in `api`'s event vocabulary and `core` depends on `terminal`, so folding `api` into
`core` makes `core -> terminal -> core`, which Gradle refuses. And it should not: `api` must stay
free of WebFlux, JPA, Reactor and Spring itself - it is the vocabulary both the web side and the
persistence side are written in, a framework dragged in through it reaches both, and having none
on its compile path is an enforcement no test replaces as cheaply.

The five submodels and their rules are `doc/sub_boundaries.txt`; this table is how they are
realised. **Rule 1 is that every submodel depends on `api` and on no other submodel**, and
`allowedDependencies` on each module declaration is where that is enforced.

**`api` depends on `:gcode`, and `:gcode` depends on nothing.** The dependency rule is
`backend -> terminal -> gcode` (`doc/sub_boundaries.txt` rules 6-8), and the direction is the whole
of it: `api` may name a `GRq` or a `GRs`, and nothing may make the protocol name an application
type. An `api` interface implemented inside `:gcode` is the one thing that is never the answer -
that was the state the modules were rescued from once, when `GRs` extended `api`'s `GEvent`.

**The backend does not mirror the `:gcode` model.** There used to be an `api.msg` record for every
reply and every command - `TemperatureReported` beside `TemperatureRs`, `api.msg.SetFanSpeed`
beside `marlin.command.SetFanSpeed` - with `ReplyEvents` translating inbound and
`PrinterControlService.toMarlin` outbound. All of it is deleted. This farm drives Marlin machines
and a Marlin *is* G-code, so there is no second kind of printer to abstract over and no second
vocabulary to keep in step. A new reply that needs to reach the host is now one change (an arm in
`PrinterState.onEvent`) rather than three.

**What `api.msg` still holds is what no firmware has a word for**: a connection moving, a block
acknowledged or abandoned, how far an upload to a card has got, a machine joining or leaving the
farm, and the `M`-prefixed roster events - plus `ConnectCmd`, which is a command rather than a fact.
If a new message is a fact about the host rather than something a machine said, it belongs there;
otherwise it is already a `GRs`.

**The enumeration of that package lives in a test, and the prose deliberately no longer tries.**
`EventMessage`'s javadoc names the farm's own facts and `api.msg`'s `package-info` says the same set
in words; both went stale on `SdUploadProgressed`, and the sentence you are reading was a fifth copy
that had gone stale on two. That is issue #69, and the repository had found three other
hand-maintained lists wrong in the two days before it. `EventMessageCatalogueTest` in
`:backend:api` is the one that cannot: it reads the **compiled** package - not the source files,
because `ManagementEvents.kt` is one file holding four types - and asserts that every type in it is
classified as either travelling as an `EventMessage.event` or not, each of the latter with a reason.

**The contract is that a type added to `api.msg` and classified as neither fails the build.** That
is aimed at the failure the lists exist to prevent, which is not untidy javadoc: it is a new message
reaching a browser that has no `case` for it. `EventStreamContractTest` pins those strings, and it
lives in `:frontend:web-ui`, which this module cannot see - so the guard catches the *moment of
addition* and its failure message is where the next person is told what the addition costs. It does
not check `package-info`'s prose, which names these things in words rather than by type; that
remains documentation, and the failure message says to go and edit it.

**`api` is the only place a type crosses submodels.** A `PrinterEntity` must not leave
`printer-management`, and the aggregate must not leave `core`.

**`core` is live data; `printer-management` is static data.** What a machine is called, where to
dial it and what it can do belong to management. What it is doing right now - connected, hot, busy,
what it last reported - belongs to core. **The awkward part is that only `core` can *learn* the
static kind**: asking a machine what it is means talking to it, which is `core`'s job alone, while
keeping the answer is the roster's - so the fact crosses twice, out as
`MFirmwareReportedEvent`/`MCapabilityReportedEvent`, back inside the `MRegisteredEvent` the roster
announces, and `core` seeds its aggregates from the replica rather than from nothing. Rule 2 says
core talks to other submodels through events, and it does: `PrinterDirectory` is core's own replica
of where to dial, fed by `MRegisteredEvent` and `MDeletedEvent`, so core needs no database to start
a printer. `frontend` reaches core through `PrinterControl`, an interface in `api`, and names
nothing in it.

## IMPORTANT - nothing blocking runs on an event loop

This is the rule the application layer most reliably breaks, and the one with no symptom until the
farm is under load.

WebFlux serves every request on a small fixed pool of Netty event-loop threads. Spring Data JPA is
blocking JDBC. Putting the second inside the first stalls every other request on that thread, and
`Mono.fromSupplier(...)` does **not** move the work anywhere - a `Mono` is lazy, so the supplier runs
on whichever thread subscribes, which is the event loop.

```java
// WRONG - the query runs on the event loop
return Mono.fromSupplier(() -> management.fetch(uuid));

// RIGHT - the query runs on a thread pool that is allowed to block
return Mono.fromSupplier(() -> management.fetch(uuid))
           .subscribeOn(Schedulers.boundedElastic());
```

The same applies to `Flux.fromStream` over a repository, to anything that touches a `JpaRepository`
from a controller, and to a Thymeleaf controller returning `Mono<String>` that calls a repository
while building the model.

Three ways out, in order of preference:

1. **`subscribeOn(Schedulers.boundedElastic())`** at the edge of the blocking call. Cheapest, and
   correct as long as the boundary is honest about where it is.
2. **Keep the blocking work behind a service that returns an already-scheduled publisher**, so a
   caller cannot forget. Preferred once more than one caller exists.
3. **Move the management surface off WebFlux entirely.** The printer control path needs to be
   reactive because it is a long-lived stream; CRUD over a handful of printer rows does not.

Never `block()` on a pipeline thread, and never `Thread.sleep`. If a test needs time to pass, use
`VirtualTimeScheduler`.

**A unit test will not catch a `block()` on an event loop, and D2 proved it in production.**
`FarmEvents` built its snapshot with `reactor.connection().block()`; all nine of its tests passed
and `GET /api-farm/stream` answered 500 to every browser - *"block()/blockFirst()/blockLast() are
blocking, which is not supported in thread reactor-http-nio-10"*. The gap is that **a pipeline runs
on whichever thread subscribed**: a test subscribes on an ordinary thread, where blocking is merely
rude, and WebFlux subscribes on a netty event loop, where Reactor refuses it outright.

So when a publisher is going to be served over SSE, **subscribe the test on
`Schedulers.parallel()`** - its workers carry the same `NonBlocking` marker an event loop does, and
the same check fires:

```java
StepVerifier.create(Flux.from(farm.updates())
                .subscribeOn(Schedulers.parallel())   // NonBlocking, like a netty loop
                .take(1))
        .assertNext(...)
        .verifyComplete();
```

Treat Reactor's refusal as a gift: the alternative to a 500 is not a working farm, it is one that
stalls an event loop under load with no symptom at all.

### A listener is charged to the publisher's thread, and here that is rarely one it may block

`publishEvent` is synchronous, so a plain `@EventListener` runs on whichever thread moved the
state. Since #54 that is one of three, and only the first may block: `boundedElastic` (a
controller), a machine's own `p3d-printer-<uuid>` (anything `JobFeeder`'s two watchers decide, since
`PrinterReactor.updates()` is `publishOn(executor)`), and a reactor-netty event loop (a feed
reaching the end of its file, whose completion arrives through `PublisherQueue`). `FarmScheduler`
blocked on all three and was wrong on two (issue #97, measured as two tests): on netty, Reactor
refuses `block()` outright and `liveStateOf`'s `catch` turned the refusal into *every machine is
`OFFLINE`* - a silent no-op that wrote "no machine is idle" onto every queued job; on the machine's
own thread, the blocking read is `publishOn`'d onto that same single thread **behind the call making
it**, so it waited for itself for ever while holding the `synchronized` pass against the five-second
sweep. **Before writing a listener that blocks, name the threads its event is published from.** The
repair is to hand the work off, not to unpick the blocking call:
`@TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution = true)` plus a one-line
scheduler hop - after commit so the hopped pass sees the move it was told about rather than racing
it, `fallbackExecution` so a publisher with no transaction is still heard instead of being dropped
the way `@ApplicationModuleListener` would drop it. A blocking read that another thread must answer
also gets a bound, so a wedged aggregate costs one pass and not the farm's scheduling.

## Spring Modulith - the declared structure

**Eight modules**, declared in `package-info.java` and verified by `ApplicationModulesTest` in
`:app`. Six of them now live in one Gradle module, which changes nothing here - a Modulith module
is a *package*, and the annotations, the named interfaces and the verification are all unchanged
by how the build groups them:

| Module | Package | Exports / depends on |
|---|---|---|
| Shared API | `org.qw3rtrun.p3d.api` | closed, exporting seven `@NamedInterface`s: `model`, `msg`, `management`, `control`, `files`, `jobs`, `identity` |
| Printer core | `org.qw3rtrun.p3d.core` | `api::model`, `api::msg`, `api::control` — **not** `api::management` |
| Machine management | `org.qw3rtrun.p3d.management` | `api::model`, `api::msg`, `api::management` |
| G-code files | `org.qw3rtrun.p3d.files` | `api::files` |
| Print jobs | `org.qw3rtrun.p3d.jobs` | `api::jobs`, `api::files`, `api::msg`, `api::model` |
| Scheduling | `org.qw3rtrun.p3d.scheduling` | `api::jobs`, `api::management`, `api::control`, `api::model` |
| Identity | `org.qw3rtrun.p3d.identity` | `api::identity` |
| Frontend | `org.qw3rtrun.p3d.frontend` | all seven named interfaces. Names no other submodel |

**`api` is not `sharedModules` and must not become it again.** A shared module is exempt from the
dependency checks entirely, which is precisely the exemption that let `core` call
`printer-management`'s service and `frontend` reach into `core` while the verification reported
nothing. Four named interfaces say which part of the vocabulary each module may use, and the check
holds it: `core` naming `MachineManagementService` fails with *"Module 'core' depends on named
interface(s) 'api :: management' … Allowed targets: api :: model, api :: msg, api :: control"*.

**`:gcode` and `:backend:terminal` are excluded from the model**, by a predicate in the test. They
live under the base package but are libraries, not parts of the application: neither may depend on
Spring, so neither can carry a Modulith annotation, and treating them as modules would mean either
annotating them or reporting every use of them as a violation. They are consumed the way Reactor or
Jackson is.

The rules this leaves for new work:

- **A new module is a direct sub-package of `org.qw3rtrun.p3d`** with a `package-info.java` carrying
  `@ApplicationModule`. Everything in a nested package is internal unless exported.
- **No submodel names another.** Everything crosses through an interface in `api`:
  `MachineManagementService` for the roster, `PrinterControl` for a machine. A module that genuinely
  needs another names it in `allowedDependencies`, and that is a decision visible in a diff - but
  none does today, and the `@NamedInterface` split is what keeps "depends on `api`" from quietly
  meaning "depends on everything".
- **A nested package must not carry `@ApplicationModule`.** The annotation is what creates a
  module, so one on `frontend.mvc` made Modulith report a nested module sitting beside its own
  parent. An internal package gets a plain `package-info.java` with no annotation.
- **Exported types of a closed module are `@NamedInterface`**. An entity, a repository and an
  `*Impl` are internal by definition - `PrinterEntity` must not leave `mng`.
- **`ApplicationModules.verify()` is the test**, and it is what makes any of the above real. It was
  proved to bite before it was trusted: `mvc` importing `PrinterEntity` fails with *"Module 'mvc'
  depends on module 'mng' … Allowed targets: core"*.
- **`@ApplicationModuleTest`** boots one module with the rest stubbed, which is the test slice to
  reach for before `@SpringBootTest`.

Two behaviours of the annotations that are easy to get wrong, both established by running:

- **`sharedModules` and `type = OPEN` solve different halves.**
  `@Modulithic(sharedModules = "core")` exempts the module from the *dependency* check; it does
  **not** open its nested packages, so without `@ApplicationModule(type = OPEN)` every use of
  `core.model.Descriptor` is reported as "depends on non-exposed type". A shared kernel wants both.
- **The default of `allowedDependencies` is a sentinel** (`¯\_(ツ)_/¯`) meaning unrestricted. An
  explicit `{}` is how a module states that it depends on no other.

The annotation reaches `:backend:core` and `:backend:api` as `compileOnly`, so neither gains a
Spring runtime dependency; the declaration is read out of the bytecode by the verification in
`:app`, which has Modulith on its own classpath.

## One dispatch mechanism

**Spring events**, and nothing else. `MachineEventBus` (`printer-management`) wraps
`ApplicationEventPublisher`, and that is how a module tells another module something happened - it
is what Modulith understands, and its event publication registry, `@ApplicationModuleListener` and
the observability actuator all hang off it. `core` learns a machine was deleted this way.

Two others existed and are gone:

- **`CommandQueryBus`** walked a `List<CommandQueryService>` asking each `isApplicable(Object)`,
  took the first, and cast unchecked; `send(req, responseType)` ignored `responseType`, so the class
  literal at every call site was decoration. It held one registration, `UUID -> Descriptor`, which
  `PrinterReactorManager` now reaches by calling the interface it pointed at. Deleted in A4.
- **`PrinterReactor.invoke`** reflected over `PrinterState`'s declared methods at construction and
  resolved each message by a breadth-first walk of its supertype graph. Deleted in A5; the
  aggregate dispatches for itself, with a pattern switch, in `PrinterState.onEvent` and
  `onCommand`.

**Routing a message is the business of whatever acts on it.** The reactor's job is to carry
messages, not to work out who wants them, and moving the switch into the aggregate is what made it
checkable: a handler that is renamed or deleted now fails the build (`no suitable method found for
on(TemperatureRs)`), where the reflective version compiled happily and went quiet at WARN level.

**The switches are not exhaustive in the compiler's sense, deliberately.** `onEvent` takes an
`Object`, because what travels is either a `:gcode` reply or one of the farm's own events and no
type spans both - inventing one would mean `:gcode` implementing an application interface, which is
the dependency that is never for sale. `GRq` cannot be sealed either: it has 295 implementations in
`:gcode`. So each switch carries a `default` - and **both defaults now pass the message along**;
see the next section for why they used to drop it and what that cost.

**New work does not add a second mechanism back.** When a change touches the dispatch, reducing it
is in scope and growing it is not.

## IMPORTANT - every operating message crosses the aggregate, in both directions

**This is the rule this layer has broken most often, three times, each time shipping a finished
feature that did nothing.** Read it before touching `PrinterState`.

Every operating command and event passes through `PrinterAggregate`, and **every known one has a
named handler on it**:

| Direction | Entry point | Handler |
|---|---|---|
| command, going out | `PrinterState.onCommand(GRq<?>)` | `handle(<Command>)` |
| event, coming back | `PrinterState.onEvent(Object)` | `on(<Event>)` |

That is the CQRS seam of this application. The write side leaves through `handle`, the read side
arrives through `on`, and nothing crosses between the farm and a machine unaccounted for. **A
handler may be one line** - most of the motion and card handlers delegate straight to
`passThrough` - and it still earns its place: it is where the domain rule lands when there is one
(`handle(ReleaseSDCard)` names the `M22`-during-a-print refusal it does not yet make), and it makes
the set of things this farm can do readable in one screen.

**There is exactly one outbound exception, and it is the whole list: `PrinterControl.sendRaw`.**
A line typed into the Terminal tab (#135) goes to the send window without crossing the aggregate,
because the aggregate's contribution is *interpretation* and this line must not be interpreted -
decoding it to a `GRq` and re-encoding would change what the operator typed (a firmware answers
`M92 X81` with `X81.00`; `:gcode`'s one documented lossy round trip re-encodes `M104 F` as `M104`),
and the aggregate's thread is where every reply is applied, so a diagnostic line typed during a
24-line `M503` dump would queue behind it. The send window is not protected by the aggregate's
thread - `HostTerminal.CommandProcessor` has its own drain loop and `PublisherQueue` has one in
front of it - so a second send path cannot corrupt it. **Naming the exception is what keeps
"everything, in both directions" checkable**, the same reason `blocksInFlight()`, `linked()` and
`snapshot()` are named on the read side: a half-true invariant is worse than a stated limitation. A
*second* exception is a design discussion, not a precedent - anything with a shape is a `GRq` and
gets a `handle`.

### The defaults are the safety net, not the gate

Both `default` arms **pass the message on**: `passThrough(command)` outbound, `republish(event)`
inbound. Forgetting a handler now costs whatever the aggregate would have decided, which for most
messages is nothing. It used to cost the whole feature, and here is the bill:

| What shipped dead | Direction | How it was found |
|---|---|---|
| the motion commands | outbound | a live run; endpoints answered 200 and nothing reached the printer |
| the Storage tab's five buttons | outbound | a live run; `no handler for InitSDCard(M21), so nothing was sent` |
| the Storage tab's two replies | inbound | a live run, *after* fixing the outbound half |

Each time the translation was tested and passing, the route returned 200, and the page rendered.

**The reason it kept happening is structural, not careless, and it is why an allow-list cannot work
here.** The arms live in `:backend:core` and the request records live in `:frontend:web-ui`, which
**does not depend on `:backend:core` by design** - `frontend/web-ui/build.gradle` says so in a
comment, and rule 1 of `doc/sub_boundaries.txt` is why. So no test can name both sides of that
seam. The arm and the test that guards it are written by the same act of remembering, and they fail
in exactly the same cases.

The trade is stated rather than buried: **a command that needed a decision and did not get a handler
is now sent raw instead of dropped.** That has never happened; the other failure has happened three
times.

### Refusal is a decision and looks different in the log

Four commands are declined **outright**, each because this route cannot carry them correctly, and
three more are declined **conditionally** - `M503` on a firmware that has refused one (see
*the handshake's tail*), and `M303`/`M301`, whose four and one conditions are the PID autotune
contract under *What the farm can tell a machine to do*. A conditional refusal is the same
`refuse(command, kind, why)` and the same reading: *this is the wrong way to ask*, with the right route or
the missing precondition named in the sentence.

The four outright ones:

- **`M28`/`M29`** (`StartSDWrite`, `StopSDWrite`) - `M28` makes the wire a file sink until `M29`, so
  anything queued behind it is written into the file instead of run. An upload goes through
  `PrinterControl.uploadToCard`, which takes the connection exclusively.
- **`M110`** (`SetGetLineNumber`) - the line counter belongs to the send window. One sent as a
  command moves the firmware's and not the host's, and every block after it is rejected for the
  rest of the session.
- **`M112`** (`FullShutdown`) - an emergency stop queued behind a print is not one. It needs
  `Priority.EMERGENCY`.

That route now exists (#147), and past #147's first attempt it is two routes, not one, because a
stop has two failure modes and neither alone covers both: `PrinterReactor.emergencyStop()` calls
`HostTerminal.emergencyStop()` (`reactive-transport-dev`'s own territory - see *An emergency stop is
not in the window at all*), which writes `M112` unframed, past the send window, which is what
actually reaches the wire once a printer has stopped acknowledging - a `Priority.EMERGENCY` item
queued as an ordinary source in the session's queue is never even pulled in that state, measured
(`HostTerminalEmergencyTest.anEmergencyQueuedAsAGCodeSourceNeverReachesAShutWindow`). *And* it still
queues the raw line at `Priority.EMERGENCY` through the session's queue, unchanged - that is the only
thing that preempts and fails a flowing exclusive SD transfer's `Mono` with `Preempted`
(`PublisherQueueExclusivityTest.anEmergencyPreemptsAnUploadAndAbortsIt`), which the unframed write
does not touch. **That abort is the contract an uploading caller depends on**: the exclusive source
is cancelled rather than completed, so its own `M29` is never pulled, and `SdUploader` turns the
`Preempted` into `SdUploadState.FAILED` - a short, *open* file on the card and a browser told so,
which is the right answer on a machine that has just been halted and will be reset. The cost, named
rather than engineered around: on a flowing stream `M112` goes out twice, once immediately unframed
and once shortly after through the queue, harmlessly on a machine that has already stopped - and
the queued copy doubles as a backstop, since the unframed write spends a unit of the socket's own
demand and a write queue that is full at that instant parks it. Either way this bypasses
`onCommand`'s switch entirely, never through the
`refuse(FullShutdown, …)` arm above. `PrinterControl.emergencyStop(UUID)` /
`PrinterControlService.emergencyStop` are the only command route with **no link check**: `send` and
`sendRaw` both refuse a machine this layer does not believe is linked, but a stop sent at a dead
socket costs nothing, and one withheld because the host doubted the link is the failure this route
exists to prevent. Its only refusal is `ABSENT`, for a machine the farm does not hold.

**Every decision is a value the request is answered with (#226).** `PrinterState.onCommand`
returns a `ControlOutcome` and so does every `handle(<Command>)`: `refuse(command, kind, why)` logs
the WARN and returns `Refused`, `passThrough` returns `Accepted`. `WRONG_STATE` is the machine (no
link, no probe, busy, autotuning, nothing measured to apply, `M503` already refused); `MALFORMED` is
the command (`M104`/`M140` with no `S`, a hotend index `>= extruderCount()`, `M303 U1` or a heater
outside `0..extruderCount-1`, and the four outright refusals above - the same four
`PrinterControlService.whyTheHostOwnsIt` answers `MALFORMED` on `/terminal`). `PrinterReactor.handle(List)`
still applies **every** command in the list in order and answers the **first** refusal, otherwise
accepted - so a jog's `G90` still goes out and the apply's `M500` still sees its refused `M301`.
`PrinterControl.send` answers `ABSENT` for an unknown id via `openReactorIfKnown`, and every
`PrinterController` endpoint behind it maps through `Outcomes`. Before this, all of them answered
200 and a WARN; `CommandOutcomeIntegrationTest` in `:app` is the specification. A refusal is
deliberately **not** also an event on the printer stream - the request that asked is the one told.

`refuse(command, kind, why)` is a separate method from the old warn-and-drop on purpose. The two read
identically in a log and mean opposite things: *"nobody has got round to this yet"*, which was a bug
every time it fired, against *"this is the wrong way to ask"*, which names the right route.

`ErrorRs` is the one inbound exception: it is announced as a `ConnectionStateChanged` and **not**
also republished as itself, because one fault on the stream twice in two shapes is for a browser to
reconcile and it should not have to.

### A host print holds the machine, and the aggregate is told so

Issue #227. `busyWith()` used to answer from the card, firmware `busy:` and `ONLINE` only, and a
Marlin rarely says `busy:` while a print streams - so a `G29` or an `M303` was accepted mid-print.
`JobFeeder` now tells the aggregate, through `PrinterReactor.hostFeed(HostFeed)` onto the machine's
own thread: `HostFeed.Begin(jobId, fileName)` the moment a feed is recorded (before the feed is
subscribed, so #222's immediate refusal lands its `End` behind it), and `HostFeed.End(jobId)` from
the only two places a feed is removed, `stop` and `finished`. That covers completion, an immediate
refusal, a transport error, abandoned blocks, a dropped link and every stop the queue decides
(pause, cancel, fail) - each pinned in `JobFeederTest` and each seen to fail with its `End` removed.
An `End` for another job clears nothing; a new session does not clear it either - the feeder owns
when a feed is live. `PrinterState.hostFeed` is one more `volatile` reference, because `busyWith()`
is read off the thread.

**The contract, while a feed is live** (`PrinterStateHostFeedTest` is the specification; every
refusal is `WRONG_STATE` and its reason names the job and its file):

| refused | why |
|---|---|
| `G29`, `M303`, a card write | through `busyWith()` - the one question, asked by all three |
| `G28` | homing drags the nozzle across the part |
| `G1`, `G91`, `G90` (jogs, the bed-corner wizard) | a move takes the head out from under the print; `G91`/`G90` are modal and change how every later block is read |
| `M24` | a card print started now interleaves with the host's |

**Accepted**: `M104`/`M140` (tuning heat mid-print is ordinary), the fan, every read (`M105`,
`M114`, `M119`, `M27`), the EEPROM commands (not decided by this change). `/terminal`'s `sendRaw`
is the named exception and is not gated. **The feed's own blocks never cross `onCommand`** - they
are `PrinterReactor.feed` - and **its cool-down crosses the aggregate as `CoolDown` but never meets
the gate**: `handle(CoolDown)` sends its `G1` retract through `passThrough`, not
`handle(LinearMoveG1)`, so this gate stops neither the print it protects nor that print's end (#236,
`PrinterStateCoolDownTest.theCoolDownIsNotGatedByTheHostFeed`). A `PAUSED` job holds no feed, so the aggregate does not know about it:
`SdUploader.heldBy` is narrowed to `ASSIGNED` and `PAUSED`, the two holds only the queue knows, and
G29/M303/jogs during a pause are not refused yet - named debt, not decided.

### A stopped print's cool-down is the aggregate's

Issue #236. `JobFeeder.coolDown` sends `PrinterReactor.handle(CoolDown)` on `CANCELLED`/`FAILED`
(never on a pause - the resume needs the machine hot and positioned), and
`PrinterState.handle(CoolDown)` decides the blocks. It used to be raw strings through a
`PrinterReactor.interject` that bypassed the aggregate - `M107`, `M104 S0`, `M140 S0`, `M83`,
`G1 E-2 F2400` - and `interject` is deleted with it. What it sends now, in order, and why each part:

- `M107`; then **`M104 S0.00 T<i>` for every `i` in `[0, extruderCount())`** - `M104 S0` alone
  cools T0 and left tool 1 at print heat on a two-tool machine. Exactly `extruderCount()` and no
  more: `M104 S0.00 T1` on a one-tool MarlinSim answers `echo:M104 Invalid extruder 1` then `ok`
  (`CoolDownProbe`, `:backend:terminal`, Marlin bugfix-2.1.x `EXTRUDER_COUNT:1`, 2026-12-31). Declared
  wins over reported, through `MachineSpec.extruderCountOr`; then `M140 S0.00`.
- **The retract is `G92 E0` then `G1 E-2 F2400`, never `M83`**, measured by the same probe: the old
  cool-down from an absolute (`M82`) print left E relative (`G92 E10`, `G1 E1`, `M114` -> `E:11.00`);
  the `G92` retract is `E:-2.00` from either mode and leaves the mode alone (check `E:1.00` from `M82`,
  `E:11.00` from `M83`). A `G91`/`G90` pair is no better: `M83` then `G90` checks `E:1.00`, so `G90`
  clears an `M83` print just the same. The host cannot know which mode the print was in - feed blocks
  are raw strings that never cross the aggregate - so the retract must be mode-neutral.
- **It is never gated by the host feed**: the `G1` goes through `passThrough`, not
  `handle(LinearMoveG1)`, so `refusedMidPrint` cannot refuse the feeder's own end of a print. Every
  block is enqueued at `REGULAR` by the aggregate's `GSender`, so it still preempts a `BACKGROUND`
  feed.
- **Refused `WRONG_STATE` when not linked**, nothing written; `JobFeeder` logs it at WARN. It
  records no state - the aggregate holds no target, fan or E mode, and the machine's own `M155`
  reports bring targets back through `on(TemperatureRs)`. It does not home, park or disable
  steppers (debt, below).

`PrinterStateCoolDownTest` is the specification; `JobFeederTest.theCoolDownAfterACancelStillReachesTheMachine`
asserts the bytes through the real reactor and aggregate, and `PrintJobIntegrationTest`'s two
`cancelling*` cases over a socket.

### Route on the family interface

`case SdCardRs<?> e -> on(e)` covers `SdCardOk`, `SdFileList`, `SdFileOpened`, `SdFileSelected`,
`SdWritingToFile`, `SdDoneSaving`, `SdDonePrinting`, `SdFreshFile` and the three `SdStatusRs` - a
reply added to that family in `:gcode` arrives here already routed. That is the same rule
`reactive-transport-dev` states for `OkRs` and `BusyRs`, and it is the difference between one arm
and eleven that each have to be remembered. `SettingsRs`, `EndstopRs` and `PidTuneRs` (#178 -
`PidTuneStarted`, `PidTuneCycle`, `PidTuneResult`, `PidTuneFinished`, `PidTuneFailed`) are the same
shape.

### Republishing is not keeping

The position arm and the card arm emit and store nothing. There is no rule the aggregate enforces
with either and no handler that reads them, and a stored field with no reader is the write-only
`PrinterEntity.connected` defect in a new place. **Add the handler; add the field when something
reads it.** The card is the live candidate: `SdPrinting`/`SdNotPrinting` reach `on(SdCardRs)` now,
so the state `handle(ReleaseSDCard)` needs to refuse an `M22` mid-print is one field away.

### A host-side fact crosses the aggregate too, and a handler can decide nothing on purpose

`BlocksAbandoned` has a named `on(...)` which **republishes and moves no lifecycle state at all** -
not `faulted()`, and, less obviously, not `heard()` either. It is a fact about the *host* rather
than something the machine said, like `BlockAcknowledged`, and what acts on it is `JobFeeder`, which
fails the job.

Both halves of that are paid for:

- **No fault.** A resynchronisation never arrives alone. The firmware answers a block with
  `Error:Line Number is not Last Line Number+1`, then `Resend:`, and the `Error:` has already
  reached `on(ErrorRs)` and moved the connection. Faulting again here is one fault on the stream
  twice, which `on(ErrorRs)` already refuses from the other side.
- **No `heard()`.** A reply after a fault is what *clears* a recoverable `ERROR`, and this is not a
  reply. Before the handler existed the `default` arm called `heard()` and took the machine from
  `ERROR` straight back to `IDLE` on the strength of the host's own conclusion that it had lost
  blocks - a fault cleared by the news of its own damage. `PrinterStateDispatchTest` pins it by
  driving the real sequence: `ErrorRs` first, then the abandonment, and the machine is still in
  `ERROR` with the firmware's own words on it afterwards.

The shape generalises: **a handler whose whole content is "the aggregate has nothing to decide
here" still has to exist**, because the `default` arm is not neutral - it decides something, and
for a host-side fact what it decides is wrong.

## What CQRS means here

Commands change state and return nothing useful; queries return state and change nothing. The split
is worth keeping because the two halves have genuinely different transports in this application - a
command arrives as a `POST` and ends as bytes on a serial link, a query is answered from memory or
from JPA - but it is **not** worth a framework, an event store or a separate read model at this
size.

Concretely:

- A command is a record in `:backend:core` (`ConnectCmd`) or a `:gcode` command class
  (`SetHotendTemperature`), handled by exactly one handler, answering a `ControlOutcome` - the
  decision, not data (#226; `ConnectCmd` too since #230).
- A query returns a projection record (`Descriptor`, `TemperatureReport`), never an entity and never
  a mutable aggregate.
- An event is a record implementing `ManagementEvent` or `GEvent`, published after the state change
  it describes, and carries the id and a timestamp.
- **Events are facts in the past tense** and are named that way: `MConnectedEvent`, not
  `ConnectEvent`.

## The printer aggregate and its lifecycle

`PrinterState` in `:backend:core` is the aggregate - connection state, machine profile,
temperatures. It is seeded from the roster's `MachineProfile`, so a restart knows what each machine
is before anything connects to it; temperatures are deliberately not restored, because a reading
from before the restart is a stale number that would read as current.

### One enum is the connection state

`MachineConnectionState` in `api` is the single answer to "what is this printer doing":

```
OFFLINE    --connect asked for-->  CONNECTING
CONNECTING --socket up--------->   ONLINE   --block acknowledged-->  IDLE
CONNECTING --attempt failed---->   CONNECTING (backoff, attempt+1)
CONNECTING --attempts spent---->   OFFLINE  (with the reason)
IDLE       --busy notice------->   BUSY     --notices stop-->  IDLE
linked     --Error: reported--->   ERROR    --next good reply-->  IDLE
linked     --link dropped------>   CONNECTING, if a connection is still wanted
any        --disconnect asked-->   OFFLINE
```

It replaced `PrinterState.connected`, `PrinterState.online`, `PrinterEntity.connected` and
`PrinterReactor`'s implicit `terminal == null` - four truths, any two of which could disagree - plus
four event records that between them said less than the one `ConnectionStateChanged` does. The rules
it leaves:

- **Intent is held apart from state.** `ConnectionLifecycle.wanted` is what the user asked for; the
  state is where the machine is. A drop while a connection is wanted retries; the identical drop
  after Disconnect rests. Code that needs to know "should this come back" asks the first, not the
  second - and the absence of that distinction is why the code this replaced had no retry at all.
- **`ONLINE` is a socket; `IDLE` is a firmware that took something this host sent.** A terminal
  server with nothing plugged into it stops at `ONLINE`. Do not treat the two as synonyms.
- **A reply does not leave `ONLINE`; an acknowledgement does.** B3 shipped "any reply" on that
  arrow and a live run disproved it: `M155 S1` left running by an earlier session writes a
  temperature a second into whatever socket is open, and a printer that queued output while nothing
  was listening delivers the backlog the moment something is. Both reach a host whose outbound half
  is dead. `ConnectionLifecycle.blockAcknowledged()` owns the arrow and is fed by the transport's
  `BlockAcknowledged`, which names a block this session put on the wire and got back. It costs
  nothing in the normal case because `onOnline` sends `M115` and `M155 S1` the moment the socket
  opens, so a healthy machine acknowledges within a round trip of connecting. **Anything that needs
  to know "is this machine actually usable" asks for `IDLE` and not for `linked()`.**
- **`ERROR` is still linked.** On a Marlin an `Error:` is routine traffic the printer recovers from,
  so it clears on the next good reply. A fault is not a lost connection.
- **The lifecycle is a plain object with no Reactor in it.** Every transition returns the event it
  caused, or `null` when nothing moved; the caller emits. Timing - the backoff, and the clock that
  ends `BUSY` - lives in `PrinterReactor` and in an injected `Clock`, which is what makes every
  arrow unit-testable without a socket or a scheduler.
- **Leaving `BUSY` is clock-driven: not a timer, and not the next event.** Marlin repeats
  `echo:busy:` every couple of seconds while the handshake's `M155 S1` interleaves a temperature
  report every second, so "busy until something else arrives" flickers once a second. A busy notice
  stamps the clock and a later reply checks the gap.
- **A command is refused when the state is not linked.** It used to be a 500 and a
  `NullPointerException`: the `GSender` is held only while a link is up and every arm dereferences
  it, so the stack trace pointed at the aggregate instead of at the machine being unreachable.

### The handshake's tail is capability-gated, and the gate is arrival and not change

Issues #127 and #144. `PrinterState.onOnline` sends only what needs no permission - `M115`, then
`M155 S1` - and **every remaining block is decided from one whole `M115` answer**, a
`CapabilitiesReport`, in `PrinterState.on(CapabilitiesReport)`: `startReportsFor(CapabilitiesReport)`
iterates the answer's capabilities once, in the firmware's own order (which
`CapabilitiesReportReader` preserves), applying the table below to each. So the handshake is a
property of the machine rather than a constant, there is no "is the handshake over yet" state and no
timer, and the precondition of every block is exactly the fact that permits it.
`MockPrinter.Profile.lastHandshakeBlock()` is how a test knows which block is last, and
`HandshakeIntegrationTest` is the specification - on an SD-capable machine that last block is a bare
`M27`, which is the identical string a `SdStatusPoll` tick puts on the wire; see that bullet below.

**A bare `CapabilityRs` never reaches `:backend:core` at all** - `HostTerminal.ReplyFlux` folds the
burst and emits one `CapabilitiesReport` per answer, after the `ok`-adjacent line that ends it. Two
consequences to carry: `ProfileControl.snapshot()` replays **one** folded report rather than N
per-line ones, so a late subscriber sees the shape a live stream carries (name order, because the
persisted capability map records no arrival order to replay); and `PrinterReactor.report()`'s
capability arm reads the folded type and fans it out into one `MCapabilityReportedEvent` per
capability - that event is unchanged, and an arm left keyed on `CapabilityRs` would be dead code
that silently stops capabilities ever being persisted.

| `Cap:` line in the answer | what goes out | recorded as started |
|---|---|---|
| `AUTOREPORT_POS:1` | `M154 S1` | yes |
| `AUTOREPORT_POS:0` | `M114` | no - a read is not a subscription |
| `AUTOREPORT_SD_STATUS:1` | `M27 S3` | yes |
| `SDCARD:1` | `M27` | no |
| anything else | nothing | |

Five rules fall out, each paid for by a measurement:

- **IMPORTANT - the gate is the answer *arriving*, never `profile.on(report)` returning true.**
  `ProfileControl.on(CapabilitiesReport)` answers false for a batch in which no capability is new or
  has flipped, and a `MachineProfile` is **seeded from the roster**, which persisted every capability
  the first session reported. So from the second connect onwards - and after every application
  restart - nothing in the answer is news, and a gate written as
  `if (profile.on(report)) { ...send... }` **sends nothing at all in production while passing every
  first-connect test**. The loop therefore never consults that return: a reconnect's `M115` answer
  fires every gated block again, exactly as the per-line gate always did.
  `HandshakeIntegrationTest.aSecondSessionAsksEverythingTheFirstOneDid` is that case over a real
  socket, and `PrinterStateHandshakeTest.aBatchWhereEveryCapabilityWasAlreadyKnownStillSendsEveryBlock`
  is the unit-level form.
- **IMPORTANT - "arrival, not change" answers *which* `M115` answers run the tail, not *how many
  times* one session gets to run it (#154).** `startReportsFor` is gated a second way, by
  `PrinterState.handshakeTailStarted`, a plain field reset in `onOnline` alongside the controls' own
  `sessionStarted()` and set the moment the tail is about to run, in `on(CapabilitiesReport)` - so it
  runs once per **session**, not once per **answer**. Without it, a manual `M115` typed into the
  Terminal tab (#135) long after the connection's own handshake already ran the tail re-sent `M114`,
  `M154 S1` and the rest as an unwanted side effect of a diagnostic read, because the only gate that
  existed was the one above and it answers the same way for a second answer in one session as it
  does for a reconnect's first. The fix adds the session-scoped flag rather than touching the bullet
  above's reasoning, which still holds for an actual reconnect: a fresh `onOnline` clears the flag,
  so that session's own first `M115` answer still runs every gated block regardless of what the
  roster already knew. `PrinterStateHandshakeTest.aSecondCapabilitiesReportInTheSameSessionDoesNotRerunTheTail`
  and `.aCapabilitiesReportAfterAFreshOnlineRunsTheTailAgain` are the pair that pins both halves; the
  report itself is still republished either way - `profile.on(report)` and `emitter.accept(report)`
  are outside this gate entirely.
- **The capability must be read, because for `M27` there is nothing to learn from the reply.**
  Probed 2026-11-17 against `Marlin bugfix-2.1.x (Oct 29 2026 10:28:56)` on `localhost:8099`:
  `M154 S1` on a firmware without it is **refused** (`echo:Unknown command: "M154 S1"`), so
  send-and-see would have worked for position; `M27 S1` on a firmware without it is **accepted**,
  byte-identical to a bare `M27` (`Not SD printing`, `ok P15 B3`), and then reports nothing, ever.
  No signal on the wire at all. That one measurement is why this feature reads `Cap:` lines instead
  of asking, and it is recorded in `AutoReportControl`'s javadoc.
- **This farm's own printers are on the `AUTOREPORT_SD_STATUS:0` side of that measurement**, reprobed
  2026-11-21 with the same result, so a print's progress had exactly one `M27` reading for the whole
  session - the `SDCARD:1` one-shot above - however the print was started, until #147's
  `SdStatusPoll` (`org.qw3rtrun.p3d.core.SdStatusPoll`): a `@Scheduled` bean, independent of the
  handshake table above, that sends a bare `ReportSDPrintStatus()` to every connected, `hasSdCard()`
  machine every three seconds (`p3d.printer.sd-status-poll-interval`, same period as `M27 S3`'s row
  above, for the same reason). It adds no event and no emission - `PrinterState.on(SdCardRs)` already
  emits every card reply - and it must subscribe the `Mono` `PrinterReactor.handle` returns, not
  merely compose it, or the dead-feature failure below fires silently (`SdStatusPollTest` is built
  to catch exactly that).
  **It skips a machine that cannot answer right now rather than queueing behind it, and there are
  two such cases.** Both hold the wire for minutes, so an `M27` queued meanwhile waits and every
  pass adds another: an **upload**, measured 2026-11-26 as an 8.5-minute binary transfer releasing
  **178 queued `M27`s in the three seconds after its `M21`** - a burst a printer behind ESP3D has no
  reason to survive - and an **autotune** (#178, finding 8), which blocks the command queue for its
  whole duration (58,839 ms at three cycles, 95,740 ms at ten on the simulator, minutes per cycle on
  hardware) and *queues* rather than loses what is written into one. Verified live on 2026-12-01:
  **107 `M27` polls before a run and zero during it**, the `M303` being the only host write in the
  whole run window. **A third operation that takes the wire for more than a pass owes this skip a
  third condition**, and the measurement above is the precedent to cite for it.
  **A pass can also land inside the opening handshake of any session after the first** (#192):
  `linked()` is true from `ONLINE`, which `onOnline` reaches before it queues `M115`, and the profile
  is not reset by a new session, so a redial or a restarted farm is eligible for the whole `M115`
  round trip while the tail is still unqueued - a machine the roster holds no `Cap:SDCARD` for is the
  only immune case, which is why only reconnect tests ever flaked. CI saw
  `[M110 N0, M115, M155 S1, M27, M114, M27]` on PR #191. Measured harmless and therefore left alone
  (`:backend:terminal:probeHandshakeInterleave`, 2026-12-08, `Marlin bugfix-2.1.x (Nov 18 2026
  11:55:10)` on MarlinSim: one extra block answering `Not SD printing` / `ok N3 P15 B3`, numbering
  1:1 and in order, no `Error:` and no `Resend:`), so **anything asserting an exact command list that
  contains a bare `M27` has to tell the handshake's own from a tick.** The rule is adjacency: the
  handshake's is the one `startReportsFor` queues immediately behind `M114` or `M154 S1`, and nothing
  can get between them, because both go out from one `on(CapabilitiesReport)` task while every other
  sender reaches the aggregate through `PrinterReactor.handle`'s `publishOn(executor)` onto that
  machine's single thread. `:app` has `FarmIntegrationTest.withoutPolledSdStatus` for exactly this;
  the older `withoutSdStatusPoll` drops *every* `M27` and is wrong wherever the handshake's own is
  the thing being asserted.
- **The spelling on the wire is `AUTOREPORT_POS`.** Marlin's build macro is `AUTOREPORT_POSITION`
  and the G-code is `M154`; no line under any longer spelling appears among the simulator's 38, so a
  host keyed on the macro name finds nothing and says nothing.
- **`M155 S1` is ungated, and that is a stated trade.** `AUTOREPORT_TEMP` cannot be known before the
  `M115` answer arrives, so gating it would cost a round trip on every machine and lose temperature
  entirely on a firmware that reports no `Cap:` lines - and temperature is the one reading the UI
  cannot work without. The price is one command a pre-1.1.9 firmware answers `echo:Unknown command`,
  which is benign and republished to the page.
- **A rule must not depend on the order a firmware happens to write its capabilities in.**
  `AUTOREPORT_POS:1` *replaces* the `M114` (a report every second supersedes one read) but
  `AUTOREPORT_SD_STATUS:1` *adds* `M27 S3` without suppressing `SDCARD:1`'s one-shot `M27`, because
  `Cap:SDCARD` is line 22 of the simulator's answer and `Cap:AUTOREPORT_SD_STATUS` is line 26 - the
  card is announced before the report that would supersede polling it, so a suppressing rule would
  have to know a fact that comes later in the same answer. One extra `Not SD printing` is the price.
  Periods: 1 s for position (it moves as fast as temperature), 3 s for print status (a percentage
  does not move at 1 Hz, and every report is a message on every open SSE stream).
  **Having the whole answer in hand does not change this.** The batch makes a suppressing rule
  *possible* - the later capability is now visible when the earlier one is decided - and it is still
  not taken: the loop decides each capability without looking at the rest, so the command sequence a
  batch produces is identical by construction to the one the per-line gate produced, which is what
  made #144 a refactor rather than a behaviour change. Changing it is a separate decision with its
  own measurement to make.

### The goodbye is an operation of its own, and it moves no connection state

**`PrinterState.quiesce()` turns off every auto-report this session started and touches nothing
else.** It is deliberately *not* part of `handle(ConnectCmd)`, and the reason is a feature that would
otherwise be lost in silence: a voluntary disconnect ends the **intent** to be connected,
`printer_entity.connection_state` records it, and `PrinterReactorManager.onRegistered` dials at
startup only what the roster says was linked - so a farm shut down by sending every machine a
`ConnectCmd(false)` comes back up with every machine offline and nothing redialling it.
`GracefulShutdownIntegrationTest.aFarmThatSaidGoodbyeStillDialsTheMachineAgainWhenItComesBack` boots
a second farm on the same database and is what catches that shortcut.

- **`AutoReportControl` records what was started so the teardown undoes exactly that**, in the order
  it was started, and nothing else. An off-switch for a report that was never on is a block for
  nothing at the one moment the farm has a budget, and a capability can flip mid-session on a
  reflashed machine at the same address. It is the one control with **no `snapshot()`**: whether
  auto-reports are running is not a fact a page needs, and adding it would put a new message type on
  every SSE stream. It is also the one control that is a **plain field** rather than `volatile`,
  because nothing reads it off the aggregate's thread - a `volatile` there would be copied from the
  neighbours rather than needed.
- **`quiesce()` is idempotent and a no-op without a link.** An involuntary loss (`onOffline`,
  `onGaveUp`) reaches it, and a block enqueued there would sit in a queue nothing will drain.
- **The goodbye must be *waited for*, which is why it is the reactor's and not the aggregate's.**
  `applyConnectCmd` used to enqueue `M155 S0` and call `disconnect()` - `terminal.stop()`, the socket
  shut - in the same task, with nothing between them, and no test ever asserted the block arrived.
  The flush signal already existed and was being discarded: `PublisherQueue.addPublisher` returns a
  `Mono<Void>` that completes when the queue has taken the block. `PrinterReactor` keeps the last one
  (`lastEnqueued`) and `sayGoodbye(Duration)` waits on it, bounded by `GOODBYE_BUDGET` (one second)
  and never failing. Waiting on the *last* block is enough because `PublisherQueue` is FIFO within
  one priority.
- **The order inside a disconnect is the design**: goodbye, then the intent, then the socket. The
  goodbye must precede `printer.handle(cmd)` because `onCommand` refuses everything once the
  aggregate is not linked; the intent must still come down before `applyConnectCmd` returns, because
  `handleConnectCmd(Mono)` promises the endpoint's 200 means the hang-up is already decided.
- **"the hang-up is decided" and "the socket is shut" are now two moments, not one.** The close is a
  task of its own, queued behind the flush, so anything observing the aggregate's thread needs one
  more drain than it used to (`PrinterReactorThreadingTest.aDisconnectThatRacesAConnectLeavesNoDialRunning`
  takes a second barrier for exactly that). The window is bounded by `GOODBYE_BUDGET`, and
  `closeUnlessWantedAgain` gates it the way `connect()` gates a dial: a connect applied while a
  machine is saying goodbye keeps its socket rather than having its new dial disposed by the old
  disconnect catching up.

### Two halves describe a machine, and neither may write the other

`MachineProfile` is what a machine **reported** - `M115`'s key-values and the `Cap:` lines after it.
`MachineSpec` is what a person **declared** - bed volume, extruder count, nozzle diameters,
materials and tags. `Descriptor` carries both, apart.

**The separation is structural, not a flag per field**, and that is plan item B4's "what was
discovered is distinguishable from what was typed". `PrinterEntity.learnedFirmware` writes the
profile columns, `PrinterEntity.declare` writes the spec columns, and neither can name the other's.
A flag would have been worse in three ways: every writer becomes responsible for setting it, the
discovered value is lost the moment somebody overrides it - so a reflashed machine cannot be told
its typed-in value is now wrong - and a page cannot show both, which is exactly what the edit page
does show.

The rules that follow:

- **A firmware report replaces the profile wholesale; an edit replaces the spec wholesale.** Both
  are complete statements from their source. The one exception is a capability, which upserts: the
  roster is told one `MCapabilityReportedEvent` per capability and `PrinterEntity.learnedCapability`
  merges each into the stored map. That is unchanged by #144 - a `CapabilitiesReport` is a complete
  statement and `ProfileControl` merges it in one step, but the roster's own event is still per
  capability, so `printer-management` keeps the upsert and nothing there knows a batch exists.
- **Where the two meet, declared wins**, and the rule lives once in
  `MachineSpec.extruderCountOr(profile)`. `Descriptor.extruderCount()` and `PrinterState` both call
  it rather than keeping a copy. A field that later gains a discovered counterpart - bed volume and
  nozzles are both in an `M503` dump nothing asks for yet - resolves there too.
- **Null means "nobody said", and it is a third state.** A bed of zero is not a bed; a declared
  extruder count of zero would refuse every command rather than deferring to the firmware. The
  collections normalise to empty instead, because they arrive from a web form.
- **Groups are tags.** B4 offered "free-form tags or a group id"; a group is a tag a reader filters
  on, costs the same, and lets a machine belong to two.
- **An edit reaches a running machine, through an event of its own.**
  `MachineManagementImpl.update` publishes **two**: `MRegisteredEvent`, which updates
  `PrinterDirectory`'s replica (and so seeds any aggregate built later), and `MSpecDeclaredEvent`,
  which `PrinterReactorManager.onSpecDeclared` hands to an aggregate that is **already running**.
  Without that second step a declared extruder count would reach the database and not the object
  that refuses the command - the same write-only defect B3 removed. It must never *build* a
  runtime: that would open a reactor per row in the farm. **The announcement used to do both jobs
  and that was issue #93's fourth root cause**; see *an event that restates current fact … must not
  also be the carrier for a command* under *Match the delivery to what the state is*.

### Retry belongs to the reactor, and wraps the whole conversation

`PrinterReactor.connect()` puts everything from `TerminalManager.connect()` to the end of the
session inside one `retryWhen`, so a link that drops after an hour re-enters the chain exactly where
a refused connection does - "reconnect a machine that dropped" needs no second mechanism with its
own backoff and its own bugs. Four things about it that are easy to get wrong:

- **A clean close is turned into an error on purpose.** `onConnected` completes when the socket
  closes cleanly, and left as a completion it falls straight out of the chain - the printer would
  sit in `ONLINE` forever with nothing attached.
- **Announce the failure from `doBeforeRetry`, not from a `doOnError` before the retry.**
  `doBeforeRetry` runs only once the filter has passed and another dial will genuinely happen, so a
  machine never announces that it is backing off towards an attempt that will never be made. The two
  ways the series can end - attempts spent, or the intent withdrawn - both reach the `doOnError`
  after it, and both mean `OFFLINE`.
- **`ConnectionPolicy.maxAttempts` counts the first dial; `Retry.backoff` counts retries.** Hence
  the minus one. Jitter is left at Reactor's default on purpose, so several printers dropped by one
  network blip do not all redial on the same tick - which means a test asserts the *sequence* and
  not the instants.
- **IMPORTANT - a hook that writes to the aggregate goes through `onExecutor`, because a companion
  hook does not run on the thread that delivered the failure** (#187). `doBeforeRetry` and the
  `doOnError` behind it can both be reached from the `retries` scheduler, so what they do to
  `PrinterState` is queued on the machine's own thread rather than done where the hook runs. The
  mechanism, the measurement and why `.scheduler(executor)` is not the answer are under
  *One aggregate, one thread*; the rule to carry here is that **the retry chain is the one place in
  this layer where a `publishOn` upstream does not tell you what thread your code is on.**

### A safe sink refuses a concurrent emission; it does not serialise one

**`PrinterReactor.onEvent` is reached from several threads and every event it is given reaches a
subscriber of `updates()`. `FarmEvents` makes the same promise to `/api-farm/stream`.** Those are
contracts callers depend on - the per-machine SSE stream, the dashboard's one stream, and
`printer-management`'s persisted connection state all hang off them - and both are held by an
**outbox plus a drain loop**, the same shape `HostTerminal`, `GSendWindow`'s send window and
`PublisherQueue` use. A thread that finds another one already emitting parks its message on a
`ConcurrentLinkedQueue` and leaves; the thread inside goes round again and picks it up. Nothing
blocks, nothing spins, and `FAIL_NON_SERIALIZED` becomes unreachable.

**`Outbox<T>` in `:backend:core` is the one implementation of that loop in this layer**, and
anything else here that feeds a `Sinks.Many` from more than one thread uses it rather than writing
a fourth copy: `new Outbox<>(this::publish)`, then `emit` instead of `tryEmitNext`. It is
package-private, it holds the queue and the `AtomicInteger`, and its contract is that **the
consumer is called by exactly one thread at a time** - which is what lets `PrinterReactor` keep
`streamEnded` as a plain field - and that **the consumer does not run on the thread that offered
the item**. `HostTerminal.drainBus` stays its own copy: `:backend:terminal` may not depend on
`:backend:core`, the only home both could see is the transport itself, and moving twenty lines
there is a module-boundary decision for `reactive-transport-dev` rather than a side effect of
fixing a farm stream.

The rules that follow, each paid for:

- **`Sinks.many()` is *safe*, which means it refuses rather than serialises.** Two threads emitting
  at once get `FAIL_NON_SERIALIZED` on one of them. The emitters here are real and named: the
  aggregate's executor, the backoff scheduler on a failed attempt, and netty's on a dropped link.
  The transport measured **26,640 of 40,000 emissions refused** with two threads on one safe sink -
  the collision is a question of load, not of correctness, so it reproduces on a loaded CI runner
  and never on a developer's machine.
- **`EmitFailureHandler.busyLooping(...)` is the wrong remedy twice over, and a `static final` one
  is the wrong remedy three times.** It spins on *whichever thread emitted* - as readily a netty
  event loop - which is this layer's cardinal rule broken outright; and when the spin runs out it
  **throws `Sinks.EmissionException`**, which skips every statement after it. Worse, Reactor's own
  javadoc says *"don't cache the returning handler for later usage"*: the deadline is computed **at
  construction**, so a handler in a static field is expired one second after the class loads and
  every collision from then on throws immediately without retrying at all.
- **Put the durable work before the volatile work.** `onEvent` tells the roster, then reports the
  firmware/capability/connection fact, and only then puts the message on the sink. A failure to
  reach a browser must never cost the farm the record of what the machine said - and under the old
  order it did: a collision threw before `roster.publishEvent`, so the firmware never reached the
  database. The loss is **permanent, not late**, because `PrinterState.on(FirmwareInfoRs)` sets its
  profile *before* emitting, so the identical `M115` of any later redial is suppressed.
- **Ordering is the second reason, and it is easy to miss.** The drain loop can hand a *later* event
  to a subscriber before the thread carrying the earlier one has got as far as the roster. With the
  roster first, the roster is told in the order the aggregate decided - which matters because
  `printer_entity.connection_state` is persisted from exactly those messages.
- **A terminal signal goes through the outbox too.** `stop()` parks a `StreamEnd` rather than
  calling `tryEmitComplete` from the caller's thread, so it cannot terminate the sink underneath an
  event another thread is still publishing. `FarmEvents` parks no such marker and needs none: the
  farm stream belongs to the farm rather than to a machine and nothing ever ends it, so a subscriber
  leaves by cancelling.
- **A drop for backpressure and a drop for a collision must not read alike in the log.** The farm
  sink is `directBestEffort` and was *meant* to drop - one slow browser, one event, for that
  subscriber only (since #241 a slow subscriber is ended instead; see *every SSE endpoint beats*) -
  so `the farm stream dropped X (FAIL_NON_SERIALIZED)` read exactly like the design working, while it was in fact costing *every* dashboard the same event. Once the drain
  loop is in, `FAIL_NON_SERIALIZED` is unreachable and `FAIL_ZERO_SUBSCRIBER` is the ordinary case
  on a farm nobody is watching; anything else says something real and the wording has to say so.
- **A late subscriber gets a snapshot, never a replay.** `PrinterReactor.updates` is a multicast
  `directBestEffort` sink that keeps nothing; `updates()` opens with `PrinterState.snapshot()` -
  connection state first, then firmware, capabilities, the card, the EEPROM settings, the endstops,
  the PID autotune and
  the last temperature - built from what
  the aggregate *holds*. It answers *"where is this machine"*; a replay answers *"what did it last
  say"*, which hands a position or a `BlocksAbandoned` from an earlier job to a new watcher as if it
  had just happened (#85), and a backlog is every temperature since boot handed to the first page
  that opens. A new fact for the snapshot belongs in a `*Control` beside `TemperatureControl`,
  `ProfileControl`, `SdCardControl`, `EEPROMSettingsControl`, `EndstopsControl` and
  `PidAutotuneControl`, with an
  `on(report)` and a `snapshot()`, never in a field nothing hands out. Whether a repeat is
  re-announced is the reply's business: a temperature that did not move is suppressed, a card reply
  never is - someone asked for it and is waiting. `SdCardControl` forgets everything on a new
  session and on `M22`.
  **A control may hold state a *command* is gated on, and then that gate is the control's reason to
  exist rather than the snapshot.** `PidAutotuneControl` (#178) is the one so far: `M303` reports
  constants and stores nothing (measured - `M503`'s `echo:  M301 P22.20 I1.08 D114.00` byte-identical
  before and after a finished run), so the measurement has to live between the run and the operator's
  `M301`, and `applicable()` - a result that is final *and* unapplied - is what
  `PrinterState.handle(SetHotendPID)` refuses on. Two properties of it generalise to the next such
  gate: **a result is final only once the completion notice arrives**, because `PidTuneResult` is
  emitted once per cycle from cycle 3 onward and *converges* (a measured C10 run emitted eight, `Kp`
  falling 44.56 to 33.28), so holding "the latest result" without holding "and the run finished"
  would let an operator apply a working value; and **applying is recorded**, because the server is
  the authority on what a user may do and the browser's disabled button is advice - a replayed
  `POST` must not write a thermal loop twice from one measurement. Its `snapshot()` carries
  `PidTuneStarted` while a run is going and the result plus the notice afterwards, and carries
  *nothing* for a failed run: a refusal is something that happened, not a fact about the machine now.
  **A control's entry point is the family interface, and a reply that spans several lines on the
  wire crosses this boundary as one value, never as a run of lines (#35).** `:backend:terminal`
  folds a whole `M119` answer into one `EndstopReport` and a whole `M503` burst (or a lone `M92`
  read-back) into one `SettingsReport` before either family's decode-layer types
  (`EndstopReportHeader`/`EndstopStateRs`, `SettingsSection`/`SettingsValue`) ever reach this module -
  a previous pass shipped the per-line shape instead (one event per endstop, held state as the only
  compensation) and it was rejected for exactly that reason: a page counting endstop events could not
  tell four lines of one answer from four answers.
  `EndstopsControl` (`M119`) is the simpler of the two controls and the one to copy for a pure
  hardware read: `on(EndstopRs<?>)` takes the one `EndstopReport` and **replaces the held one
  wholesale** - no merge by name, because `M119` always states every endstop it has, so there is no
  partial answer to merge with. What makes it the simple case is that `M119` is a pure read of live
  hardware with no second memory, no capability gating it, no measured refusal and nothing this host
  sends invalidating it - so there is no `reportSupported()`, no `invalidated()` and no "unsupported"
  state. **Do not invent a gate for a refusal nobody has observed**; `EEPROMSettingsControl`'s
  exists because
  `DISABLE_M503` was measured.
  **The terminal stream is the stated exception, and it is a different question rather than the same
  one answered differently.** `PrinterControl.traffic(UUID)` (#135) replays a bounded scrollback -
  256 lines, the depth `HostTerminal` already keeps - because a console *is* a record of what was
  said, so "what did it last say" is the whole of what it is for, and a page opened mid-session with
  an empty console is useless. The two properties that keep #85's defect from coming back with it
  are that the stream is **separate** from `updates()`, so nothing decided from a machine's event
  stream can see a replayed line, and that every `TerminalTraffic` carries `at` - a replayed line is
  legible as history rather than as news. **A new stream that wants a replay has to answer both**:
  which decisions could be taken on it, and how a reader tells a replay from a live event.
  **A snapshot read once at subscribe time needs the aggregate to say when it goes stale**: the
  aggregate emits `SessionStarted` from `PrinterState.onOnline`, where it forgets, and what that
  invalidates is *exactly what `PrinterState.snapshot()` carries* - so a control added there is
  covered with no second signal. It leads the `ONLINE` transition (forget, then be told the link is
  back) and is emitted before `linkEstablished()`'s early return, because a second `onOnline` on an
  already-`ONLINE` machine still clears both controls. Issue #94: a subscriber attached before a
  bounce kept the previous session's EEPROM report and card listing, and the alternative - let the
  page re-read on `ConnectionStateChanged` - fails twice over, since a `VIEWER` may hold the stream
  but may not `POST /api-printer/**`, and a dropped-and-retried link never announces `OFFLINE`, only
  `CONNECTING`.
  **The live half is subscribed before the snapshot is read** (`CatchUp`): the other
  order loses whatever is emitted between the two, and the cost of this one is at most a repeated
  value. `HostTerminal` keeps a 256-deep replay for the opposite reason: its caller cannot subscribe
  until `start()` has already begun reading the socket.
- **Prove it by forcing the collision, not by hoping for one.** Reactor's serialisation guard is
  re-entrant for the thread that holds it, so a refusal needs a *different* thread inside the sink
  at that moment. `PrinterReactorEmissionTest` and `FarmEventsEmissionTest` park the first emitter
  inside `tryEmitNext` with a latch in the subscriber and emit from a second thread while it is
  held. That makes the race a certainty rather than a 2-core-CI-runner coincidence - and the
  farm-stream instance survived two rounds of fixing this elsewhere precisely because a test that
  emits from two threads and hopes passes against the bug on nearly every run.

### One aggregate, one thread - and a listener is never on it

Issues #54 and #80. Three properties, three mechanisms, and they are separate on purpose.

- **A scheduler is allocated per `PrinterReactor`, not shared across the farm.** `PrinterThreads`
  is the factory and `CoreConfiguration` declares it as a bean, so an assembly can replace the
  threading model without any class in `core` gaining a property to read.
  `virtualPerPrinter()` hands out **two single-threaded virtual-thread executors per machine** -
  `p3d-printer-<uuid>` for the aggregate, `p3d-listener-<uuid>` for its listeners. Java 25 is the
  toolchain and a serialised virtual thread costs almost nothing idle, which is what makes this
  hold at forty machines rather than one.
- **The thread is named for the printer, with the whole UUID.** A farm-wide stall is diagnosed from
  a thread dump; `single-1` says nothing, and a short prefix says something ambiguous, which is
  worse because it reads as certain. The name can be pasted into the roster.
- **`PrinterThreads` is a factory, not a cache.** Each call returns a new scheduler; the reactor
  that asked owns it and `stop()` disposes it. `release(id)` followed by `openReactor(id)` must get
  live threads, which a cache would not give it.
- **A listener never blocks the aggregate's thread.** `PrinterReactor.onEvent` offers to a
  `Handoff` instead of calling `ApplicationEventPublisher.publishEvent` inline. Before #54 the
  roster's `@Transactional` JPA writes ran on the aggregate's thread, which was the farm's.
- **Ordering is per aggregate and deliberately not global.** It comes from a **single consumer per
  printer**, not from `@Async` - a `ThreadPoolTaskExecutor` with more than one thread reorders
  freely. Events from different printers have no relative order worth preserving, and enforcing one
  rebuilds the shared thread this change removed. Say that in the code when it comes up.
- **The two hand-offs have opposite overflow policies, and that is the decision rather than an
  accident.** *A browser missing an event is a refresh; the roster missing one is a fact about the
  machine that is gone for good.* So the **farm SSE stream** (`EventMessage`, ~1-2/s/machine) is
  `Handoff.droppable` at 256 - bounded, drops, counts the drop, and since #241 *tells its consumer*
  (a `FarmStreamGap` that ends every dashboard; see *every SSE endpoint beats*) - and the
  **roster facts** (`MFirmwareReportedEvent`, `MCapabilityReportedEvent`, `MConnectionChangedEvent`)
  are `Handoff.lossless`. 256 is `publishOn`'s prefetch, which is the bound this replaces; what
  changed is the consequence, because overflowing `publishOn` raised an `onError` that **terminated
  that session's reply stream**.
- **Both hand-offs are on the same listener thread**, so a stuck roster write also fills the farm
  queue. The WARN that logs a farm-stream drop therefore does not only mean "a slow browser"; it
  can equally mean a JPA write is stuck.
- **A roster event is built on the aggregate's thread, including its `LocalDateTime.now()`.** The
  timestamp says when the machine said it, not when the database got round to it - and the gap is
  longest exactly when somebody would be reading those timestamps to find out what happened.
- **IMPORTANT - every command and every reply crosses the aggregate on that aggregate's own thread,
  and since #80 that is true of both halves.** It was true of replies only: `gEvent()` had
  `publishOn(executor)` while `handleConnectCmd` ran `printer.handle(cmd)` on the HTTP worker that
  posted it and `declared(spec)` mutated the aggregate from the `boundedElastic` worker serving a
  `PUT`. **A half-true invariant is worse than a stated limitation** - the next reader sees
  `PrinterThreads`, the per-printer scheduler and the thread name and reasonably concludes the whole
  of it. Every entry point into `PrinterState` now goes through `executor`:
  `publishOn(executor)` where there is an inbound `Mono`/`Flux` to hang it on (`gEvent()`,
  `handle(List)`, `handleConnectCmd(Mono)`), a scheduled task where the caller is a
  listener that must not wait (`handleConnectCmd(ConnectCmd)`, `declared`, and `stop()`'s own
  disconnect), and **`subscribeOn(executor)` where the aggregate is *read* to build the answer**
  (`connection()`, `state()`). `connect()` and `disconnect()` are **private**, which is what keeps
  it true.
- **IMPORTANT - `publishOn` after a `defer` confines nothing, and it reads exactly like it does.**
  `connection()` and `state()` were `Mono.defer(() -> Mono.just(printer.getConnection()))
  .publishOn(executor)` for the whole of #80, and both read the aggregate on the caller's thread:
  **a deferred supplier runs on whichever thread subscribes** - that is what `defer` is for - and
  `publishOn` sits downstream of a value that has already been computed, so it moves where the
  answer is *delivered*, never where it is *read*. For a read, the operator is
  `Mono.fromCallable(printer::getConnection).subscribeOn(executor)`; `fromCallable` over `just`
  because `just` evaluates its argument at assembly, one line earlier still, and it answers empty
  on null so `state()` keeps "no reading yet" without a sentinel. Issue #138, and the reason it
  survived #80's own audit is that the shape *looks* confined, so a claim about confinement has to
  be pinned by a test that records the thread the aggregate was read from
  (`PrinterReactorThreadingTest.aQueryArrivingOnAForeignThreadReadsTheAggregateOnTheAggregatesThread`,
  driven from a thread named `foreign-query` so a caller-thread read fails naming itself rather
  than passing by luck).
  **Confining the read cost nothing, which is the general case for a query that already hops**: the
  answer had to come back through `executor` either way, so there was no latency to save - and the
  value is fresher for it, describing the machine when the task ran rather than when the backlog
  ahead of it started.
- **The payoff is that `volatile` comes off rather than on.** `PrinterReactor.attempts` and
  `PrinterState.spec` are plain fields again, and `PrinterState.g` - the `GSender`, which never had
  an edge at all and was read from an HTTP thread by `handle(ConnectCmd)`'s `M155 S0` - is confined.
  `connect()`'s "is an attempt already in flight" is now **serialised** rather than merely visible,
  which `volatile` never bought. **If a change in this area ends in more `volatile`, it is a patch
  and not a fix**; the test of a confinement fix is that the keyword count goes down.
- ~~**The retry chain needed nothing, and that is measured rather than assumed.**~~ **Wrong, and it
  cost a flaky test for a month before anybody read it as a bug** (#187). It said the companion's
  `filter`, `doBeforeRetry` and `doOnError` run "on whichever thread delivered the failure", which
  `publishOn(executor)` makes this machine's own. The first half is false: **a `retryWhen`
  companion's hooks do not run on the thread that delivered the failure, and no `publishOn` upstream
  of the `retryWhen` can make them.** `RetryBackoffSpec.generateCompanion` is a `concatMap` over the
  failure signals - it calls `filter` and `doBeforeRetry` from that drain loop, and
  `FluxConcatMap`'s drain is entered by whichever of two threads reaches it first: the one
  delivering the next failure, or the one that completed the previous backoff and is still inside
  `FluxRetryWhen`'s `resubscribe` (the `retries` scheduler's, i.e. a farm-wide `parallel-N`). The
  second wins whenever a dial fails inside the window between `resubscribe` being called and
  `innerComplete` setting `active = false`, which is microseconds - so it never happened on a
  developer's machine and happened in CI, and when it did, `doBeforeRetry` moved the aggregate and
  `doOnError` gave up on it from `parallel-15`.
  **Both writing hooks go through `onExecutor` now**, which closes the gap rather than narrowing it:
  what reaches `PrinterState` is a task on that machine's own FIFO queue whichever thread queued it,
  and the hook runs before the backoff delay is even subscribed, so an `onOffline` cannot overtake
  the dial it precedes. The `filter` stays a caller-thread read (the list below is six now): a
  predicate has nowhere to put an answer that has not arrived, and hopping it would mean blocking a
  scheduler thread.
  **`.scheduler(executor)` is not the fix and the reason is measured**: `PrinterThreads`' per-machine
  scheduler wraps a plain `ExecutorService`, so Reactor hands it to
  `DelegateServiceScheduler.UnsupportedScheduledExecutorService`, whose `schedule(task, delay, unit)`
  throws `failWithRejectedNotTimeCapable()` - the first backoff would end the series.
  **Two lessons generalise.** *An operator's documented thread is not a promise unless the
  documentation names the mechanism* - "it runs on the thread that delivered the signal" was read off
  one code path and was true of one of two. And **a confinement test that asserts on the thread a
  third-party operator chose will flake**; assert on the thread the aggregate was *moved* from, which
  is the thing this layer controls.
  `PrinterReactorThreadingTest.aRetryHookRunningOnTheBackoffSchedulerStillMovesTheAggregateOnItsOwnThread`
  forces the interleaving deterministically rather than waiting for it - the dial holds the
  resubscribing thread inside its own `doFinally` (which `FluxDoFinally` runs *after* propagating the
  error, so the refusal is already on the executor's queue) until a marker task of the test's own has
  drained on the aggregate's thread. It fails every run against the unhopped version, naming
  `backoff-1`.
- **Six reads are deliberately answered from the caller's thread, and each is one `volatile`
  read.** `blocksInFlight()` (a progress poll on `JobFeeder`'s timer - putting it on the executor
  would queue a progress question behind every reply), `linked()` (an upload asking whether there is
  a link at all), `busyWith()` and `autotuning()` (both asked by the three-second `SdStatusPoll`,
  and `busyWith()` also by an upload), `snapshot()` (built from volatile references, so a
  subscriber attaching does
  not wait for the machine to be quiet), and the retry chain's own
  `filter(cause -> printer.wantsToBeConnected())` (#187 - a predicate, so there is nowhere to put an
  answer that has not arrived; one stale read costs one dial that `connect()`'s own gate and the
  disconnect behind it already undo). **`blocksInFlight` is the shape to copy** when the same
  question comes up again: a value the aggregate *publishes* beats a question *asked* of it.
  **Six is the whole list, and the javadoc has to keep saying so** (#138): naming exceptions is
  what makes "everything, in both directions" checkable, so a method that reads the aggregate off
  the executor and is *not* on it leaves the next reader believing a guarantee they do not have.
  The discriminator is having to answer **synchronously** - to something on a hot path, or to a
  caller with no callback to hand the answer to -
  these six return a value to a progress timer, a transfer, a poll, every attaching subscriber and a
  retry operator, where
  `connection()`/`state()` hand back a `Mono` no caller can get a value out of without going
  through `executor` anyway, asked once per page load and once per five-second scheduling sweep.
  **A question the aggregate asks of *itself* lives on the aggregate and the reactor delegates**
  (#178): `busyWith()` is `PrinterState`'s, because `handle(PIDAutotune)` has to ask it the same
  question an upload does - *is this machine free for something that holds the wire for minutes* -
  and two spellings of one question are two answers that drift.
- **IMPORTANT - state shared between a machine's aggregate thread and anything else needs its edge
  written down: which field, which thread writes, which thread reads, and what makes the write
  visible.** What is left after #80 is `blocksInFlight`, `ConnectionLifecycle`'s five transition
  fields, and the one immutable value behind each of `ProfileControl`, `TemperatureControl`,
  `SdCardControl`, `EEPROMSettingsControl`, `EndstopsControl` and `PidAutotuneControl` - one
  reference assignment each way, no
  read-modify-write anywhere, so `volatile` is the whole edge and a lock would buy nothing.
  **A session's terminal and queue are one immutable `PrinterReactor.Session` behind one
  `volatile` reference** (#234). Written on the executor by `onConnected` and `disconnect()`, read
  by `feed`, `uploadToCard`, `binaryTransfer`, `sendRaw` and `emergencyStop` from
  whatever thread asks. One reference rather than two `volatile` fields, so no reader can pair one
  session's terminal with another's queue, and the aggregate's `GSender` is bound to the session it
  went online in. The read can still be stale - a link that has just gone - and that is closed by
  a contract rather than an edge; see the next bullet.
  A visibility race cannot be made to fail deterministically, so do not try: state the ordering
  instead, or - better, and what #80 did - remove the sharing. Confinement is assertable:
  `PrinterReactorThreadingTest.aCommandArrivingOnAForeignThreadIsAppliedOnTheAggregatesThread`
  records the thread the aggregate was actually touched from and compares it to
  `p3d-printer-<uuid>`, which is exactly why that name carries the whole UUID.
- **IMPORTANT - a block handed to a session that has ended is refused, never carried into the next
  one, and never reported as taken** (#234). `PrinterReactor.offer` is the one path into a queue
  for `feed`/`uploadToCard`/`sendRaw`, and it answers `PrinterReactor.SessionEnded` (an
  `IllegalStateException`) when there is no session *or* when the queue completed the source
  without the source itself having completed - which is only ever a `PublisherQueue` that had
  already terminated, since a terminated queue answers `addPublisher` with `Mono.empty()`. That was
  the silent loss: between a dropped link and the redial's `onConnected` - the whole backoff - the
  dead session's queue stayed in place, reactor-netty's cancel had terminated it, and a job fed in
  that window **completed with nothing sent and `JobFeeder` reported it `COMPLETED`**. Refuse rather
  than carry because a reconnected machine has lost the state the next block assumes (the reason
  `JobFeeder.watchTheLink` fails a job on a drop and resume-after-disconnect is not implemented),
  and a cool-down or a typed line meant for the old session is stale in the new one. So: `feed`
  fails the job through `JobFeeder.finished`, a cool-down for a session that has gone is refused
  by the aggregate itself (no link, `WRONG_STATE` - it used to be a raw `interject` that got
  `SessionEnded`; #236) and `JobFeeder.coolDown` logs the refusal at WARN, and `sendRaw` answers `false` (a 409 from
  `PrinterControlService`) because the refusal arrives synchronously inside its `subscribe`.
  `PrinterReactorSessionTest` is the specification; its fake outbound cancels on close the way
  reactor-netty does, which is what terminates the queue - `PrinterReactorRetryTest`'s fake keeps
  draining a closed link and could not show this. **One gap stays in `:backend:terminal`**:
  `PublisherQueue.add` checks `terminated` and then adds, so a source added in the instant
  `terminate` runs can be orphaned with its `Mono` never signalled - a hang, not a false success, and
  `JobFeeder.watchTheLink` still fails a feed caught by it. That is `reactive-transport-dev`'s to
  close (an `add` after termination should answer an error, not `Mono.empty()`).
- **An ordering a caller depends on can come from FIFO rather than from blocking, and that is what
  makes the hop free.** `PrinterReactorManager.onSpecDeclared` runs inside the roster's transaction
  and plan item B4 promises the edit has taken effect by the time the `PUT` answers. It now *queues*
  the edit instead of applying it, and the promise survives: the executor is single-threaded and
  FIFO, so a command issued after the `PUT` has returned is necessarily behind the edit. The thing
  to check before relying on that argument is that **nothing reads the aggregate synchronously on
  the way back out** - here `describe()` answers from the roster, not from `PrinterState`.
  `PrinterManagementIntegrationTest.aDeclaredExtruderCountLetsACommandForTheSecondToolThrough` is
  the regression check, and it was verified live: `PUT` with `extruderCount: 2`, then the same
  `POST /set-temp` that was refused a moment earlier reaching the wire as
  `-> N3 M104 S205.00 T1*10`.
- **A test that needs the hop to be invisible uses `PrinterThreads.shared(Schedulers.immediate())`,
  and that is what the seam is for.** `publishOn(immediate())` and `immediate().schedule(...)` both
  run on the calling thread, so a test can read the aggregate on the next line instead of awaiting
  it. Four tests in `PrinterReactorManagerTest` use it for exactly that; everything that is actually
  *about* threading uses `virtualPerPrinter()` and asserts on thread names.
- **An observation must not write an intent.** `ConnectionLifecycle.linkEstablished()` used to set
  `wanted = true` on the grounds that a reactor dialling implied somebody had asked it to. #80
  removed it: a disconnect landing while a dial is already on the wire cannot unmake the socket, so
  the socket coming up afterwards silently put the withdrawn intent back and the machine retried a
  connection the operator had ended. The caller that justified it - one driving the aggregate with
  no `connectRequested()` first - stopped existing when `connect()` gained its own intent gate.
- **A scheduler is disposed by scheduling the disposal as a task on it**, never by calling
  `dispose()` directly. `DelegateServiceScheduler.dispose()` is `shutdownNow()`, which discards the
  queue - and `tryEmitComplete()` has just handed `onComplete` to each subscriber's `publishOn`
  worker *as a task on that scheduler*, so a direct dispose leaves an SSE browser on a deleted
  printer waiting forever. `Schedulers.immediate()`, `single()`, `parallel()` and every cached
  scheduler have a **no-op `dispose()`** (verified in reactor-core 3.8.7), so a test that passes one
  in is unaffected.
- **And it is disposed from `PrinterReactor.publish`, not from `stop()`** - queueing behind the
  completion only helps if the completion is already queued. `stop()` *parks* a `StreamEnd`, and
  `Outbox.emit` drains only when no other thread is already draining; a machine being deleted
  mid-conversation has its aggregate thread inside that loop, so `stop()` returns with the marker
  still queued and nothing completed. Disposing from there schedules `shutdownNow()` onto an
  executor whose queue is *empty* - the `onComplete` does not exist yet - so it runs at once, and
  the completion the other thread produces a moment later is submitted to a scheduler that has
  gone. **The same browser waits forever, one thread later.** So whichever thread drains the marker
  calls `tryEmitComplete()` and then, on that thread and strictly after it, schedules both
  disposals. `PrinterReactorManagerTest.aReleasedReactorCompletesItsUpdateStream` cannot see this -
  nothing else is emitting there, so the marker is published inline and the order is accidentally
  right; `PrinterReactorThreadingTest.aStopThatRacesAnEmissionStillCompletesTheUpdateStream` holds
  a subscriber inside the sink and releases the printer from another thread, which makes it
  certain. **A guard that admits one caller is what makes "dispose once" true** - `stop()`'s
  `stopped` flag means exactly one `StreamEnd` is ever parked, so the `streamEnded` early exit in
  front of the disposal is unreachable for it.

### The persisted connection state is derived, and it has a reader

`printer_entity.connection_state` is written from `MConnectionChangedEvent` and from nowhere else -
only `core` can know this, because knowing it means holding the socket - and
`PrinterEntity.isConnected()` is computed from it rather than stored beside it. It is read once, at
startup: `PrinterReactorManager.onRegistered` redials whatever was connected when the process went
down.

**Both halves are required.** The `connected` boolean this replaced was write-only - nothing in
production ever set it - so a column written by the runtime and read by nothing would have been the
same defect in a new place.

**A connection change is deliberately not re-announced**, unlike a firmware report. The fact came
from `core`, and handing it back to the module that redials on announcements has exactly one
possible effect.

**A roster announcement is acted on once, when this module has no runtime for the machine, and a
machine that is already running is left entirely alone.** That is a contract, not an optimisation.
`MRegisteredEvent` is a statement of current fact re-published about seven times per connect - once
per firmware report, once per capability line, each from a `@Transactional` listener in
`MachineManagementImpl` that reads the row back and announces it again - so `onRegistered` sees "it
was linked" long after it stopped being true. The javadoc used to argue the repetition was harmless
because `connect()` "declines to start a second attempt while one is in flight"; that clause was
load-bearing and false at the one moment it mattered, because `disconnect()` disposes the attempt
and nulls it, so a republication queued behind a disconnect found nothing in flight and redialled.
Thirty "dialling it again" lines and eleven `-> CONNECTING` transitions in one test window, and
`ConnectivityIntegrationTest.disconnectingClosesTheSocket` timing out after thirty seconds on a
machine that never settled.

**The gate is whether a runtime exists; the announcement's own `getState()` cannot be it.** That
state is the *persisted* one and it lags the live aggregate by however much of the printer's
listener queue is still in front of the `MConnectionChangedEvent` that would correct it - the
republication triggers and the connection fact travel the same single-consumer queue, and the
triggers are ahead. The copies that still say `IDLE` for a machine told to disconnect a millisecond
ago are exactly the ones that do the damage. Whether the module holds a runtime is not stale: at
startup there is none, and afterwards there is one that has already been told what to do by
something closer to the truth.

**The startup redial crosses the aggregate, like every other operating command.**
`openReactor(id).handleConnectCmd(new ConnectCmd(true))`, not `openReactor(id).connect()`. The bare
`connect()` was the write side going round `PrinterState.handle(ConnectCmd)`, and it cost two
things: the intent was never set, so a stale announcement could redial a machine whose aggregate
said OFFLINE; and `connect()`'s own `Retry.backoff(...).filter(cause ->
printer.wantsToBeConnected())` was consulting an intent nobody had established, so **a machine
redialled at startup gave up after its first refusal** and nothing said so. Nothing covered that,
which is why it was never seen.

**And it goes through `openReactorIfKnown`, not `openReactor`** (#93). The replica answers empty
for a machine the farm has deleted - which is exactly what a stale announcement is about - and for
a farm already shutting down; `openReactor`'s `IllegalArgumentException` would come out of a
listener and cost whatever is queued behind it. A redial that finds nothing to dial does nothing
and says nothing, which is the right amount.

**`PrinterReactor.connect()` refuses to dial a machine whose aggregate has not asked for a
connection**, as its first statement and before the in-flight check, and it logs the refusal. That
is what makes its "safe to call in any state" claim true rather than nearly true, and it is the
backstop for any future caller that skips the aggregate the way the startup redial did. It is not
silent because thirty seconds of a test timing out is what the silence cost. Since #80 it is also
**private**, along with `disconnect()`, so there is no bare-`connect()` call left to be the caller
it guards against - the gate stays because a backstop whose last caller went away is still the
cheapest statement of the rule, and removing a method's only guard the day its only misuser is
deleted is how the misuse comes back.

Two rules for anything that touches the runtime:

- **A reactor is a resource and must be released.** `PrinterReactorManager` owns the map and
  `release(uuid)` is how one goes away: it stops the reactor, which disposes any retry in flight,
  closes the terminal and *completes* the update sink, so an SSE subscriber is told rather than left
  hanging. Anything that creates a resource here owns stopping it, and says in a test that it did.
- **`openReactor(id)` builds a resource** - which is why it is not called `get` - but it does not
  dial. Its pair is `release(id)`; a printer deleted from the farm releases its runtime through
  `MDeletedEvent` rather than through a call across the module boundary.

## A state machine is a table, a refusal is a value

Plan item C2 added the print queue. The shape it establishes is the one to copy for the next thing
with states in it, and it is the same shape `ConnectionLifecycle` arrived at from the other end.

- **The legal moves live on the enum.** `JobState.canMoveTo` is the whole table. A page choosing
  which buttons to show, a scheduler choosing what it may assign, and the service enforcing it are
  one question; three answers is how a UI comes to offer an action the backend refuses. Assert the
  whole table in a test - every state against every state - rather than the edges that came to mind.
- **The entity moves itself.** `JobEntity.moveTo` returns the event it caused or null, and sets the
  timestamps that belong to the transition: `startedAt` only on the first `RUNNING`, so a resume
  does not make a job look as though it started twice.
- **A refusal is a sealed type, not an exception.** `JobOutcome.Refused` carries where the job
  actually is, what was asked, and a sentence. The REST layer maps it to 409 and 404 without
  guessing from an exception's class. Nothing reaches the database to discover that a move was
  illegal.
- **Terminal means terminal**, including to other terminal states. Re-running means a new row. A
  finished job is a record, and C5 writes recovery information onto exactly those.
- **One event with from/to beats one event per transition.** `releasedAMachine()` is a question a
  scheduler asks and no single `JobStartedEvent`-style record can answer.

## The event publication registry

`@ApplicationModuleListener` is `@TransactionalEventListener` + `@Async` + `@Transactional`, and
turning it on has three consequences worth knowing before the first one is written:

- **It needs its table as a changeset.** `EVENT_PUBLICATION` lives in
  `backend/jobs/src/main/resources/db/changelog/modulith-events.xml`, carried by the first module
  that publishes durably and included by `:app`. Without it every publishing transaction dies on
  commit. Liquibase owns it rather than `spring.modulith.events.jdbc.schema-initialization`, for
  the same reason nothing here uses `ddl-auto`.
- **Every event type must round-trip through JSON, and that is not free.** The registry serialises
  on publish and *deserialises to replay*. `api`'s management events are Kotlin data classes, which
  Jackson cannot construct - so publishing and delivery worked and only recovery was broken, which
  is the half the registry exists for. The fix is a `tools.jackson.databind.JacksonModule` bean
  (Modulith's own extension point); **a `JsonMapper` bean would quietly become the whole
  application's** and let one module decide how the web layer renders JSON.
- **It only works for an event published inside a transaction, and that rules out whole callers.**
  `JobFeedCompleted` is published by `core` from a reactor-netty thread, which has no transaction
  and no database to tie one to - so an `@ApplicationModuleListener` on it was *silently dropped*,
  and a 96,152-block print finished with the job still reading `RUNNING`. Those listeners are plain
  `@EventListener` with their own `@Transactional`, which makes the outcome **at-most-once** and is
  recorded as such. **Before reaching for the annotation, ask where the event is published from.**
- **`@Transactional` goes on the listener, not only on the service method it calls.** A listener
  that calls its own service method is a self-invocation and does not go through the proxy, so the
  transaction the service method asked for never starts.
- **Testing one needs a transaction and a wait.** An event published outside a transaction is
  dropped - that is the point, there is no commit to tie it to - so a test publishes through a
  `TransactionTemplate`, and then awaits, because `@Async` means the publisher returns first. Assert
  on `CompletedEventPublications.findAll()`: that something was written is not the claim, that it
  was *completed* is, because an incomplete publication is what gets replayed on the next start.

## Large content never touches the heap

Plan item C1 added the file store, and the rule it establishes applies to anything else that moves
bulk bytes: a sliced part is tens to hundreds of megabytes, and the failure mode is an
out-of-memory error on the first real print rather than anything a test at one-kilobyte scale would
show.

- **The signature is the enforcement.** `GcodeFileService` takes and returns
  `Publisher<ByteBuffer>`. A `byte[]`, a `String` or a `Resource` anywhere on that path is the whole
  bug. `@RequestBody byte[]` in a controller is the same bug one layer up.
- **`ByteBuffer` and not `DataBuffer`, because `api` carries no framework.** The web layer converts
  at its own edge - which is also where the pooled buffer must be released, so the two jobs belong
  together. It costs one copy per chunk; the alternative was a buffer-lifetime contract across a
  module boundary, which is a rule that holds until somebody changes something that looks unrelated.
- **Demand has to be one at a time, and nothing else is bounded.** `concatMap(f, 1)` requests one
  element, processes it, then asks for the next, so backpressure reaches the socket. `reduce`,
  `doOnNext` and `collectList` all request `Long.MAX_VALUE`; `toIterable` queues 256 elements. Any
  of them turns a bounded pipeline into a buffered one with no visible symptom.
- **Prove it by counting demand, not by measuring the heap.** `GcodeBlobStoreTest` asserts the
  largest single `request(n)` is one. A heap assertion is at the mercy of the collector; this one
  fails deterministically the moment the prefetch changes.
- **Bulk bytes go on a filesystem, not in a column.** Content-addressed by SHA-256, two levels of
  fan-out, which also makes storing idempotent: the same bytes produce the same path, so the dedupe
  is the naming rather than a check.
- **IMPORTANT - a delete is atomic against an upload of the same bytes, and refused while a live job
  holds the file** (#240). Dedupe splits one fact across two stores - the blob on disk, the row in
  the database - so an upload that *skips* its write because the blob is there and then records a
  row, and a delete that removes the blob because no row is on it, each act on what the other is
  about to change. Unlocked, both interleavings left a row whose content was gone (a file that lists
  and fails at print start); `GcodeFileDeleteRaceTest` parks each side at the step through a
  repository proxy and was red 2 of 2 before the fix. **The mechanism is a per-hash lock in
  `GcodeBlobStore`, with the caller's decision carried inside it**: `write(content, commit)` runs the
  publish *and* the service's row commit as one section, `removeUnlessReferenced(hash, check)` runs
  the "is any row still on it" check and the removal as one. Chosen over reference counting (a
  counter column is a second copy of "how many rows have this hash", which the rows already answer)
  and over deferred GC (an unreferenced-blob sweep still needs the same exclusion against an upload
  that has published but not yet committed, so it moves the lock rather than removing it). The lock
  is taken **after** the body has streamed to its temp file, so it is held for a move and a few row
  writes, never for minutes of upload, and the section runs on `boundedElastic` - the last chunk can
  complete on an event loop and the commit is JPA. Every repository call commits on its own, which
  is load-bearing: the row's absence or presence must be visible to the other side before the lock
  is released, so `delete` must not be called inside a transaction. `StripedLocks` (64 stripes, a
  `ReentrantLock` each, JVM-local because one process owns the store) is the primitive.
  **A file a job that has not finished holds is refused** with `FileOutcome.Refused(fileId, heldBy,
  reason)`, row and blob left alone, and `DELETE /api-files/{id}` answers 409 through `Outcomes`;
  the reason names the job and its state, and `client.ts` shows it. Holding states are every
  non-terminal one - `QUEUED`, `ASSIGNED`, `RUNNING`, `PAUSED` - because each will still read the
  bytes; a terminal job holds nothing, since its record keeps the file name and re-running it is a new
  job the queue refuses for a missing file. The question is asked through `api.files.FileReferences`,
  implemented in `jobs` by `JobFileReferences` over `JobRepository` and optional in
  `GcodeFilesModule` (the files tests boot without `jobs`), so `files` names no other module. **The
  check and a concurrent queue are serialised too**: `delete` and `GcodeFileService.withFile(id,
  use)` share a per-id lock (always taken before the per-hash one, never after), and
  `JobServiceImpl.queue` commits its job through the `TransactionTemplate` *inside* `withFile` - an
  `@Transactional` would commit after the hold was let go, and `JobServiceTest.aQueuedJobIsCommittedBeforeTheFileIsLetGo`
  fails under exactly that mutation. A caller of `queue` already inside a transaction would join it
  and lose the guarantee; none does. There is no OctoPrint delete endpoint, so `/api-files` is the
  only door.
- **IMPORTANT - every stored file is capped by `p3d.files.max-bytes`, counted while it streams**
  (#239; default `GcodeBlobStore.DEFAULT_MAX_BYTES`, 1 GiB - several times the largest real sliced
  part, small enough that one request cannot fill a disk). The contract callers depend on:
  `GcodeFileService.store` fails with **`api.files.FileTooLarge`** at the chunk that would cross the
  limit, *before* any of it is written, which cancels the body; the limit is inclusive; and nothing
  is left - `usingWhen` deletes the temp file, `publish` is never reached so no blob exists under
  any hash, and the service's `flatMap` never writes a row. `GcodeFileService.maxBytes()` states the
  number (default method, unbounded, for test doubles) so the web layer asks the store rather than
  re-reading the property. **`FileTooLarge` is the one refusal on this surface that is an error
  signal rather than a value**, because a `Publisher` can only stop reading a body half way through
  by failing; each upload controller converts it to 413 at its own edge through `Outcomes.tooLarge`.
  It is a named type in the service's contract, not the start of an exception-to-status table.
  Two doors, each refused at the earliest point it can be: **`POST /api-files`** refuses a declared
  `Content-Length` over the limit without subscribing the body, and a chunked body by the store's
  count - 413 with `{reason, limitBytes}`, `reason` because `client.ts` shows it; **`POST
  /octoprint/api/files/local`** has its multipart spill capped by `UploadLimits` (next section) and
  answers 413 with OctoPrint's `{"error": ...}` whether the reader or the store refused.
  `GcodeBlobStoreTest`, `GcodeFileSizeLimitTest` (real service and schema: no row, no blob),
  `UploadSizeLimitTest` and `UploadLimitsWiringTest` are the specification.
- **There is exactly one `byte[]` on a bulk path, it is stated rather than hidden, and it has a
  configured ceiling.** A *binary* SD-card transfer (#122) hands the whole file to `MbpTransfer` in
  `:gcode`, which does no I/O and so cannot be fed a block at a time; `SdUploader.wholeOf` collects
  it with `reduce` - unbounded demand, deliberately, since the destination *is* the heap - on
  `boundedElastic`, and anything over `p3d.sd.binary-max-bytes` (64 MiB) is refused as
  `ControlOutcome.wrongState` naming both the size and the limit **before** the one-at-a-time map is
  touched, so a refusal cannot leave the machine marked busy. The ASCII path is unchanged and
  streams. **An exception to this rule is only an exception if the signature says so**: the ceiling
  is checked against `GcodeFile.sizeBytes()` from the store's own record, which is known before a
  byte is read, so the refusal costs no I/O at all. A second one wants the streaming entry point in
  `:gcode` rather than a second ceiling.

### A binary transfer's byte-exactness is opt-out, and the flag reports what ran

Issue #146's "Trim GCode". `PrinterControl.uploadToCard`'s `trim` argument (the signature gained a
`preheat` one after it in #186 - see the next section) and `SdUploadProgressed.trimmed()` are the
contract; `SdUploader.trimmedWholeOf`
is the implementation and `SdCardIntegrationTest` is the specification. Four parts worth stating,
because three of them are asymmetries a reader would otherwise take for bugs:

- **`trim` is only *consultable* on a binary transfer.** The ASCII write loop has stripped comments
  and blank lines on every transfer since it was written - `GcodeLines.blockOf`, unconditional,
  because a comment-only line spends a line number and a buffer slot to say nothing - so the one
  place this can mean anything is the byte-exact path. **Do not make the ASCII strip conditional**:
  it is well covered by `GcodeLinesTest`, it is on the live print path as well as the card path, and
  issue #146 asked for the opposite - a *binary* transfer able to send what the ASCII one already
  sends.
- **`trimmed` is what ran, not what was asked for**, exactly as `binary` is, and for the same
  reason: the SSE event is the only place either can be proved rather than inferred. It is
  therefore resolved in `Transfer`'s constructor as `!binary || trim` and is **always `true` on an
  ASCII transfer** - a fact about the mode, not a choice the caller made. A page reading it back
  is reading what happened to the file on the card.
- **Nothing refuses it.** Unlike `binary`, there is no `Cap:` line behind it and no mode to
  downgrade to - it is host-side behaviour throughout, so the capability-refusal precedent two
  sections up does not apply and `trim` adds no gate to `SdUploader.start`'s ordered checks.
- **`bytesTotal` stays the stored file's size in every mode, so a trimmed binary transfer reports
  `DONE` below 100%.** `bytesSent` is cumulative acknowledged *wire* bytes and a trimmed transfer
  puts fewer of those out than the file holds. Left there deliberately: the trimmed length is not
  known until the file has been read, so an honest denominator would delay the first progress event
  until the whole transfer had been prepared - and it is the same imprecision the ASCII path already
  accepts for `blocksSent` ("worth showing but not dividing"), now in the count that used to be
  exact. **The ceiling is checked against `sizeBytes()` regardless of `trim`** for the same reason:
  sizing it against the trimmed length means reading the file to find out whether it may be read.
  Recorded in `SdUploader`'s class javadoc and in `SdUploadProgressed`'s.

### A preheat overlaps the transfer, and the only thing that makes it work is the order

Issue #186's second half. `PrinterControl.uploadToCard(UUID, UUID, String, boolean binary,
boolean trim, boolean preheat)` and `SdUploadProgressed.preheat()` are the contract;
`PrinterState.handle(CardPreheat, GSender)`, `PrinterReactor.preheatOf` and
`SdUploader.transferOf`/`binaryTransferOf` are the implementation and
`SdCardIntegrationTest`'s seven `preheat*` cases are the specification. Writing a file to a card
takes minutes and so does heating a nozzle, so the option overlaps them. Six parts, and the first is
the whole feature:

- **IMPORTANT - anything that must precede an exclusive transfer on the wire goes INSIDE that
  transfer's own publisher.** This is the general rule, and it cost two attempts to learn.
  `M28 <name>` turns the wire into a file sink until `M29`, and `PrinterReactor.uploadToCard` is
  `addExclusivePublisher`, which **takes the connection when it is called, not when its `Mono` is
  subscribed** - the same fact the section below this one records for #122. Deferring that call
  (`Mono.fromCallable` rather than `Mono.just`) and sequencing the preheat in front of it with
  `.then()` is **not sufficient and shipped broken**: `PrinterReactor.enqueue` makes *every* command
  its own `REGULAR` source in the `PublisherQueue`, an upload is one `REALTIME` *exclusive* source,
  `REALTIME` outranks `REGULAR`, and `PublisherQueue.headThatMayRun` holds an exclusive head back
  only while some other source still has **unspent** demand - so a source that was never given any
  does not block it. **`reactor.handle(...)` completing promises both commands were *enqueued*, never
  that either was *written*.** PR #189's CI caught it on a loaded runner: the machine received
  `[M104 S240.00 T0, M28 B1, M21, M140 S75.00]` - the bed heat arriving after the whole transfer had
  finished, while the same code passed locally and against the simulator every time. **The failure
  answers 200, emits every event, and heats nothing** - or worse: measured by `SdPreheatProbe`
  (`:backend:terminal`) against MarlinSim (`Marlin bugfix-2.1.x`, compiled Nov 18 2026) on
  2026-12-04, a 675-byte file came back **685** with `N7 M28 ctl2.gco`, `N8 G90`, **`N9 M140 S40`** on
  the wire - exactly the ten bytes of an `M140 S40` line filed into the G-code - and the firmware
  answered `ok N9 P15 B2` for the line it had stored. Only the byte count said the bed never heated.
  **Why it hid**: a separate source that *is* still holding demand does block the exclusive head, so
  the probe's own runs came back clean and `M28` merely arrived late - 1,316 ms after the transfer was
  queued, against 2 ms once the source had spent. Timing decided which of lateness, corruption and
  looking correct you got, which is exactly why the ordering is now structural and a unit test on
  `transferOf` can pin it.
- **`M104`/`M140` only. `M109`/`M190` are disqualified, measured.** Acknowledgement latency from the
  same capture, two runs from different starting temperatures: `M104 S40` 10 ms / 6 ms, `M140 S40`
  4 ms / 5 ms, `M109 S40` 37,636 ms / 11,922 ms, `M190 S40` 50,464 ms / 26,215 ms. The waiting forms
  block Marlin's command queue for the whole heat-up plus the `W:` residency countdown, so one sent
  before `M28` would stall the send window and the transfer would not begin until the printer was
  already hot - the exact inverse of the feature - and they emit `echo:busy: processing` throughout,
  which is routed to `onBusy` and **zeroes `sentWithoutAck` in the send window** repeatedly while they
  run. The two `:gcode` classes exist and must stay unreachable from this path; do not add a
  `PrinterState.handle(WaitForHotendTemperature)`.
- **It crosses the aggregate, and is carried in the transfer's own source** (#236; it was the one
  deliberate outbound exception until then). `PrinterState.handle(CardPreheat, GSender into)` makes
  the same decision `handle(SetHotendTemperature)`/`handle(SetBedTemperature)` make - one private
  `setHotend`/`setBed` per command, taking the `GSender` to write to, so the tool-index check and the
  two-decimal `wireTemp` scale (`BigDecimal`, not locale-sensitive `String.format`) exist once - and
  writes into `into`, never into the session's queue. `PrinterReactor.preheatOf(Preheat)` runs it on
  the machine's thread (`fromCallable` + `subscribeOn`, as `state()` does), collecting the blocks;
  `SdUploader.begin` asks for them after every refusal, `publishOn(boundedElastic())`s off the
  aggregate's thread, and hands them to the unchanged `transferOf`/`binaryTransferOf`. No link check
  on it - the transfer's own `offer` answers `SessionEnded` - and a preheat that cannot be decided
  gives the `running` slot back. The bytes did not move: `M104 S240.00 T0`, `M140 S75.00`.
  **Tool 0 only in v1**, which is what `FileMetadata.preheat()` hands over.
  **The rule to carry away: crossing the aggregate orders a command against other commands, not
  against an exclusive source** - so a block that must precede an exclusive transfer is *decided*
  by the aggregate and *carried* by the transfer, and never just handed to `PrinterState.onCommand`
  in front of it.
- **The temperatures are the server's to resolve and the caller cannot name one.** The request carries
  a boolean; `FileMetadata.preheat()` owns the whole rule (both keys present, both numeric, at least
  one above zero, tool 0 out of a per-extruder comma list, PrusaSlicer's `nil` declined) and the two
  key strings are spelled in that record and nowhere else in the farm. The lookup is `metadata(UUID)`,
  blocking, and it goes **inside the one `boundedElastic` callable `SdUploader.start` already
  schedules** for the card name and the file - one round trip, not two - and **only when asked**, so
  an unticked transfer pays for no query (pinned by a store that fails the test if consulted).
- **A file that names nothing is skipped in silence, and nothing cools down afterwards.** The file's
  own start G-code heats the printer when the print begins (measured - a PrusaSlicer `start_gcode` is
  an `M104` on `first_layer_temperature[0]`, then `M190`, then `M109`), so this is an **optimisation
  and never a correctness requirement**: a Cura file transfers normally, `debug` says so, the event
  reports `null`, and nothing sends `M104 S0`. No auto-cooldown on a cancel or a failure either - an
  operator who cancels in order to retry wants it still hot.
- **It goes out from inside `begin(...)`, after `running.putIfAbsent` succeeded, and never from the
  web layer.** Every refusal is in front of it - the card name, the link, `Cap:BINARY_FILE_TRANSFER`,
  `busyWith()`, the job holding the machine, the missing file, and `begin`'s own binary ceiling - and
  on the binary branch it sits *behind the file read*, so a read that fails releases the slot without
  having heated anything. **Heating a printer and then answering 409 leaves it hot with nothing coming
  and no reason for anyone to look**; `aRefusedTransferPreheatsNothing` picks the earliest refusal
  there is (a name carrying `;`, 400 in `UploadToCard`'s constructor) because that is the one a
  preheat implemented beside the request would beat.
- **`SdUploadProgressed.preheat` is nullable and says what ran**, like `binary` and `trimmed` and for
  the same reason - a tick on a file with no fence heats nothing, so the request cannot answer the
  question and the SSE boundary is the only place it can be proved. Attached in `Transfer.at(...)`, so
  it is on the `UPLOADING` events and the terminal one alike. `api.msg` imports `api.files.Preheat`
  for it, which is one Gradle module and one Modulith module, and `ApplicationModulesTest` agrees.

**Verified live on 2026-12-04** against MarlinSim on `localhost:8099` from the real application
(`local` profile, the real H2 file): `-> N44 M104 S240.00 T0*57`, `-> N45 M140 S75.00*72`,
`-> N46 M28 LIVE.GCO*120`, then `<- Done saving file.` and `M20` reporting `LIVE.GCO 124` - exactly
the eight stripped payloads plus a CRLF each, so nothing leaked into the file. The hotend reached
237 C against the 240 target, which is what says the `M104` ran as a command rather than being filed.
Both `SdUploadProgressed` events on `/api-printer/{id}/stream` carried
`"preheat":{"hotend":240,"bed":75}`. The unticked control on the same machine and the same file went
straight to `-> N73 M28 CTL.GCO*51` with no temperature ahead of it.

### IMPORTANT - a transport method that starts listening at subscribe must be subscribed before the block it is listening for

Issue #122, and the shape generalises to anything in `:backend:terminal` that waits for a reply.

**`PrinterReactor.uploadToCard` and `feed` are not lazy.** They are
`PublisherQueue.addExclusivePublisher`/`addPublisher`, which take the connection and begin draining
**when they are called**; the `Mono` handed back is only the completion. So in a method that both
registers a publisher and subscribes a listener, **the statement order is the wire order** - and
`Mono.when`, whose documented subscription order looks like it should fix this, does not, because
the side effect happened while its arguments were being evaluated.

`HostTerminal.binaryTransfer` starts waiting for `echo:Switching to Binary Protocol` at subscribe.
Composing it as the middle of a `concat` that begins with `M28 B1` - which reads as the obvious
shape, since the packets really do belong between the switch and the remount - subscribes it only
*after* that block has gone out. Measured on one trace: `-> N3 M28 B1*73` at `.546`,
`BinaryModeSwitched` delivered at `.548`, the driver beginning to listen at `.551`, then
`gave up: the printer did not switch to binary mode within 10000ms` ten seconds later. Every run
against `MockPrinter`, which answers instantly; on a slow link it would be a flake instead.

**The part worth remembering is that no unit test in this module could see it.** `SdUploaderTest`
drives `binaryTransferOf` with a `TestPublisher`, which stands in for the very thing whose
*subscribe time* is the bug, so both shapes pass identically - 339 tests green in `:backend:core`
with the feature dead on every real printer. `SdCardIntegrationTest` in `:app` is the only guard,
which is the fourth instance of this layer's standing lesson: **a stub cannot test when something
subscribed.**

Two smaller rules fell out and are now contracts:

- **An exclusive publisher's middle must stay alive, not complete.** `Flux.never()` gated by a sink
  that fires when the transfer ends, never `Mono.just("M28 B1")` followed by a completion - a
  completed source releases the exclusivity and lets a temperature poll write an ASCII line into
  the middle of a packet.
- **The gate fires from `doFinally`, so a failure and a cancellation reach it too.** Fire it on
  success only and a failed transfer holds the wire for ever and the machine takes no further
  command of any kind. Verified on the same trace: the driver gave up and `-> N4 M21*20` still went
  out.

### A value that goes on the wire is built by the DSL, never concatenated into a line

Issue #82. `SdUploader.transferOf` opened a transfer with `Mono.just("M28 " + cardName)`, so the one
element of that pipeline that is a *command* rather than a line never reached `code/dsl` and never
met `bareString` - the check #38 put in the one place every consumer passes through. It is
`openingLineFor(cardName)` now: `GEncoder.encode(new StartSDWrite(cardName).encode())`, which is
byte-identical on the wire (`SdCardIntegrationTest` asserts `M28 BENCHY.gco` and did not change) and
refuses `\n`, `\r`, `;`, `*` and anything outside printable ASCII.

- **A check at the request boundary is not a check at the wire.** `PrinterController`'s
  `UploadToCard` runs the name through `SdFileName.checked` and answers 400, so the hole was latent
  - but `PrinterControl.uploadToCard` is a public method of the `api`
  module, `FarmScheduler` already implements that interface and a farm that schedules its own
  uploads is the obvious next caller. **Ask of any string a module takes from a caller: which of my
  callers is not the browser?**
- **The refusal is a value, decided before anything is claimed.** `SdUploader.start` asks
  `whyUnwritable(cardNameFor(requested))` first - in front of the link, the capability and the blocking store
  lookup, because it is pure CPU and certain - and answers `ControlOutcome.wrongState`, which is a
  409 through `Outcomes`. Thrown from `transferOf` instead it would have escaped *after*
  `running.putIfAbsent`, leaving the machine marked busy with no transfer left to clear it: the same
  "a refusal must not leave the machine busy" rule the binary ceiling is checked in front of.
- **The character rule is asked of the construction the transfer actually uses**, by calling
  `openingLineFor` and catching its `IllegalArgumentException` for its message, so there is no second
  copy to drift from the DSL's. Both modes are held to it - a binary transfer carries the name in a
  packet rather than a block, but it would create a file no later `M23 <name>` could select.
- **The rest of the pipeline stays `Flux<String>` on purpose.** The content is arbitrary G-code read
  off the store and not re-parsed; this is not "make the pipeline typed", it is "build the one thing
  that is built". `M29` stays a bare constant: no argument, nothing to check.

### A name longer than DOS 8.3 is silently dropped, not rewritten, so the host shortens it first

Issue #148. A firmware built without `LONG_FILENAME_WRITE_SUPPORT` takes only DOS 8.3 - at most
eight base characters, at most three of extension, every one of them `A-Za-z0-9` - and **does not
truncate or rewrite anything longer: it drops the write and says so where nothing is listening.**
Measured by `LongFileNameProbe` (`:backend:terminal`, also the `probeLongFileName` task) against
MarlinSim (`Marlin bugfix-2.1.x`, compiled Nov 18 2026) on 2026-11-21, repeatable across two
independent connections:

- `M28 eightchr.gco` opens, writes and lists back as `EIGHTCHR.GCO` - eight base characters is the
  boundary that works.
- `M28 ninechars.gco`, one character over, is echoed `echo:Now fresh file: ninechars.gco` and then
  immediately `open failed, File: ninechars.gco.` **The `M28` line still answers `ok`**, so nothing
  in the acknowledgement path notices; nothing is written; the next line meant for the file (`G28`)
  **executed live on the machine** and answered with a position report; `M29` answered a bare `ok`
  with no `Done saving file.`; `M20` showed no trace of the file under any name; `M30` on it
  answered `Deletion failed`.
- `M28 my file.gco` - seven base characters and one space - fails identically, as does
  `M28 a_very_long_benchy_name.gco`. **Length is not the whole rule: a character outside
  `A-Za-z0-9` is enough on its own.**

The design, and the two places it deliberately differs from its neighbours:

- **The gate is `Cap:LFN_WRITE`, via `MachineProfile.hasLongFilenameWrite()` - not
  `Cap:LONG_FILENAME`.** In `Marlin/src/gcode/host/M115.cpp` the latter reports
  `LONG_FILENAME_HOST_SUPPORT` (reading and listing long names) and the former reports
  `LONG_FILENAME_WRITE_SUPPORT` (whether `M28` may create one). They are logically independent and
  only `LFN_WRITE` governs the write. Both read `0` on the measured simulator.
- **It substitutes rather than refuses, and that is a deliberate difference from the
  binary-transfer precedent two sections later.** `Cap:BINARY_FILE_TRANSFER` missing is a 409
  because the operator asked for a *mode* and the server will not silently give them another one;
  #148 asks for an automatic fallback, because the operator asked for a *file to be on the card*
  and a name is a means to that. `SdUploader.cardNameFor(String, boolean)` returns a deterministic
  DOS-8.3 name - four stripped characters of the base, a tilde, a 12-bit fingerprint of the whole
  requested name, the shape VFAT's own `~1`/`~2` short names take - and the existing
  `SdUploadProgressed.cardName()` carries whatever was used back to the browser, so no new field or
  event is needed for the operator to learn the real name.
- **The refusal is decided on the requested name, *before* the substitution.** This is the ordering
  trap: the short-name generator strips everything outside `A-Za-z0-9`, so running it first
  **sanitises a `\n` into an accepted upload** and issue #82's refusal above is gone. The two
  character rules are layered rather than one - a space is a legal bare string and an illegal DOS
  8.3 name - so `start` asks `whyUnwritable(cardNameFor(requested))` and only then computes the
  card name. `SdUploaderTest.aNameThatWouldCorruptTheBlockIsRefusedWithoutTheHttpBoundary` fails
  under the other order, which is how this was found rather than reasoned.
- **The chosen short name is persisted on `GcodeFile`'s own row, not recomputed every upload -
  the repository owner's follow-on request, and the reason is stronger than "the owner asked":
  `shortened` is pure and deterministic *today*, but determinism alone cannot promise a name stays
  the same forever, only that it is reproducible from the same inputs under the same code. A card
  already holding a file under a generated short name must not have that name move under it if the
  fingerprint ever changes - truncating a different number of base characters, hashing with a
  different width, anything - and only persisting the chosen value, not merely computing it
  deterministically, can promise that.** `gcode_file.short_name` (`gcode-files.xml` changeset 2,
  nullable - most rows never need one) carries it, and `GcodeFileEntity` gained `@DynamicUpdate`
  for exactly this write: a row that is otherwise insert-once-and-done (#100's note) now takes one
  more kind of write, and without `@DynamicUpdate` that write would be a full-row `UPDATE` stating
  the wrong thing in SQL about what it decides.
  `GcodeFileService.shortName(UUID)`/`rememberShortName(UUID, String)` are **default methods that
  no-op** ("never cached" / "forget it immediately") precisely so every existing test double for
  the interface - and there are eight - keeps compiling and keeps today's "always recompute"
  behaviour without having to know the SD-card feature exists; only `GcodeFileServiceImpl` and a
  test double built to exercise the cache override them.
  **The read-then-generate-then-write is lazy and scoped to the one case that needs it**:
  `SdUploader.resolveCardName` asks the cache only when `needsShortening` is true - a name that
  already fits DOS 8.3, or a machine that reported `Cap:LFN_WRITE`, never touches the row at all,
  which is why the column is nullable and most rows stay that way. **It is keyed by the file alone,
  not by the request's own name** - correct for every caller in this farm today, since the UI
  always asks for a file under its own stored name (`StorageTab.vue`), so cache key and request
  agree on every real upload; a caller that asked for a different display name for the same file
  would still be handed whatever was cached for the first request, a narrow, named limitation
  rather than a second cache keyed on the pair. **The lookup moved behind the link and capability
  checks in `start`**, not in front of them as the pure character check still is: it is now a
  blocking round trip rather than CPU, so "cheapest and most certain first" puts it after the two
  volatile reads and shares one `boundedElastic` hop with the file-store lookup that was already
  there, rather than adding a second hop for one request.
- **`GcodeFile.shortName` is on the wire, and it answers a different question from
  `SdUploadProgressed.cardName()`.** The progress event says what *this transfer* called the file,
  which is what an operator watching an upload needs; the record's component says what the farm has
  **recorded** for the file, which is what a page matching a stored file against an `M20` listing
  needs - a listing read long after the upload that wrote it, in a session that saw no progress
  event at all. It is the eighth component, declared beside `name` because it is the other name this
  same file goes by, and `GcodeFileEntity.describe()` is the only thing that fills it: the column
  was already loaded on every fetch, so exposing it costs no query and no new endpoint.
  **Null means "never generated", not "the name fits"** - a caller matching names has to try the
  long one too and must not read a null as "no match". Pinned on both sides, because neither half
  proves the other: `GcodeFileContractTest` for the JSON (the field is present-and-null rather than
  absent, so a page reads one shape either way) and `GcodeFileServiceTest` for the round trip
  through `fetch`/`fetchAll`, since a record *being able* to hold the value says nothing about
  `describe()` handing it out - which it did not, for as long as the column existed. The browser's
  mirror in `frontend/src/api/types.ts` is updated in the same change; letting that go stale is the
  exact defect `GcodeFileContractTest` was written for.
- **Open follow-on, named rather than built:** there is no decoder for `open failed, File:…`
  anywhere in `:gcode`, so the firmware's own refusal is still dropped as unread
  (`doc/specs/INTEGRATION_TESTS_spec.md`, *Unmeasured, and marked as such in the code*). Prevention
  is in scope for #148; detection of a prevention that failed - a fingerprint collision, or a
  firmware that refuses a name this rule thinks is safe - is not, and would want a typed `FAILED`
  outcome for `SdUploader` behind it.

## REST, SSE and WebSocket

- **REST** is `@RestController` returning `Mono`/`Flux`, under `/api-manager` for the farm and
  `/api-printer/{id}` for one machine.
- **An empty `Mono` returned from a handler is 200 with a zero-length body, not 404.** A GET-by-id
  answers for an id the farm does not hold by mapping the `Optional` its service returns onto a
  `ResponseEntity`, which is `Outcomes.found(Optional)` and nothing else. The browser reaches these
  endpoints through `getJson`, which calls `response.json()` on whatever arrives and throws a
  syntax error on nothing at all, so the 200-and-empty version surfaces in the UI as a parse
  failure instead of as a status a caller can act on.
  **It is not signalled by an exception** - no `ResponseStatusException` and no `@ResponseStatus`;
  nothing on the REST surface throws for this, and a second mechanism for the same answer is what
  this skill exists to prevent. **The blocking lookup still goes through `offLoop`** - the status
  decision is a `map` downstream of the subscription, so choosing it moves no JPA call back onto an
  event loop.
- **`Optional` is the shape of every id-addressed verb that answers *with* the record, and there is
  no outlier left.** The roster, the file store and the job queue all answer one id with an
  `Optional`, and every handler maps it the same way: `FDMPrinterManagementController.fetch` and
  `.update`, `JobController.fetch`, `GcodeFileController.fetch` and `GcodeFileController.download`
  (which uses `defaultIfEmpty` because its body is a stream rather than a record).
  `/api-manager/{uuid}` was the outlier **twice**, and both halves were the signature rather than
  the handler: `fetch` returned a `Descriptor` and ended in `orElseThrow` until issue #65, and
  `update` did the same until issue #81 - so a `PUT` on a machine another administrator had just
  deleted was a 500 for two more months, in the method next door to the one that was fixed. **When
  a signature-level defect is found, grep its siblings in the same interface before closing it**;
  #65 named this one and left it, and naming it is what made it cheap to find and not what made it
  get fixed.
- **`delete` is the one id-addressed verb that answers 200 for an id the farm does not hold, and
  that is decided rather than left over.** It returns `void`, publishes `MDeletedEvent` only when a
  row was actually removed, and is idempotent: the caller asked for the machine to be gone and it
  is gone. A 404 there would be bought by a second query and would tell a page nothing it could
  act on - the only way to see it is to lose a race with yourself. The distinction to apply to a
  new verb is whether it answers *with* the record (404, so the caller knows why it was handed
  nothing) or merely *about* it (200, because the outcome is the same either way).
  `DELETE /api-files/{id}` follows the same rule for an unknown id (`FileOutcome.Deleted`, 200, no
  body) and adds one refusal, 409 for a file a live job holds (#240).
- **The module's status mapping is stated once, in `Outcomes`, and nowhere else.**
  `ABSENT`/absent -> **404**, `WRONG_STATE` -> **409** with a legible body,
  `MALFORMED` -> **400**, a stored file over `p3d.files.max-bytes` -> **413** (`Outcomes.tooLarge`,
  the one status decided from an error signal - see *Large content never touches the heap*),
  a file delete refused because a live job holds the file (`FileOutcome.Refused`, #240) -> **409**,
  accepted -> 200. 409 and not 400 for the first two because the request was
  well formed and the caller was entitled to make it - the job, the file or the machine simply is not
  where they thought. A refused *command* carries the `Refused` record as its body, because it has a
  sentence worth putting in front of a person; an absent *query* carries nothing, because its status
  says the whole of it. Both `of` methods are exhaustive switches over a sealed type with no
  `default`, so a new variant fails the build - which is how `MALFORMED` arrived: `ControlOutcome`
  is in `api` and `Outcomes` is in `frontend`, so the arm cannot be forgotten.
  **`MALFORMED` is the one refusal about the *request* rather than the machine**, and that is the
  test for a fourth: `ABSENT` and `WRONG_STATE` both describe where the machine is, so a typed
  console line carrying a `;` had no honest mapping - it is not a machine that cannot do something,
  it is a line that must never reach a wire. A new member earns its place by naming a status the
  mapping cannot otherwise reach, never by being a new shade of why; the shade goes in `reason`.
- **A service states a refusal as a value and the REST layer maps the value.** `JobOutcome` for the
  queue, `ControlOutcome` for the control surface - sealed, with a `reason` a page can show.
  **An `@ExceptionHandler`, a `@RestControllerAdvice` keyed on exception class, a `@ResponseStatus`
  or a `ResponseStatusException` on the REST surface is forbidden here**: an exception-to-status
  table drifts away from the code it describes, and it makes the web layer guess which of "not
  found", "that is not allowed" and "the database said no" an `IllegalStateException` meant. Before
  #65, `POST /api-printer/{id}/sd/upload` answered 500 to a file the store did not hold and to a
  printer that was not connected, both ordinary outcomes of clicking a button.
- **`MvcPrinterController.edit` is the one place a `ResponseStatusException` appears, and it is not
  the same mechanism.** It is an HTML page stating a 404 at the point it knows the fact - the
  roster answered empty - rather than a handler classifying something thrown at it from below.
  Nothing there catches an exception; it creates one because a Thymeleaf handler's return type is a
  view name and has no room for a status. The REST surface maps the identical empty `Optional`
  through `Outcomes.found`.
- **SSE is what the UI actually uses**: `produces = TEXT_EVENT_STREAM_VALUE` on
  `/api-printer/{id}/stream`, consumed by `EventSource` in `static/js/lib/client.js`. It is the
  working live channel and the one to extend. **It opens with the aggregate's snapshot** - the
  connection state, the profile and the last temperature - so a late subscriber learns where a
  machine is without waiting for something to happen to it; `GET /api-printer/{id}/connection` answers the same question without a stream.
  **An unknown machine is 404 on every printer read and stream (#230), and for a stream that is
  decided before it opens** - `PrinterControl.updates`/`traffic` answer the stream as one element or
  none, and `Outcomes.stream` maps none to a 404 before a byte is written: an `EventSource` fails for
  good on a 404 and reconnects for ever to a 200 that ends at once. **A read never builds a runtime**:
  `GET /api-printer/{id}`, `/connection` and `FarmScheduler`'s `connection()` answer from
  `runtimeOf` + `knows`, a known machine with none answering `OFFLINE`/no reading as a fresh aggregate
  would; only the streams and the commands go through `openReactorIfKnown`.
- **The farm-wide stream is `GET /api-farm/stream`** (plan item D2), and it is what a dashboard
  should hold instead of one `EventSource` per machine. **It opens nothing**: `FarmEvents` listens
  on the application event bus, where every machine's events already go, rather than subscribing
  through `PrinterControl.updates(id)` - which instantiates a reactor as a side effect and would
  dial forty printers to render a page that is only looking. Each message is an `EventMessage`
  carrying the machine id, so one stream is demultiplexed by the client.
- **A farm-wide sink must not replay, and must not buffer.** A replaying sink holds the last event
  for the farm rather than per machine, which is useless - so a new subscriber gets a *built*
  snapshot (every machine's current state) concatenated with the live sink. And the sink is
  `Sinks.many().multicast().directBestEffort()`: `onBackpressureBuffer` **warms up**, buffering
  everything emitted while nothing is subscribed and handing the whole backlog to the first
  subscriber to arrive. On a farm that runs for days with no dashboard open that is every
  temperature reading since boot. A browser that stops reading must never stall the reactor
  feeding it - and since #241 it is *ended*, never silently shorted (next bullet).
- **IMPORTANT - every SSE endpoint beats, and a snapshot-opened stream that falls behind is
  completed, never silently shorted** (#241). These are contracts callers depend on:
  - **`SseHeartbeat` wraps every SSE endpoint** - `/api-farm/stream`, `/api-printer/{id}/stream`,
    `/api-printer/{id}/terminal/stream`, and any new one. It writes the comment `:heartbeat` every
    `p3d.sse.heartbeat` (default 15 s); an event stays a bare `data:{json}` frame, byte-identical to
    an unwrapped `Flux` (no `event:`, no `id:`); the beat ends when the events end, by completion or
    error, and a downstream cancel cancels the events. A write is the only way WebFlux finds a
    client gone, and a quiet stream (an offline printer) never wrote, so its subscription was held
    for ever. On a printer stream it is applied *inside* `Outcomes.stream`'s found-or-404 decision,
    so #230 holds: 404 before a byte, snapshot first.
  - **A subscriber that falls its backlog behind is completed at once** (`CatchUp`: 1024 for the
    farm, 256 for `PrinterReactor.updates()`), its unread backlog discarded and its feed disposed,
    with one WARN. Both streams open with a snapshot, so **completion is the resync**: an
    `EventSource` reconnects to a 200 that ended and is re-seeded. A `resync` *event* was rejected
    because it would queue behind the backlog of a client that has stopped reading. No new
    browser-visible type exists for this.
  - **A drop in a machine's farm hand-off ends every dashboard.** `Handoff.droppable`'s `gap` runs
    once per run of drops, on the drain thread, after what was parked before the drop;
    `PrinterReactor` publishes `FarmStreamGap(machineId)` (package-private, deliberately not an
    `EventMessage`, so no browser sees it) and `FarmEvents` completes every subscriber attached at
    that moment. The reconnect's snapshot is read off the aggregates, so it is current however far
    the bus lags. `FarmEvents` logs `a farm-wide subscriber detached (<signal>)`; `:app`'s
    `SseHeartbeatIntegrationTest` greps for `(cancel)`.
  - **An in-process subscriber of `PrinterReactor.updates()` is ended by the same rule**, and it is
    not a browser that reconnects, so `JobFeeder`'s two watchers **resubscribe** - they fall
    256+256 (CatchUp plus `publishOn`'s prefetch) behind only if the machine's own thread, which
    delivers to them, is held for that many emissions. The contract: a watcher whose stream ends
    while its feed is live and the reactor is not stopped (`PrinterReactor.isStopped()`) listens
    again, at most `JobFeeder.MAX_GAPS` (16) times per feed, after which the job is **failed**
    rather than left unwatched; a disposed watcher (every `stop`/`finished`) never resubscribes.
    **The snapshot is not enough on its own** - a link that dropped and came back inside the gap
    snapshots as `IDLE`, and `BlocksAbandoned` is never in a snapshot (#85) - so the aggregate
    counts both (`PrinterState.sessionsStarted()`/`abandonments()`, plain, confined, incremented
    before the event is emitted), and each resubscription's first element, delivered on the
    machine's thread after the new subscription is already listening, compares the count with the
    one the watch opened at; a change fails the job. `JobFeederStreamGapTest` is the specification:
    a real reactor and `CatchUp`, the aggregate's thread held while 1,200 events overflow both
    watchers, the event put in the gap; removing the count comparison turns its two gap-hidden cases red.

## Shutdown - the farm lets go before the web layer waits for it

Issue #87. An SSE subscription is a request with no natural end, and Spring Boot 4 turns on
graceful shutdown by default: `WebServerGracefulShutdownLifecycle` waits for every in-flight
request before it gives up, and an open `EventSource` never finishes on its own. Before this, the
farm's two long-lived streams made that wait unconditional - thirty seconds, every time, whether or
not a browser was actually watching - because nothing released a printer's runtime when the
context closed (`PrinterReactorManager.release` was reached only from `MDeletedEvent`) and
`FarmEvents`'s stream had no end-of-stream marker at all.

- **`FarmShutdown`, a `SmartLifecycle` bean, is what lets the farm go.** Its `stop()` calls
  `PrinterReactorManager.releaseAll()` and then `FarmEvents.close()`, which ends the farm-wide
  stream and needs no wait because it owns no scheduler and completes synchronously. Both are
  idempotent and neither builds anything.
- **`releaseAll()` is three phases, each against one shared budget for the whole farm.** It closes
  the manager's gate against opening another runtime, and then: every machine **says goodbye**
  (`PrinterReactor.quiesce(Duration)` - the auto-reports its session started, turned off while its
  socket is still open, `QUIESCE_BUDGET`, one second); every reactor is **stopped** (disconnected,
  completion parked on its `PrinterReactor.updates()` sink, its two schedulers disposed); and then it
  **waits for confirmation that every one of those streams has actually finished at its
  subscribers**, through `PrinterReactor.awaitSubscribersGone(Duration)` (`RELEASE_BUDGET`, five
  seconds). Total 6 s against Boot's thirty-second phase timeout.
  **The budgets are shared rather than per machine**, and the phases are therefore separate passes:
  starting every goodbye before waiting on any, and stopping every reactor before awaiting any,
  is what keeps a farm of forty from costing forty times each figure. A machine that will not take
  its goodbye is logged and left.
  **The quiesce phase is not a disconnect and must never become one** - see *The goodbye is an
  operation of its own* above; `GracefulShutdownIntegrationTest.aFarmShutdownTurnsOffTheAutoReportsItStarted`
  and `...StillDialsTheMachineAgainWhenItComesBack` are the pair that pins both halves. Before #127
  this phase did not exist, so killing the application left every connected printer emitting an
  unsolicited temperature a second into a closed socket until it was power-cycled.
  Blocking inside `releaseAll()` is correct here and not the rule this module otherwise enforces -
  see *Letting go is not the same as having ended* below for why.
- **`getPhase()` must answer `SmartLifecycle.DEFAULT_PHASE` (`Integer.MAX_VALUE`), and staying above
  it is the entire point of the bean.** `DefaultLifecycleProcessor.stopBeans()` stops the
  highest-numbered phase first, and Boot's own `WebServerGracefulShutdownLifecycle` runs at
  `Integer.MAX_VALUE - 1024` - the exact number in its own log line
  (`Shutdown phase 2147482623 ends with 1 bean still running...`). A bean at the default phase
  therefore runs *before* the web layer starts draining in-flight requests, so by the time that
  drain begins there is nothing left to wait for. Lower this phase and the thirty-second hang
  returns silently - nothing except a real graceful-shutdown integration test will ever notice,
  because every unit test and every `@SpringBootTest` that does not boot a real web server and
  send it a real stop is blind to phase ordering altogether.
- **`@PreDestroy` and `DisposableBean` are the wrong hook for anything that must happen before the
  web layer drains, and the reason is ordering, not taste.** Bean destruction runs after every
  `Lifecycle.stop()` phase has already finished - in particular, after
  `WebServerGracefulShutdownLifecycle` has already spent its whole timeout waiting. A
  `@PreDestroy` version of this fix would still close every socket correctly and would still leave
  the entire hang in place, because by the time it ran the wait would already be over.
- **The standing rule this establishes: any publisher this module exposes to an HTTP response must
  have an end-of-stream.** An SSE subscription with no terminal signal is an in-flight request that
  never finishes, and graceful shutdown will wait the whole of its timeout for exactly that. A new
  long-lived stream built the way `FarmEvents.updates()` and `PrinterReactor.updates()` are built
  needs its own `close()`/`stop()` wired into `FarmShutdown` (or a bean like it) the day it is
  added, not discovered the next time someone measures a shutdown.
- **A terminal signal for a stream fed from several threads goes through its outbox, not straight
  at the sink** - `FarmEvents.close()` mirrors `PrinterReactor.stop()` exactly: a sealed `Parked`
  with an `Update` and an `End` arm, `tryEmitComplete()` moved into the `publish` switch, and a
  plain `closed`/`streamEnded` field guarded by the same single-draining-thread guarantee
  `Outbox` gives every other consumer in this module. Calling `tryEmitComplete()` from the
  caller's thread while another thread is mid-drain would terminate the sink underneath an event
  still being published, which is refused with `FAIL_TERMINATED`.

**Letting go of a stream is not the same as the stream having ended.** A `SmartLifecycle.stop()`
that releases a resource feeding an HTTP response must wait, bounded, for that response to have
finished, because the phase that follows it tears the web server down. Parking a terminal signal on
an outbox is not an ending - the thread that drains it may be behind a backlog.

That is why `PrinterReactor` carries an explicit, testable witness for "every subscriber of
`updates()` has actually gone" - `liveSubscribers`, an `AtomicInteger` touched from
`doOnSubscribe`/`doFinally` on whichever thread delivers that subscriber's terminal signal
(completion, error, **or cancellation**, so a browser that simply disappears counts as gone rather
than as a subscriber waited on forever), and `awaitSubscribersGone(Duration)`, a bounded,
non-throwing wait on a `CompletableFuture<Void>` completed from two legitimate racing edges: `stop()`
itself, for a machine nobody was watching, and the last subscriber's own `doFinally`, for one that
was. `PrinterReactorManager.releaseAll()` stops every reactor first and only then awaits them, all
against **one shared budget for the whole farm** (five seconds, well under
`spring.lifecycle.timeout-per-shutdown-phase`'s thirty) - two passes rather than one, because
stopping and awaiting one machine at a time could spend up to forty times that budget on a farm of
forty. The manager's monitor is held only long enough to flip `shuttingDown` and take the map, never
across the wait itself, which is the one place in this class where "do not hold the lock while
blocking" is load-bearing rather than tidiness: holding it would block every concurrent
`openReactorIfKnown`/`runtimeOf` caller for the length of the budget, which is a worse bug than the
one being fixed. `PrinterReactorAwaitSubscribersGoneTest` and
`PrinterReactorManagerTest`'s `releaseAll*` tests pin all of this with real schedulers - a slow
consumer draining a genuine backlog one item at a time makes the hold deterministic, which is what a
test for this class of bug needs: a test that merely releases and hopes passes against a design that
does not wait, on nearly every run, which is exactly how the original fire-and-forget version of
`releaseAll()` passed every test that existed for it.

**And that witness is still not enough, measured against the real integration test
(`GracefulShutdownIntegrationTest`, in `:app`) rather than assumed from reading the code - this is
the live finding to read carefully before trusting the paragraph above.** With
`awaitSubscribersGone` wired in exactly as described, a subscriber consuming its SSE stream slowly
(one element at a time, paced) was cut off with `PrematureCloseException: Connection prematurely
closed DURING response` on **5 of 5** runs, and the original, unpaced case - thought fixed - still
failed on about 1 of those 5, the same order of magnitude as before this witness existed. Read
against the log, `FarmShutdown.stop()` returns within single-digit milliseconds of being called:
`awaitSubscribersGone` genuinely does see `PrinterReactor`'s own Flux complete that fast, because the
whole backlog (a handful of snapshot events) fits in the TCP send buffer and the server writes it
regardless of how slowly the client is actually reading - so the *pacing* the test uses to build a
backlog does not, in fact, hold the server-side Flux open for any measurable time. **The gap this
witness cannot see is one hop further down than `PrinterReactor.updates()`'s own `doFinally`**: that
`onComplete` is delivered on this machine's own listener/aggregate thread, not on the HTTP
connection's Netty event-loop thread, and completing a reactor-netty response from a foreign thread
schedules the actual channel write/flush onto that event loop asynchronously
(`channel.eventLoop().execute(...)`) rather than performing it inline. `awaitSubscribersGone`
returning `true` says this module's own publisher has finished; it says nothing about whether that
scheduled write has actually reached the socket before Boot's `disposeNow()` runs. Closing that gap
needs a witness at the HTTP response itself - something that observes `ServerHttpResponse`'s own
completion on the connection's event loop, which only `:frontend:web-ui` or `:app` can provide, not
`:backend:core`. The one thing this does **not** reach is the final flush of an HTTP response to a
client that is not reading it; see the *Known debt* entry below for where that boundary is, how it
was measured, and why it is deliberately left there.

## Security - who may do what to a farm of heaters

Plan item D3. The rules are written around **consequence**, which is why there are three roles and
not a permission matrix: VIEWER may look, OPERATOR may run the machines, ADMIN may change what the
farm *is* and read the actuator. The middle boundary is the one that matters - *a printer is a
heater, and an unauthenticated `M104 S300` is a safety problem rather than a data one*.

**`.anyExchange().authenticated()` is the last rule, so a path nobody thought about is closed.**
Adding an endpoint without adding a rule makes it require a login rather than making it public.

### The session cookie is forced, not chosen

`EventSource` cannot set an `Authorization` header. A bearer token would therefore mean credentials
in a query string, where they end up in access logs and `Referer` headers. So the farm authenticates
with a session cookie - and a cookie-authenticated API **needs CSRF protection**, which is why the
token, the `X-XSRF-TOKEN` header in `client.js` and the hidden fields in the Thymeleaf forms are all
part of the same change.

Three things about that are not obvious and each one was found by running, not by reading:

- **The token the server issues is not the token it accepts, by default.** Spring Security's default
  request handler masks the rendered token (BREACH mitigation), so a client that reads the
  `XSRF-TOKEN` cookie and echoes it back is refused with **403 Access Denied** - while the cookie
  plainly holds the value being sent. State `ServerCsrfTokenRequestAttributeHandler` explicitly;
  that is the documented configuration for a client that reads the cookie.
- **`CookieServerCsrfTokenRepository` writes the cookie lazily.** Nothing subscribes to the token on
  a plain GET, so no cookie is issued and the first POST fails. The `WebFilter` in
  `SecurityConfiguration` that subscribes to it is load-bearing, not boilerplate.
- **Thymeleaf does not add the CSRF field on WebFlux.** The `RequestDataValueProcessor` that does it
  automatically is a servlet-stack feature, and nearly every example online relies on it. A form
  rendered without the field is posted without a token and rejected by the filter that issued one -
  a 403 on a page that looks completely normal. `PageModelAdvice` puts `_csrf` in every page's
  model; a new template with a form needs the hidden field.

### One password encoder, declared by the module that writes hashes

`IdentityModule` declares the `PasswordEncoder`, and `SecurityConfiguration` **hands it to the
authentication manager explicitly**. Leaving that out is not a subtle bug: the manager defaults to a
*delegating* encoder that reads a `{bcrypt}` prefix off the stored hash, finds none, and throws - so
the login page answers **500** rather than "wrong password".

Two encoders configured differently would be worse: the farm would write passwords with one scheme
and check them with another. There is exactly one bean, and `frontend` injects it as a framework
type rather than naming `identity`.

### `identity` owns the people; `frontend` owns the request

Authenticating a *request* needs a request, and `frontend` is the only submodel that has one. So
the filter chain, the login page and the user-admin endpoints are there, and the table, the hashing
and the bootstrap are in `:backend:identity`, which has **no web dependency at all**.

That split is what lets `FarmUserDirectory.add` take a **raw password** and return a user carrying
only a hash: cleartext exists for the length of one call, and no other module can store, log or
forward one. Nothing in `api` can carry a password - `FarmUser` has a hash and `api` names no
framework, which is what keeps Spring Security out of the module both the web side and the
persistence side depend on.

Users are deliberately **not** part of `printer-management`. A module that answers "what printers
are there" has no business also answering "who may log in".

### Sessions live in the database, and Boot will not wire that for you

A signed-in session is a row, not a field: `:backend:identity` keeps them with Spring Session's
JDBC repository so a restart does not sign the whole farm out. Four things about that setup are
load-bearing.

- **Boot's reactive session auto-configuration covers Redis and MongoDB only.** Given a
  `ReactiveSessionRepository` of any other kind it configures nothing and **logs nothing**, and
  WebFlux carries on with `InMemoryWebSessionStore`. Everything looks right - the tables exist, the
  repository is a bean, the tests pass - and a restart still signs everybody out. That is how it
  was found: the implementation was finished and the live check still answered 401.
  `SessionStoreConfiguration` in `frontend` declares the `WebSessionManager` explicitly, and it has
  to stay there because `WebSessionManager` is a WebFlux type.
- **There is no reactive JDBC repository in Spring Session**, so `ReactiveJdbcSessions` wraps the
  blocking one with `subscribeOn(boundedElastic())`. This is the cardinal rule at its most
  load-bearing: a session is read on **every single request**, so a JDBC call left on the event
  loop is the whole farm serialised behind one pool. Do not reimplement the repository - session
  identifiers, expiry and cascade deletion are security-sensitive and Spring Session's version has
  had far more eyes on it.
- **Wiring it by hand means owning the housekeeping.** Spring Session's own configuration class
  schedules the expiry sweep; `ExpiredSessionSweeper` is that obligation, and without it the table
  grows by a row per sign-in forever. Everything created has an owner that releases it.
- **The transaction template is `REQUIRES_NEW`,** as Spring Session's own is. A session is saved at
  the end of a request that may already be in a transaction, and joining it would tie staying
  signed in to whether that unrelated work commits.

Two smaller traps: Spring Session's `JdbcSession` is **package-private**, so a generic helper
method is how the compiler infers a type that cannot be written down; and a **negative**
`maxInactiveInterval` means *never expires*, not *already expired*, so ageing a session out in a
test needs a short interval and a last-accessed time in the past.

The schema is a Liquibase fragment with **logical** types rather than Spring Session's shipped DDL:
`ATTRIBUTE_BYTES` is `blob`, which resolves to `LONGVARBINARY` on H2 and `BYTEA` on PostgreSQL. The
table and column *names* are Spring Session's and its SQL is written against them literally, so a
rename there is a runtime failure rather than a compile one.

### A slicer authenticates as a machine, on a chain of its own

Issue #181, first two pieces. `/octoprint/**` is a **second `SecurityWebFilterChain`**, and it
shares nothing with the browser's but the file it is declared in: an `X-Api-Key` header, no session,
no CSRF, no login page, no role. The whole design follows from *the key is also the address* - a
slicer profile for a farm of forty machines differs only by its token, so there is no printer id in
the path and no port per machine, and `PrinterApiKeyAuthentication`'s principal is a `UUID` rather
than a person.

- **`@Order(1)` on the slicer chain and `@Order(LOWEST_PRECEDENCE)` on `farmSecurity` is what makes
  the scoping an exclusion rather than a preference.** Spring sorts the
  `List<SecurityWebFilterChain>` it injects into Spring Security's own configuration, and
  `WebFilterChainProxy` uses the **first** chain whose matcher accepts the exchange and no others -
  so `farmSecurity`'s `anyExchange().authenticated()` is never evaluated against an `/octoprint/**`
  request. `farmSecurity`'s order was an un-annotated default before and is stated now, because a
  default that has to hold is worth writing down. Both halves are measured, not reasoned:
  **an administrator with a valid session and no key gets 401**, and **a valid printer key gets 401
  or a redirect from `/api-manager`, `/api-farm/stream`, `/actuator/health` and `/`**.
  `OctoPrintSecurityTest` is the specification, and it tests the mutual direction deliberately - two
  chains that overlapped either way would each hand out the other's access.
- **The filter never answers a status itself.** A missing, blank or unknown key leaves the context
  empty and the chain's own `HttpStatusServerEntryPoint(UNAUTHORIZED)` decides, for the same reason
  this module has no `@ExceptionHandler`: a second place deciding what an unauthenticated request is
  worth is a second mapping to drift. A refused write is therefore **401 and not 403** - the exact
  opposite of `FarmSecurityTest.anAnonymousWriteIsRefusedForWantOfACsrfToken`, which is the sharpest
  single signal that the right chain answered.
- **The request cache has to be disabled, and that is the non-obvious one.** `ServerHttpSecurity`'s
  default is `WebSessionServerRequestCache`, whose `getMatchingRequest` calls
  `exchange.getSession()` - so leaving it would make every `/octoprint/**` request, *including every
  refused one*, touch the database-backed session store. `NoOpServerRequestCache.getInstance()`, and
  `NoOpServerSecurityContextRepository.getInstance()` beside it; a saved request exists only to be
  replayed after a login form and there is no form here. `OctoPrintSecurityTest` asserts that neither
  a `SESSION` nor an `XSRF-TOKEN` cookie is issued.
- **`LocalDevAutoLogin` is deliberately not added to this chain.** Under the `local` profile a
  browser arrives signed in as the administrator; a slicer still needs a real key, because the key is
  also what says *which machine* and no auto-login could supply that.
- **The lookup is one indexed query per request, on `boundedElastic`, and nothing caches it** - so a
  rotated key stops working on the next request rather than whenever a cache expired. The stated
  consequence is that **the rest of the exchange continues on that worker**, since a `subscribeOn`
  upstream of a `flatMap` moves the inner publisher too; correct here rather than merely tolerable,
  because what lives under this prefix is a multipart upload being written to the file store.

**A bearer credential does not ride on a general-purpose projection.** `printer_entity.api_key` is
read through `MachineManagementService.apiKey(UUID)` and **not** as a component of `Descriptor`,
which is what `GET /api-manager` hands every signed-in `VIEWER` and what every page's sidebar model
carries - the same reasoning that keeps a password hash off `UserController.Account`. The REST
contract is `GET /api-manager/{uuid}/api-key` and
`POST /api-manager/{uuid}/api-key/regenerate`, both answering `{"apiKey": "..."}`
(`FDMPrinterManagementController.ApiKeyView`) or 404 through `Outcomes.found`, and **both `ADMIN`**.
The GET rule is stated *ahead of* the chain's general `GET /api-manager/**` `VIEWER` rule, because
matchers are consulted in declaration order and one placed after it would never be reached - nothing
except a test can tell those two orderings apart, which is why `FarmSecurityTest` asserts the pair.
`POST` needed no new rule (`POST /api-manager/**` is already `ADMIN`) and is asserted anyway.
`MachineSpecBindingTest.theRosterProjectionCarriesNoKey` greps the roster's own bodies, because the
failure guarded against is a component added to `Descriptor`: it would compile, look right, and
publish every printer's credential.

- **The key is a 256-bit URL-safe token, never a `UUID`** (`ApiKeys`): 43 characters of
  `[A-Za-z0-9_-]`, so it survives a header, a shell and a query string. A `UUID` has fixed version
  and variant bits and - more to the point - reads as an identifier, which is how it ends up in a log.
- **It is minted in `PrinterEntity`'s registration constructor, and `@AllArgsConstructor` was deleted
  to make that true.** Lombok's version took every field and had no callers; once a credential existed
  it was the one path that could produce a machine with a null or caller-chosen key. Hibernate's
  `@NoArgsConstructor` is exempt - it is handed the persisted value by reflection.
- **`machineByApiKey` refuses a null or blank key before querying.** `findByApiKey(null)` is
  `WHERE api_key IS NULL`, so on a database that somehow held a keyless row a caller offering no
  credential would be handed whichever machine that was.

**A column every existing row needs a computed value for is backfilled by a `customChange`, and
`BackfillApiKeys` is the first one in this repository.** There was no precedent; the reason it is not
SQL is that there is none that is portable - H2's `RANDOM_UUID()` and PostgreSQL's
`gen_random_uuid()` are both exactly the structured value `ApiKeys` exists to avoid - so the
migration calls the same generator a registration does and a migrated row is indistinguishable from a
fresh one. Three properties to copy:

- **Nullable column, then backfill, then the unique constraint, in that order inside one changeset.**
  Nullable is what lets the column be added to a populated database at all; the constraint comes last
  because both H2 and PostgreSQL allow repeated nulls, so an index added first would be satisfied and
  say nothing.
- **`getObject`/`setObject` for a `uuid` column, never `getString`/`setString`.** PostgreSQL refuses
  `uuid = varchar` outright where H2 silently coerces - the difference that makes a migration pass in
  development and fail on the one database it exists for.
- **IMPORTANT - a migration can only be observed on rows that were already there, so it needs a test
  of its own.** Verified live: the changeset applied forward against this repository's populated
  `./data/printersdb` (`Columns api_key(varchar(64)) added to printer_entity`, then
  `Rows affected: 0`) - which proved the DDL and **nothing at all** about the backfill, because that
  database happened to hold no printer rows. `ApiKeyBackfillTest` inserts a keyless row through plain
  JDBC (the entity cannot produce one), drives the change task the way Liquibase does on the same
  connection, and rolls back; it fails `2 of 3` under a mutation that makes `execute` a no-op. The
  failure it guards is silent: an existing farm comes up with every printer keyless, every slicer gets
  a 401, and no log line says why.

Three smaller findings from building it, each cheaper to read than to rediscover:

- **Netty validates outgoing header values**, so a whitespace-only `X-Api-Key` cannot be sent over
  HTTP at all - `WebClientRequestException: Validation failed for header 'X-Api-Key'` at the client.
  The empty-header case is asserted over HTTP and the whitespace case on the service.
- **A `@Component`-annotated member class of a `@TestConfiguration` is registered by the configuration
  class parser on its own.** Declaring a `@Bean` method for it as well makes two beans with the same
  mappings: *"Ambiguous mapping. Cannot map 'whichMachine' method"*, and the whole context fails to
  load.
- **`*/` inside a javadoc `{@code ...}` ends the comment.** `{@code /api-manager/*/api-key}` broke
  the build with *"compact source file should not have package declaration"*, which names nothing
  near the actual line.

**Live probe, 2026-12-03**, against the application on `localhost:8080` with the real H2 file: a
registered machine answered `{"apiKey":"BPLQ_2nTeamp-V75T6n5EITRIrBtCFJ2a9bxPBlEsRo"}`, the rotation
answered a different 43-character key, the create response carried no `apiKey` field, and
`GET /octoprint/api/version` answered **404 with a valid key** (authenticated, no controller yet) and
**401 with a bad key, with no key, and with an administrator's session**.

**What is not built yet, and is follow-on work rather than debt**: the edit page's "Slicer upload"
panel, and anything past the four endpoints below - control commands, websocket push, SD card.

### The four endpoints, and the one that is a domain decision

`OctoPrintController` in `frontend` (not a sub-package, so it can reach `Outcomes` - this module's
only status mapping is package-private and a sibling package would force either a second mapping or
a visibility widening of the thing whose whole value is being the only one). `GET /octoprint/api/version`
answers OctoPrint's pre-2.0 shape (`api`/`server`/`text`, `text` starting with the word
`OctoPrint`, which is what PrusaSlicer tests the connection on); `POST /octoprint/api/files/local`
is the upload; `GET /octoprint/api/job` and `GET /octoprint/api/printer` are scoped reads. An
unmapped path under the prefix is an ordinary **authenticated 404** - asserted, because "there is no
SPA catch-all here" is a claim about something that is not in this file.

- **IMPORTANT - an upload that did not ask to print queues nothing at all.** In this farm,
  **queueing a job *is* asking for it to run**: `FarmScheduler.onJobStateChanged` hears the
  transition `queue` publishes and its pass both **assigns and starts**. So there is no held-back
  state for "in the library, not printing" - the library is the file store, which is where such an
  upload stops. A design that queued the job and started it only on `print=true` reads correct and
  prints every file a slicer ever sent, on whichever machine happened to be idle, within
  milliseconds. OctoPrint's `select` is read back in `effectiveSelect` and otherwise ignored for the
  same reason; `path` and `userdata` are not read.
- **When it does print, the job is pinned to the machine *before* being assigned to it** -
  `JobRequirements(machineId, …)`, not `any()` - so a scheduler pass that gets there first can only
  give it to the same printer. The pass can still win the race, in which case this request's own
  `assign` is refused and the slicer gets a 409 naming where the job went while the print runs on
  the right machine. A stated limitation; the half that is closed is the one that matters.
- **Truthiness is OctoPrint's own**: `valid_boolean_trues` is `[True, "true", "yes", "y", "1"]`, so
  the difference between `1` and `true` is not the difference between a print and a file.
- **Every refusal goes through `Outcomes`, including here.** The one exception is a body with no
  usable `file` part, which is a 400 this class decides itself: nothing was stored, so there is no
  record for `Outcomes` to say where it is. A part named `file` with **no filename** is the same
  400 - the reader hands that back as a `FormFieldPart` and a cast would be a 500.
- **The controller holds the file store and the job queue and deliberately not `PrinterControl`.**
  When this was written every method there went through `PrinterReactorManager.openReactor`, which
  *creates* a runtime - two threads, a sink, a dial - so reading a live connection state or a
  temperature for a poll would have stood a printer up for a slicer that is only looking. Since #230
  the two reads build nothing; the choice is unrevisited rather than reaffirmed. That is why `Flags.operational` and
  `Sd.ready` say what they say, and why `/job` reports `Job.fileName()` rather than looking the file
  row up for `size`/`estimatedPrintTime`: it is one of two endpoints a slicer polls *while watching
  a print*, and forty machines watched is forty queries a second for two numbers the slicer wrote.
  A **finished** job is not the current one - `forMachine` answers with a machine's whole history,
  so without the filter a week-old `COMPLETED` print is reported as current for ever.

### Multipart is the protocol's choice, and three measured facts make it safe

The opposite of `GcodeFileController`, whose raw body is a decision it gets to make: OctoPrint's
wire format for this endpoint genuinely is multipart, so `@RequestBody Flux<Part>` it is. All three
facts below are read out of Spring 7.0.9's own source, and the second is the one that was about to
be got wrong:

- **A part over `spring.webflux.multipart.max-in-memory-size` spills to a `.multipart` temp file**
  and only its first 256 KiB is ever on the heap. Boot's default **is** the bound a hundred-megabyte
  part needs, so this build leaves it alone rather than stating it.
- **Setting that property to `0` would break every upload**, not tighten it.
  `PartGenerator.FormFieldState#body` fails a *form field* whose length is not strictly below the
  limit, so a four-byte `print=true` would answer
  `Form field value exceeded the memory usage limit of 0 bytes`. One number bounds both kinds of
  part and only the file kind can spill.
- **Nothing deletes the temp file when the part's content is read** - `Part#delete` is the only
  thing that does (`DefaultParts.FileContent#delete`). Hence `Mono.usingWhen`, which releases every
  part on success, on refusal **and** on cancellation. Without it every slicer upload leaves a
  second copy of the file on disk for ever. **The resource is the parts as they arrive, not a
  `collectList`** (#239): a list resource is only acquired once the body is read whole, so a part
  that had already spilled was leaked when a *later* part failed the request.
- **The spill is capped by the store's limit, and `p3d.files.max-bytes` wins over Boot's
  properties** (#239). `UploadLimits` is a `CodecCustomizer` setting `maxDiskUsagePerPart` to
  `GcodeFileService.maxBytes()` and `maxParts` to 16, so a request spills at most 16 x the limit.
  It is ordered `LOWEST_PRECEDENCE` because Boot's own multipart customizer is `@Order(0)` and
  writes `-1` (unbounded) for both on every boot - so `spring.webflux.multipart.max-disk-usage-per-part`
  and `max-parts` are overridden, not merged. The reader's refusal (`count <= max` passes, so the
  limit is inclusive as in the store; it deletes its own temp file) arrives as Spring's
  `ContentTooLargeException` on the parts flux, which the controller maps to `FileTooLarge` and
  then to 413. Too many parts is Spring's own 400, not OctoPrint-shaped.

Because the reader buffers rather than streams, a `Part` is emitted only once it is whole, so
the held list holds file *handles* and not file *bytes* - and routing by `part.name()` is then
order-independent, which matters because the three slicers do not agree on whether `print` precedes
`file`. The cost is named rather than fixed: a spilled part is re-read in **1024-byte** chunks
(`FileContent#content`), so a 200 MiB upload crosses the pipeline in ~205,000 pieces where
`/api-files` gets netty's own tens-of-kilobytes buffers - measured live at **1.59 MiB in 200 ms**,
so ~27 s of copy on a 200 MiB file, on top of one extra disk write.

**`DataBuffers.copyAndRelease` is the one `DataBuffer` -> `ByteBuffer` conversion in this module**,
shared by both bulk inbound paths. The copy is required either way, and the two paths are fed
differently: the raw body carries netty's pooled buffers, a multipart part carries plain heap ones
(`DefaultDataBufferFactory.sharedInstance`, in both the in-memory and the temp-file case - which is
also why an unread part leaks no pooled buffer and `delete()` alone is the whole of the cleanup).

### IMPORTANT - a `@Bean WebFilter` is a global filter as well as whatever a chain does with it

`LocalDevAutoLogin` is wired into `farmSecurity`'s chain at `AUTHENTICATION`, and
`WebHttpHandlerBuilder` **also** collects it as a global `WebFilter` bean - which runs *after*
whichever chain matched the request, because Spring Security's whole chain is one filter at order
`-100`. So it ran against `/octoprint/**` too, the chain it is documented as not being part of, and
unconditionally replaced the resolved printer with the administrator. Measured live on 2026-12-03:
`GET /octoprint/api/printer` answering **500** with
`Cannot cast UsernamePasswordAuthenticationToken to PrinterApiKeyAuthentication` for a request
holding a perfectly good key, on a build whose every other test was green.

The fix is that **an auto-login declines when the context already carries an authentication** - the
right rule anyway, since the convenience is for a caller who presented *nothing* and a credential
that was actually presented outranks it. The farm's own convenience is untouched, because the
in-chain copy runs before `authorizeExchange` on a context that is still empty.
`LocalProfileAutoLoginTest` is the guard and it **has to run under `@ActiveProfiles("local")`** - no
other test has that bean in its context at all, which is the whole reason nothing caught this.
**Before relying on a filter being scoped to a chain, ask whether it is also a bean of type
`WebFilter`.**

**`OctoPrintSecurityTest.Placeholder` is deleted rather than kept.** What it existed to prove was
not "a 200 happened" but *which* printer the key resolved to, and `GET /octoprint/api/job` proves
exactly that through the production path, because `Collaborators.forMachine` answers for the
slicer's machine and throws for any other. Its write assertion is now a `POST /files/local` with no
`file` part, asserted as **400**: reaching the controller is what a 400 means here, the same way
`BootVuejsApplicationTests` treats a 500 as the useful signal. A second, parallel surface under
this prefix would only be a place for the two to drift.

**Live probe, 2026-12-03**, against MarlinSim on `localhost:8099` with the real H2 file and the
`local` profile: `/version`, `/printer` and `/job` all 200 under a valid key and 401 without one,
`/octoprint/api/settings` 404; a 213-byte upload with `select=true` and no `print` answered **201**
and left `GET /api-jobs` **empty**; the same upload with `print=true` answered 201 and put thirteen
blocks on the wire, `-> N21 G90*35` through `-> N33 M140 S0*85`, with
`QUEUED -> ASSIGNED -> RUNNING -> COMPLETED` and `blocksSent 13, bytesSent 216/216`; `print=1`
printed likewise; a body with no `file` part answered 400 with `{"error":…}` and stored nothing; and
a **1.59 MiB** upload created the process's first `spring-multipart-*` directory - proving the spill
- and left **zero** `.multipart` files behind.

### Rules for new work here

- **`ReactiveUserDetailsService` is called on an event loop.** `FarmUserDetailsService` wraps the
  blocking directory in `Mono.fromCallable(...).subscribeOn(Schedulers.boundedElastic())`, and
  `fromCallable` rather than `just` because `just` evaluates eagerly on the calling thread. A login
  is the one request every user makes, at shift change, when the farm is busiest.
- **Never return `FarmUser` from a controller.** It carries the hash. `UserController.Account` is
  the wire shape and has no such field *by construction* rather than by remembering to strip it.
- **A machine caller gets 401; a browser gets a redirect.** One entry point for the whole
  application would send a `fetch` to the login page, which follows the redirect and receives **200
  and a page of HTML** - so an expired session shows up as a JSON parse error, and a test asserting
  "this endpoint is protected" passes against a 200.
- **An anonymous write is refused by CSRF (403) before authentication is consulted (401).** Both are
  correct and the order is fixed. A test that accepts either would keep passing if authentication
  were removed altogether, so assert the specific one and cover the other case separately.
- **There is no default password.** `InitialAdmin` runs only when the roster is **empty** - not
  "when the admin is missing", so a deliberately deleted account does not come back on restart - and
  either uses `p3d.security.initial-admin.password` or generates 192 bits and logs them once.
- **The `local` profile bypasses the whole of the above, and the gate is the profile name alone**
  (issue #90). `LocalDevAutoLogin`, `@Profile("local")` in `frontend`, exposes a `WebFilter` bean
  that writes an already-authenticated `admin`/`ROLE_ADMIN` `Authentication` into the reactive
  security context of every request. It must be wired in at
  `SecurityWebFiltersOrder.AUTHENTICATION` inside `SecurityConfiguration`'s own chain, not left as a
  bare global `@Bean WebFilter`: Spring Security's whole chain is itself one filter at order `-100`,
  so a plain global filter runs *after* it and writes the context too late for `authorizeExchange`
  to see. Under any other profile the bean does not exist - `SecurityConfiguration` takes it as
  `Optional<WebFilter>`, qualified by bean name, so its absence changes nothing about the chain - and
  it touches no other rule: CSRF is still enforced on a write, so this is an anonymous-read and
  anonymous-login convenience, not a way to skip the CSRF token too. Start the application with
  `-Dspring.profiles.active=local` (or `SPRING_PROFILES_ACTIVE=local`). `:app` ships
  `application-local.properties` (#235) carrying only `logging.level.org.qw3rtrun=TRACE`; the
  default in `application.properties` is INFO, so a per-block or per-event log line in this layer
  belongs at DEBUG/TRACE, with any argument that costs formatting made lazy.

### Testing it

`FarmSecurityTest` binds `WebTestClient` to a **real port** and performs the browser's actual
sign-in: fetch the page, read the `XSRF-TOKEN` cookie, post the form, keep the session. A mock
exchange skips exactly the hand-off most likely to be wrong.

**The useful signal is 500.** The collaborators in `BootVuejsApplicationTests.Collaborators` throw
on every call, so a 500 proves the request reached application code and a 401 or 403 proves it did
not. A test that only checked for "not 200" would pass against an application that was merely
broken.


- **There is no WebSocket channel, and that is deliberate.** `WSGPrinterHandler` was deleted in A4:
  it read a session attribute nothing wrote, so its id was always null, and no client ever connected
  to `/ws-printer/*`. If one is wanted later it is a day's work on a *working* SSE contract, and it
  should be written against the farm-wide stream of plan item D2 rather than the per-printer one.
- **A request body is a `frontend/command` record, never a `:gcode` command class.** The REST
  contract used to follow the Marlin command set, so a rename by the generator was a breaking API
  change - and one had already happened silently, with `/auto-report-temp` binding a `seconds` field
  while the browser sent `period`. The payload records live in the web module and translate
  themselves; everything behind `PrinterControl` is `GRq`.
- **IMPORTANT - an optional field on a request-body record is a boxed type, never a primitive.**
  This build is on Jackson 3 (`tools.jackson`), where `DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES`
  is **on by default**, so a record component declared `boolean`/`int` does *not* default to
  `false`/`0` when the browser omits the field - the whole request is **400** with
  *"Cannot map `null` into type `boolean`"*. Measured on #122: `UploadToCard(UUID, String, boolean)`
  made every existing `/sd/upload` body - the ones with no `binary` field at all - a bad request,
  and five tests in `PrinterCommandBindingTest` caught it in one run. The fix is `Boolean` plus one
  line in the compact constructor (`binary = binary != null && binary;`), which is also why
  `HomeAxes` and `MoveAxes` carry `Boolean` rather than `boolean`: it keeps the accessor non-null,
  so nothing downstream has to know. **Do not reach for `FAIL_ON_NULL_FOR_PRIMITIVES = false`
  instead** - that is a `JsonMapper` bean, which would become the whole application's and let one
  endpoint decide how every other one binds.
- **The browser's contracts are pinned by test, because the build does not compile the browser.**
  `PrinterCommandBindingTest` for what it posts and `EventStreamContractTest` for what it reads. A
  renamed field or event name on this side fails there rather than in a browser. Both halves of a
  *new optional* field need a case each: one body that sets it and one that omits it, because the
  second is the one that fails.

## The command model, end to end

A control on a page becomes bytes on a serial link through three places, and **a change that misses
one of them fails silently**. In order:

| Step | Where | What it is |
|---|---|---|
| 1 | `frontend/command` | a record in the browser's shape, with a `toMarlin()` of its own |
| 2 | `frontend` | a `@PostMapping` under `/api-printer/{id}` binding that record |
| 3 | `core` | `PrinterState.handle(<Command>)`, reached from an arm in `onCommand` |

It was four places, with an `api::msg` command model and a `toMarlin` switch in `core` between
them. That step is gone: `PrinterControl.send` takes `List<GRq<?>>`, so a command crosses the
boundary as itself.

**Step 3 has no compiler protection**, because `GRq` cannot be sealed (295 implementations). It no
longer *drops* what it does not recognise - see *every operating message crosses the aggregate* -
but a command without a named `handle` still skips whatever decision that handler would have made,
so write the handler.

The two halves are tested either side of the boundary, and **neither module can test the join**:
`PrinterCommandTranslationTest` in `:frontend:web-ui` for what a payload becomes,
`PrinterStateMotionTest` and `PrinterStateStorageTest` in `:backend:core` for the bytes the
aggregate writes. Writing only the first is how the motion commands and then the whole Storage tab
shipped dead.

### One intent is sometimes several commands

`toMarlin()` returns a **`List<GRq<?>>`**, because Marlin has no per-command relative flag: a
relative move is `G91`, the move, then `G90`. Two consequences:

- **`G91` is modal.** Forgetting the trailing `G90` leaves the machine in relative mode, so every
  later absolute move - including a print's - lands somewhere else entirely. The mode switch is
  returned *with* the move for exactly this reason; it is not the caller's to remember.
- **`PrinterReactor.handle` applies the whole list as one task** on the aggregate's thread. Emitting
  the three as separate elements would make them three tasks, so another request's command could be
  scheduled between them and be interpreted in relative mode. One `doOnNext` over the list is what
  makes the batch atomic with respect to everything else that printer is asked to do.

**That atomicity is a reason to return a list in its own right, not only a way to carry a mode
switch.** `MoveAxes` is the modal case; `MoveToBedCorner` is the *safety* case, and nothing in it is
modal - its three moves are all absolute. They are one record because the order is the property that
matters: hop, cross the bed at height, descend. Posted as three `/move` calls they would be three
tasks, and another tab's jog scheduled between the hop and the travel leaves the nozzle crossing the
bed at the check height, which is a bed crash rather than a wrong coordinate. **So when a sequence
of commands is only correct in order, the sequence is one `toMarlin()` and one endpoint** - asking a
browser to issue them in turn is asking it to hold a lock it does not have.

### A reply reaching a browser

**The inbound path has the same shape as the outbound one.** To make a firmware reply reach a
browser:

1. `:gcode` decodes it - already true for everything in `marlin/event/`;
2. `:backend:terminal` propagates the decoded `GRs` as it is - no mapping step any more;
3. `PrinterState.on(<Event>)` - add the named handler, per the rule above.

**Step 3 no longer eats a reply that has no handler**, and that is a recent change paid for twice
over. A position report was decoded correctly all the way through the transport - the log showed
`IN: onNext(PositionRs(axes={X=15.00, ...}))` - and never appeared in a browser. The same thing
then happened to `SdCardOk` and `SdFileList` while the Storage tab was being built, *after* the
command half of the same bug had been fixed. Every layer looked right each time, which is why each
took a live run to find.

**The noise objection to republishing by default was measured, not assumed.** Over a live session
the only replies that reached the inbound `default` at all were `SdCardOk` and `SdFileList`:
`AdvancedOkRs` never gets there (the send window consumes it and republishes `BlockAcknowledged`),
and busy, temperature, firmware and capability all have handlers. Echo and comment lines are what
newly reach the stream, both low-volume, and the client ignores a type it does not know.

**A new reply type reaches the browser under its own class name.** `EventMessage.type` is the
event's simple class name, so a new reply is visible to the UI as a new string - and a reply with
two concrete classes (`BareTemperatureRs` and `OkTemperatureRs` are one reading) is two strings the
TypeScript side has to match as a family. `EventStreamContractTest` pins them. **A family interface
like `SdCardRs` is one handler and many strings**, so the TypeScript side is where that family is
re-stated.

### What the farm can tell a machine to do

Homing, moving, one bed corner, the fan, `M500`, a position request, an endstop read, a hotend PID
autotune and its apply, and the four
temperature commands - the payload records in `frontend/command`, one endpoint each. Three notes
that are easy to get wrong and were verified on the wire:

- **A fan index travels in `P`, not `I`.** Marlin's documentation lists both as "index" and the
  generated command class carries both fields; `P` is what mainline firmware reads as the fan
  number, and it is what `M107` uses, so the pair stays consistent.
- **Fan speed is Marlin's 0..255 PWM scale, not a percentage.** The UI converts, so only one unit
  ever travels.
- **A null axis is not zero.** Null is an axis the move does not mention; zero in relative mode
  means "do not move this axis" and in absolute mode means "go to the origin". A binding that
  defaulted null to zero would turn a single-axis jog into a move of everything.

**`POST /api-printer/{id}/bed-corner` is the contract for one stop of the manual levelling wizard**
(#175): body `{x, y, travelZ, checkZ, xyFeedRate, zFeedRate}`, every field optional and every one a
`BigDecimal`, answering through `Outcomes` like every command endpoint.
`MoveToBedCorner.toMarlin()` returns **three** absolute `G1`s - hop to `travelZ`, cross to `(x, y)` at that height, descend to `checkZ` - measured on the wire as
`N11 G1 Z5 F600*7`, `N12 G1 X30 Y30 F3000*127`, `N13 G1 Z0.2 F600*28` against MarlinSim. There is
**no new aggregate arm and no new event**: every element is a `LinearMoveG1`, so step 3 of the table
above is satisfied by the existing `handle(LinearMoveG1)`, and the only replies are `AdvancedOkRs`
and a `PositionRs` the browser asks for. Marlin's own `LEVEL_BED_CORNERS` is an LCD-menu feature
with no G-code entry point, which is why the host orchestrates the sequence at all. **The corner
coordinates are not validated against `MachineSpec.bedVolume`** - the only gate is the template's
`th:if`, so this is the sharpest instance of the known debt *a move is not validated against the
machine*.

**`POST /api-printer/{id}/pid/autotune` and `POST /api-printer/{id}/pid/apply` are the contract for
hotend PID autotune** (#178): bodies `{heater, target, cycles}` and `{kp, ki, kd}`, both answering
answering through `Outcomes` (each refusal below a 409 or 400), `OPERATOR` like every other `POST`
here. `StartPidAutotune.toMarlin()` is **one**
`PIDAutotune` (`M303 E0 C3 S200`, measured on the wire as `N24 M303 E0 C3 S200*81`) and
`ApplyPidConstants.toMarlin()` is **two in one list** - `SetHotendPID(0, kp, ki, kd)` then
`SaveSettings()`, `M301 E0 P33.28 I10.95 D25.29` then `M500`. Five things about it are contracts:

- **It is two requests for one operation, and that is the feature.** A completed autotune *stores
  nothing* - `M503`'s `echo:  M301 P22.20 I1.08 D114.00` was byte-identical before and after a
  finished `M303 E0 C3 S200` - so an operator reviews the constants and applies them explicitly.
  **Marlin's `U1` auto-apply flag must never be set**: it was measured to store, and the review is
  what stands between a bad thermal loop and a runaway heater. No field on `StartPidAutotune` can
  produce the word, `handle(PIDAutotune)` refuses one that carries it, and
  `PrinterCommandTranslationTest` asserts no `M303` carries a `U` across every shape of request.
- **Hotend only, permanently.** `M303 E-1` (bed), `E-2` (chamber) and `E5` all answer
  `PID Autotune failed! Bad heater id`, announced *once* as prose with no `//action:` line at all,
  and `M304` answers `echo:Unknown command:`. The host refuses a negative or out-of-range index
  itself, reusing `handle(SetHotendTemperature)`'s `extruderCount()` check. The bed is issue #180;
  **do not add a bed path and do not stub one.**
- **There is no cancel, and there must not be an endpoint for one.** `M108` and `M104 S0` were each
  written into a live `C10` run and neither aborted it - both were *queued* and acknowledged within
  5 ms of the run's own `ok`, 66 s and 81 s later. `/emergency-stop` is the only way out and it
  halts the machine. The host therefore refuses a *second* run while one is in flight, since it
  would start minutes later unasked, and refuses one on a machine `busyWith()` says is printing
  (from its card or, since #227, from this host), busy or not yet acknowledging.
- **Nothing gates it on a capability**, because there is none: no `Cap:` line in the simulator's
  38-line roster mentions PID under any spelling. Asking and reading the refusal is the only test.
- **The apply's `M500` is refused with its `M301`.** The pair travels as one list and each element
  still crosses `onCommand` separately, so a refused write would otherwise leave a bare `M500`
  storing whatever happens to be live. `PrinterState` carries the refusal **exactly one command
  forward** - a plain confined field, read and cleared per command, and the list is one task on the
  aggregate's thread so the `M500` behind a refused `M301` is the next command there can be. Any
  other command clears the carry unused, so an independent `/store-settings` is never swallowed.

The five reply types reach the browser as `PidTuneStarted`, `PidTuneCycle`, `PidTuneResult`,
`PidTuneFinished` and `PidTuneFailed`, one family arm (`on(PidTuneRs<?>)`) and five strings the
TypeScript side re-states; `EventStreamContractTest` pins them. **Every member is republished** - a
run says nothing for its first 40 s and then reports for another 19, so a swallowed reply is a blank
panel for a minute. Verified live against MarlinSim on 2026-12-01: `PidTuneStarted` and three
`PidTuneCycle` reached an open SSE stream with the glued `max: 209.37` and its `cycle 1/of 3` tail
intact, the four refusals fired with nothing on the wire, and **the simulator closed the socket
after ` Classic PID` and before the ` Kp:` line on 2 of 2 runs** - which narrows the probe's open
"why did the firmware go silent" item and is why `PidTuneResult`/`PidTuneFinished` and the apply
behind them are proved by `PidAutotuneIntegrationTest` against `MockPrinter` rather than by that
session.

**`POST /api-printer/{id}/endstops/read` is the contract for `M119`**, and it is the plainest read
on this surface: no body, no capability gate, no refusal branch of its own (only the shared no-link
409), `OPERATOR` like every
other `POST` here. Its answer is **one event and no return value** - one `EndstopReport`, carrying
every endstop's state, on `/stream` (#35; a previous pass shipped it as a header event plus one
state event per endstop and that was reopened) - and the report is in the aggregate's snapshot, so a
panel opened after somebody else pressed Read is handed it rather than an empty table. The browser
type is `EndstopReport` (`{"states":[{"name","triggered"}, ...]}`), pinned by
`EventStreamContractTest` and declared in `frontend/src/api/types.ts`; **nothing may key on a fixed
set of endstop names** - which ones a machine reports, how many, and in what order is
`Endstops::report_states`' business, measured as three (`x_min`, `y_min`, `z_min`) on MarlinSim and
different on a delta, an IDEX or a machine with a filament sensor. There is no view for it yet,
deliberately: the command, the endpoint, the aggregate wiring and the two contract surfaces came
first so the event is nameable from the browser before
anyone builds a Diagnostics tab.

### IMPORTANT - one endpoint accepts G-code text, and the old prohibition is now one sentence wide

**This paragraph used to say "there is deliberately no endpoint that accepts G-code text, and there
must not be".** Issue #135 reverses that for exactly one route - the Terminal tab's typed line,
carried by `PrinterControl.sendRaw(UUID, String)` in `api` - and the reasoning the prohibition
rested on is unchanged: such a line hands an operator arbitrary control of a heater past every check
the typed endpoints exist to make. What changed is that a farm with no console cannot be diagnosed
at all, and the alternative to one audited route is somebody attaching `netcat` to the printer's
port, which has no checks whatsoever.

So the rule is now narrower rather than gone, and the three parts of it are the contract:

- **Everything with a shape keeps its own endpoint and its own payload record.** A new control that
  *can* be a `frontend/command` record must be one; `sendRaw` is not a shortcut past step 1 of
  *The command model, end to end*, and a second feature routed through it instead of adding a
  record is this rule being broken in the other direction.
- **The surface owes a role gate and a refusal.** An arbitrary line is at least `OPERATOR`, and
  `MALFORMED` exists so a line that must never reach a wire (a `;`, a newline, an `M110`, anything
  outside printable ASCII) is a 400 decided before anything is claimed - the same
  "refuse before you claim" rule `SdUploader.whyUnwritable` holds, and the same character set
  `:gcode`'s `bareString` already enforces.
- **What went out is observable.** `PrinterControl.traffic(UUID)` reports the *framed* block, so the
  route cannot send something the console does not show. It is a second long-lived SSE stream per
  machine, so it owes what every one of them owes: an end-of-stream wired into `FarmShutdown` the
  day it is added (see *Shutdown - the farm lets go before the web layer waits for it*), a sink fed
  through `Outbox` if more than one thread emits to it, and an answer to what it costs at forty
  machines rather than one.

Note that this was always a rule about the *HTTP surface* - inside the application G-code is exactly
what travels, and that is rule 7 of `doc/sub_boundaries.txt`.

## Persistence

- **Liquibase owns the schema. Hibernate does not.** There is no `ddl-auto` anywhere and there must
  not be. A new column is a changeset.
- **One fragment per module, assembled by `:app`.** `app/src/main/resources/db/changelog/db.changelog-master.xml`
  includes `printers.xml` from `printer-management` and `gcode-files.xml` from `files`; each module
  points its own tests at its own fragment. A module owns its tables, which is the same rule as
  everything else here - the single application-wide changelog that preceded this would have given
  the files module's schema to the roster.
- **A fragment carries a `logicalFilePath`, and moving a changeset never changes it.** Liquibase
  identifies a changeset by (id, author, **filename**), so renaming the file it lives in makes every
  existing database believe it has not run. `printers.xml` therefore declares
  `logicalFilePath="db/changelog/db.changelog-master.xml"` - the path is a historical fact now, not
  a location. Verified by migrating a populated database rather than reasoning about it.
- **H2 file-backed is the development store** (`./data/printersdb`). Nothing may depend on an
  H2-specific feature, because it is not the production store.
- An entity is internal to its module. A controller returns a record mapped from it.
- **A write that does not move an aggregate must not carry the columns that say where it is.**
  Hibernate's default `UPDATE` writes *every* column from the snapshot the transaction loaded, so a
  method whose whole job is to annotate a row - `JobEntity.blocked` (why a queued job has no
  machine), `JobEntity.progressed` (how far a running one has got) - also wrote back the `state` and
  `machine_id` it had read, silently undoing a transition another transaction had committed in
  between. There was no `@Version` then, so nothing refused it. **`@DynamicUpdate` on the entity is
  what makes "this decides nothing about the state" true in SQL**, and it is load-bearing rather
  than tuning. Measured as issue #97: with `FarmScheduler`'s pass hopped onto its own thread,
  `PrintJobIntegrationTest` failed **three runs out of three**, a different test each time, always
  `POST /api-jobs/{id}/start` answering `{"state":"QUEUED","attempted":"RUNNING"}` - the log has
  `QUEUED -> ASSIGNED` at `52.012` and the pass's `is waiting: it is pinned to … which is OFFLINE`
  at `52.016`, four milliseconds behind it, with no `giving job … to …` anywhere. **The reason it
  took a reproduction to find is that the culprit is not a transition**: `blocked` never calls
  `moveTo`, so reading the state machine clears it of suspicion, and the write is still a row write.
  Ask of any new annotate-the-row method: *which columns does this actually send?*
- **An entity documented as insert-once-and-done can still gain exactly one mutable column, and
  that is what moves the answer rather than what invalidates it.** `GcodeFileEntity` carried
  neither `@DynamicUpdate` nor `@Version` because nothing on it was ever written after the insert
  (#100). Issue #148's follow-on gave it `short_name` - the DOS-8.3 card name a machine without
  `Cap:LFN_WRITE` gets, lazily generated and then persisted so a future change to the generator
  cannot move a name already on a card - and that one write is why the entity now carries
  `@DynamicUpdate`: without it, `rememberShortName`'s write would be a full-row `UPDATE` restating
  every other column, which costs nothing *incorrect* here (nothing else concurrently writes this
  row) but states the wrong thing in SQL about what the write decides. Still no `@Version`: two
  machines racing to generate the same file's short name both compute the same deterministic value,
  so the second write is a no-op rather than a conflict - the same reasoning `PrinterEntity` applies
  to skip a version it has no use for. See *A name longer than DOS 8.3…* under *Large content never
  touches the heap* for the full design and why determinism alone was not enough to skip persisting.
- **IMPORTANT - a listener that will move an aggregate again must not be run inside the transaction
  that established its own precondition.** This is the contract `JobFeeder` now holds and callers
  depend on: a feed is started from
  `@TransactionalEventListener(phase = AFTER_COMMIT, fallbackExecution = true)`, never from a plain
  `@EventListener`. Started inline, the feed's *own outcome* is a second transaction racing the
  commit of the transition that started it - and on a short file it wins. Issue #93, measured: a
  twelve-block file against a mock printer ran out five milliseconds after `ASSIGNED -> RUNNING`
  and before it committed, so `FeedOutcomes`' transaction read the row as `ASSIGNED` and logged
  `refused to move job e0417935… from ASSIGNED to COMPLETED` - every block on the wire, job
  `RUNNING` for ever, because a feed outcome is at-most-once and nothing retries. 4 of 10 runs of
  `PrintJobIntegrationTest` under load, 0 of 10 idle (`fallbackExecution`'s job is the same one
  named under *nothing blocking runs on an event loop* above). **`AFTER_COMMIT` costs no
  responsiveness**: it runs synchronously, on the publishing thread, inside the
  `TransactionTemplate` the service call is still in - so a start against a disconnected machine is
  still answered inside `jobs.start(...)`.
  **The converse half is equally a rule: a listener that only *annotates* the row the transition is
  writing stays inline.** `JobFeeder.onJobStopped` does, because `stop(...)` publishes the one exact
  checkpoint a resume reads and `JobServiceImpl.onProgress` must share that persistence context
  rather than race it (#62); after the commit it becomes a second transaction an
  `OptimisticLockingFailureException` may legitimately drop. **Ask of each branch of a listener
  which of the two it is**, and split the listener if the answer differs - the three branches of
  `JobFeeder`'s were already mutually exclusive on `(from, to)`, so splitting was free.
  `JobFeedStartTest` pins the invariant without racing anything: a stand-in with the same
  annotation reads the job back through `PROPAGATION_REQUIRES_NEW` and must find `RUNNING`; against
  a plain `@EventListener` it records `ASSIGNED`.
- **An asynchronous listener turns its publisher's caller into a concurrent writer.** Moving
  `FarmScheduler.onJobStateChanged` off the publishing thread was correct and is what exposed the
  above: a pass that used to run inside the `queue()` transaction now runs beside the operator's
  next request. **A hop is also a concurrency change, not only a thread-safety one** - when one is
  added, name what the hopped work writes and who else can be writing it.
- **Two transitions racing each other are refused, not silently merged, and the loser is told where
  the job went.** `canMoveTo` is checked against a read, so two transactions could both read
  `QUEUED` and both commit `ASSIGNED`; `JobEntity` carries a `@Version` now (issue #100,
  `jobs.xml` changeset 4) and the later commit is refused. **The contract callers depend on is that
  it comes back as `JobOutcome.Refused` with the state the job actually reached and what was
  attempted** - a 409 through `Outcomes`, the same body an illegal transition answers with, so
  there is one failure shape for *"the job was not in the state you thought"* and an
  `OptimisticLockingFailureException` never reaches a REST caller as a 500. **It is deliberately
  not retried**: the caller asked to move a job that was somewhere else, and doing it anyway from
  wherever it has since got to decides on their behalf something they can see for themselves.
- **The version covers the transition columns and nothing else, and that half is load-bearing.**
  `blocked_reason` and the six checkpoint columns are `@OptimisticLock(excluded = true)`. Without
  that, `@Version` makes the two annotate-the-row writers competitors for the version *in the
  other direction*: a scheduler pass writing why a job is waiting bumps the version, and the
  operator's `assign` - which read the same row a moment earlier - is refused by a write that
  decided nothing. Measured before the exclusion: `PrintJobIntegrationTest` failed intermittently
  (two of twelve on one run, three across a full `build`, none on the next) with
  `POST /api-jobs/{id}/start` answering 409 because the `assign` in front of it had quietly lost to
  `job … is waiting: it is pinned to …, which is OFFLINE`. **The exclusion is one-way** - such a
  write does not *increment* the version but is still *checked* against it - so an overtaken reason
  or reading is still dropped rather than landing on a job that has moved. Say of any new column:
  *does writing this decide where the aggregate is?* If not, exclude it.
- **The refusal has to be decided outside the transaction, which is why `JobServiceImpl`'s write
  paths carry a `TransactionTemplate` rather than `@Transactional`.** The version is checked at
  flush and a flush is on commit - after an annotated method has already returned - so a `catch`
  inside the method that failed never sees it. An entity with a `@Version` therefore changes where
  its service's transaction boundary has to be stated, not just what the database does.
- **`@Version` needs a value type to refuse into, and a module without one should not have it.**
  `PrinterEntity` got `@DynamicUpdate` and deliberately no version. Issue #81 moved
  `MachineManagementService.update` to `Optional<Descriptor>`, so "that machine is not there" now
  has a value and a 404 - but **an `Optional` is an absence, not a refusal**: it carries no state
  and no sentence, so an overtaken edit would have nothing to come back as except the same empty
  value, which would read as "deleted" when it means "somebody else got there first". A version
  here still wants a `Refused`-shaped value of the roster's own first, the way `JobOutcome` has
  one. A refusal value first, a version second.

## Testing

- **`WebTestClient`** for controllers, bound to the application context or to a single controller.
  Assert status and body; for a stream, use `.returnResult(T.class).getResponseBody()` and then
  `StepVerifier`.
- **`StepVerifier`** for anything with demand or timing in it, exactly as `:backend:terminal` does.
  A test that collects a `Flux` into a list proves the values and nothing about the stream.
- **`ApplicationModules.verify()`** as a plain unit test, once module boundaries are declared. It is
  fast and it is the only thing that keeps them true.
- **`@ApplicationModuleTest`** in preference to `@SpringBootTest` - it boots one module and stubs the
  rest, so a failure names the module that broke.
- **Repository tests run against the real Liquibase schema**, never a Hibernate-generated one - the
  two disagreeing is the failure worth catching, and `PrinterProfilePersistenceTest` caught one
  (a column named `value`, which is a reserved word; Hibernate emitted it and the database rejected
  the query). **`@DataJpaTest` does not exist on this classpath**: Spring Boot 4 moved the slice
  annotations out of `spring-boot-test-autoconfigure`. `@SpringBootTest` with `@Transactional` gives
  the same round-trip-and-roll-back at the cost of booting the module.
- **A context-load test is not a test of behaviour.** `MachineManagementApplicationTests` adds a
  printer and connects it and asserts nothing; treat that as a placeholder rather than coverage.
- Run a module's tests with `:backend:api:test`, `:backend:printer-management:test`, `:app:test`. The
  Gradle summary line only prints on failure, so count them out of the XML under
  `<module>/build/test-results/test/`.

## Patterns that work here

### Prefer a record and an exhaustive switch to reflection

Java 25 has sealed interfaces and pattern-matching `switch`. A dispatch written that way is checked
by the compiler, reads as a table, and fails the build when a case is added - all three of which the
reflective invoker in `PrinterReactor` gives up.

### Keep the aggregate out of the web module

State that survives a request belongs below the controller, not beside it. The test for whether a
class is in the right module is whether `:backend:printer-management` could use it without depending on
WebFlux.

### Match the delivery to what the state is

Three mechanisms, and picking the wrong one has already cost a debugging session each:

- **A replica of current state** wants a plain `@EventListener` and a re-announcement at startup.
  It is derived, it is rebuilt every boot, and nothing about it must survive the process.
  `PrinterDirectory` is the example.
  **IMPORTANT - such a replica needs a tombstone, and "the map takes the latest arrival" is wrong
  for a key that has been deleted.** This is the contract `PrinterDirectory` now holds:
  `onDeleted` records the id in a `ConcurrentHashMap`-backed set and `onRegistered` refuses an id
  in it, so `find(id)` stays empty however far behind the announcement that says otherwise is.
  Issue #93, measured over five milliseconds on one machine: the roster re-publishes
  `MRegisteredEvent` about seven times per connect, each from a `@Transactional` listener queued on
  that machine's own `p3d-listener-<uuid>` thread, so one landed *after* the `MDeletedEvent` that
  followed it in real time. It put the entry back, `PrinterReactorManager` found no runtime for a
  machine the roster still called `IDLE` and dialled a second one - which nothing would ever
  release, so it held a socket, a send window, a replay sink and two threads and went on redialling
  the closed port for 45 seconds *into the test classes that followed*, with
  `ObjectOptimisticLockingFailureException` from the same backlog writing to a row that was gone.
  Four things to carry over to the next replica:
  - **The tombstone never expires**, because the straggler is bounded by that machine's listener
    queue and not by a clock. One `UUID` per machine ever deleted in the process is nothing at
    forty machines.
  - **A deleted id can never legitimately return** - `MachineManagementImpl` generates a fresh
    `UUID` for every `add`, and an edit re-announces a machine that was never deleted - which is
    why refusing by id is not over-strict. Pin that with a test: a registered, edited, never-deleted
    machine is still found and still updated.
  - **Do not order the two events by their timestamps instead.** Both carry a `LocalDateTime`, but
    they are taken on different threads at millisecond resolution and the measured pair is 5 ms
    apart.
  - **Check-then-act is the bug, not the symptom.** `contains`-then-`put` on two concurrent
    collections has a gap a delete can land in; the tombstone is written *before* the entry is
    removed, and the check happens inside `known.compute(...)` so it and the write are one step
    under that key's lock. Both of the replica's listeners are `@Order(HIGHEST_PRECEDENCE)` - the
    delete side too, and that half is load-bearing rather than symmetry: the two delete listeners
    run on one thread but a stale announcement arrives on another, so with the manager's `onDeleted`
    first there is a window in which the runtime is released and the entry is not yet gone. Default
    listener order is `LOWEST_PRECEDENCE` for both, i.e. bean-definition order and not a contract.
- **IMPORTANT - an event that restates current fact for a replica must not also be the carrier for
  an operator's command to a live object.** This is the same mistake as the tombstone above, seen
  from the other side, and it was the third instance of it on one branch: *a stale announcement
  applied unconditionally*. An **announcement** is idempotent, repeated, and built from whatever
  the publisher had at the time; a **command** is singular, ordered, and meaningful exactly once.
  When one event type does both jobs, a repeat of the announcement half silently undoes the command
  half. **The fix is two events, and nothing else is one**:
  - **not timestamps** - the straggler is *built* when its listener runs, so its timestamp is newer
    than the edit's while its content is older (`.457053` against `.455540`, measured);
  - **not "ignore an announcement that changes nothing"** - the clobbering announcement does change
    something, it changes it back;
  - **not `@TransactionalEventListener` on the command** - that reorders the command against its own
    commit, not against a straggler already behind it.

  Measured as issue #93: `MRegisteredEvent` carried both "here is a machine as the roster has it"
  (seven announcements per connect, from that machine's own `p3d-listener-<uuid>` thread) and
  "a person declared this spec", and `PrinterReactorManager` applied every one to a running
  aggregate. `[oundedElastic-2]` applied a `PUT`'s `extruderCount=2` at `17:13:07.455540` and
  `[32-580ccedeae22]` put `extruderCount=null` back at `17:13:07.457053`; the next command was
  refused with `This machine has only 1 extruders` and **nothing reached the wire at all**.
  `PrinterManagementIntegrationTest.clearingTheDeclarationFallsBackToTheFirmware` failed **4 runs
  in 6** isolated and unloaded. **A command is sent once and never retried, so one stale read is
  permanent, not late** - one refused command is the whole of the operator's experience.
  `MSpecDeclaredEvent` is now the command half, published only by `MachineManagementImpl.update`
  and heard only by `PrinterReactorManager.onSpecDeclared`; `MRegisteredEvent` is unchanged and
  still rebuilds the replica.
  **Before splitting, check the announcement is not the only way some reader learns the fact.** It
  was safe here only because `CoreConfiguration.aggregates` seeds a *fresh* aggregate from
  `PrinterDirectory`'s entry, which still takes `spec` from `MRegisteredEvent` - so the command
  event only ever has to reach an **already running** object.
  `PrinterReactorManagerTest.aMachineDeclaredBeforeItWasRunningIsSeededWithThatSpec` pins that
  startup half against the production seeding lambda itself, so nobody can simplify it away.
- **A fact that must not be lost** - a job that was running when the printer went offline - wants
  Modulith's event publication registry: at-least-once delivery across a transaction boundary, with
  persistence and replay. **Turning it on needs a Liquibase changeset for its `EVENT_PUBLICATION`
  table.** It switches itself on the moment a `@TransactionalEventListener` exists alongside
  `spring-modulith-starter-jpa`, and without the table every publishing transaction dies on commit
  with `Table "EVENT_PUBLICATION" not found`. That is not a theory; it is how the replica's first
  version failed.
- **A live UI stream** wants `Sinks`, and nothing durable at all.

### Configuration belongs to `:app`

A library module that carries its own `application.properties` with a datasource URL in it will
fight the assembly that imports it: Spring Boot reads one `application.properties` from the
classpath root, so two jars shipping one is a coin toss. `:backend:printer-management` shipped a
datasource URL duplicating `:app`'s for a long time; both it and `core`'s empty one are gone with
the merge, and `:app` is the only module that configures anything.

**One Gradle module means one test classpath and therefore one test `application.properties`.**
Four of them merged into `backend/core/src/test/resources/application.properties`, pointing at one
in-memory database built from `db/changelog/core-test.xml` - the same set of fragments `:app`
assembles. A test now runs against the schema the application actually has rather than its own
module's slice of it, which is strictly better: a constraint between two of those tables would
have been invisible before.

### Documentation duty

Agents wrote this layer's comments and over-wrote them - 47% of `:backend:core`'s main lines before
issue #86. Four rules:

- **The class block is where a thread/lifecycle contract and a measured fact live** - which thread
  mutates `PrinterReactor.attempts`, why `stop()` disposes a scheduler by scheduling the disposal onto
  it, the 26,640-of-40,000 refusal rate behind `Outbox`. A class block over ~25 lines needs a reason;
  over ~40 it is almost certainly still prose that should be three lines.
- **A `handle(<Command>)`/`on(<Event>)` method named after its message carries no javadoc of its
  own** - the name is the contract; the *why* belongs in the class block once, not under every arm
  that delegates to `passThrough` or `republish`.
- **`@param`/`@return` earn their line only when they add a unit, a nullability or a bound** the
  signature does not already say.
- **A one-line `//` is for one tricky statement, not a paragraph.**

Losing a measured fact while compressing - a byte count, a firmware transcript, a "why not X" - is a
regression, not a cleanup: move it into the class block before deleting the paragraph that carried it.

## Review checklist

- [ ] no blocking call on an event loop - every JPA/JDBC touch from a reactive path has
      `subscribeOn(boundedElastic())` or an equivalent boundary
- [ ] no `block()`, `Thread.sleep`, or synchronous I/O in a controller or a pipeline
- [ ] module boundaries declared with `@ApplicationModule` and verified by a test, for any module
      the change touches
- [ ] **every command the change adds has a `PrinterState.handle(<Command>)`, and every event a
      `PrinterState.on(<Event>)`** - both directions cross the aggregate, and a handler is where
      the domain rule lands
- [ ] **the bytes are asserted, not the routing.** A new command needs a test in `:backend:core`
      saying what the aggregate wrote; a new reply needs one saying it reached a subscriber.
      Translation passing in `:frontend:web-ui` proves nothing about either, and no test can span
      the two modules
- [ ] no new dispatch mechanism; an existing one reduced if the change touched it
- [ ] no entity outside its own module; controllers return records
- [ ] schema changes are Liquibase changesets, never `ddl-auto`
- [ ] every resource a change creates has an owner that releases it - reactors, sinks, sockets,
      subscriptions
- [ ] events are past-tense facts carrying an id and a timestamp
- [ ] connection state comes from the lifecycle enum, and nothing keeps a second copy of it
- [ ] a stream is asserted with `StepVerifier`, not collected into a list
- [ ] `:backend:core` still has no WebFlux, JPA or Reactor import

## Known debt in this layer

Live examples of what this skill rules out, so nobody copies them as precedent. Each is verified in
the source, not suspected.

- **`release(UUID)` does not say goodbye, so deleting a connected printer leaves it auto-reporting
  into a closed socket.** The single-printer path (reached from `MDeletedEvent`) has exactly the leak
  `releaseAll()` closed in #127, and it is left deliberately rather than overlooked: its caller is an
  event listener that **must not block**, so it cannot take `releaseAll()`'s bounded wait, and
  firing the goodbye and returning would race `stop()` closing the socket - the race #127 exists to
  remove. It wants its own issue, and the shape is probably for `PrinterReactor` to own "flush, then
  stop" as one asynchronous operation the listener starts and nobody waits on. The cost today is one
  machine per delete, where the shutdown bug was the whole farm per `Ctrl+C`.
- **A client that is not reading its socket while the server is torn down may see the connection
  reset rather than finished, and that is where #87 deliberately stopped.** The gap is the one
  named at the end of *Letting go is not the same as having ended* above - one hop past
  `awaitSubscribersGone`, where a reactor-netty response completed off its own event loop schedules
  its final write/flush asynchronously and can lose the race with teardown. The pair that locates
  the boundary: against `GracefulShutdownIntegrationTest`, a subscriber that *paces its own
  reading* fails with `PrematureCloseException: Connection prematurely closed DURING response` on
  5 of 5 shutdowns, while the identically-paced subscriber against a *deleted printer on a farm
  that is still running* (no shutdown racing it) completes cleanly on 5 of 5 - the second of those
  is frozen as a test. **A normally-consuming subscriber completes cleanly: measured 15 of 15
  shutdowns**, and that is the case the integration test asserts strictly.

  **This is not being chased further, and the reason is the client, not the difficulty.** `EventSource`
  has no completion callback - see `subscribe` in `frontend/web-ui/src/frontend/src/api/client.ts` -
  so a browser answers a cleanly finished stream and a reset one identically: `onerror`, then a
  reconnect attempt at a server that is going away either way. There is no user-visible difference at
  shutdown to buy, so buying it with a witness plumbed from `:backend:core` out to the HTTP response's
  own event loop would be cost with no observable benefit. What a browser is actually owed is that the
  farm stops promptly and holds nothing in flight; that is asserted, and it is what #87 was.

- **The blocking boundary is per-call-site, not behind a service.** Every JPA touch is now
  scheduled onto `boundedElastic` and `BlockingBoundaryTest` records the thread the service was
  called on, so forgetting one fails a test rather than a farm. What is not done is the stronger
  shape the skill prefers once there are several callers: a service that hands back an
  already-scheduled publisher, so a caller cannot forget in the first place. That needs either
  Reactor in `api` or a frontend-local facade, and A4 is about to delete the `ObjectFactory`
  indirection those controllers use, so it is worth doing after rather than before.
  **And `BlockingBoundaryTest` covers less than its own javadoc claims**: it holds one recording
  `MachineManagementService` and no `JobService` or `GcodeFileService`, so `JobController`,
  `GcodeFileController` and `OctoPrintController` are not in it - the first two not at all, and the
  third's two paths asserted inside `OctoPrintControllerTest` instead, where the fakes already are.
  Closing it means one recording `JobService` all three can share, which is a fifteen-method stub
  and worth writing once rather than three times.
- **The module boundaries are declared but not yet tight.** Four modules are verified, and the
  three closed ones depend on nothing but the shared kernel - but `core` is OPEN, so nothing stops
  a type that should belong to one module from being parked in the shared vocabulary instead.
  `@NamedInterface` is not used anywhere yet; the first closed module that needs a partial export
  introduces it.
- **A module that needs a collaborator it does not contain gets it in test scope.** The frontend
  submodel holds controllers; what answers them is in `printer-management`, which it must not depend
  on. That was papered over by a `@ConditionalOnMissingBean` stub in *main* answering every query
  with `null` - so a misconfigured farm read as an empty one. It is deleted; `BootVuejsApplicationTests`
  supplies the bean itself, and its version throws rather than returning empties.
- **Temperatures still do not survive a restart, and should not.** The aggregate is seeded from the
  roster's `MachineProfile` - firmware and capabilities - but a temperature from before the process
  restarted is not state, it is a stale number that would read as current. A machine starts with no
  reading and says so until it reports one.
- **A feed outcome is at-most-once, is heard off the thread that reported it, and carries the
  final `JobProgress` rather than a line count.** `JobFeedCompleted` and `JobFeedFailed` are
  published from a reactor-netty event loop with no
  transaction, so they cannot go through the event registry - see above - and they used to be heard
  by a plain `@EventListener` + `@Transactional` *on that loop*, which ran a `findById`, a `save`
  and a commit there on every print that finished or failed. `FeedOutcomes` (issue #100) is a bean
  of its own that hands the work to `boundedElastic` and then calls `JobService` across a bean
  boundary, because **the transaction has to start on the thread that does the writing and
  `@Transactional` on a listener that hops cannot do that** - it wraps the publishing thread's call,
  which returns the moment the task is queued. Measured live against MarlinSim, same 42-block file,
  same endpoint: `[reactor-tcp-nio-4] JobServiceImpl: RUNNING -> COMPLETED` before,
  `[boundedElastic-6]` after. At-most-once is unchanged, with the window widened by the length of
  the hop: if the process dies between the last block and the listener, the job is left `RUNNING`
  with nothing feeding it, and C5 has to reconcile that at startup as it already does for a job
  whose machine went away mid-print. The `long lines` component was replaced by
  `JobProgress progress` in #102 rather than kept beside it: the two were the same number read from
  the same `AtomicLong`, and `progress` is what `JobService.complete`/`fail` now write in the
  transition's own transaction. It is never null - `JobProgress.none()` where no feed ever ran.
- ~~**`JobServiceImpl.onProgress` still opens a transaction on a reactor-netty thread.**~~
  **Fixed** by issue #102, and the rule it establishes generalises. `JobProgressed` had three
  publishers and the measurement - a listener standing beside `onProgress` in a booted `:app`
  context, recording the thread and whether a transaction was already active - is what separated
  them:

  | caller | thread | ambient transaction | verdict |
  |---|---|---|---|
  | `JobFeeder.reportProgress()`, the `@Scheduled` timer | `scheduling-1` | none; opens one there | fine - a scheduler thread is not an event loop. **8 of 9 publications** |
  | `stop()` reached from `onJobStopped` (pause/cancel/fail from elsewhere) | `boundedElastic-N` | **yes, the transition's own**, which `onProgress` joins | fine, and load-bearing (#62). Must stay as it is |
  | `finished()`, and `stop()` reached from the two watchers | **`reactor-tcp-nio-N`** | **none** - `onProgress` opened one on the event loop | **the defect. 1 of 9, exactly once per feed** |

  Rare - about 1 in 21,600 publications on a six-hour print at the default one-second interval -
  but the cost of blocking JDBC on an event loop is not proportional to its frequency: on a farm
  sharing an event-loop group, one round trip stalls every other printer's reply processing on that
  loop.

  **The rule: when an event's ordering against a transition is load-bearing, carry the value on the
  event the transition is driven by and write both in one transaction - do not publish it
  separately and rely on being earlier.** The end-of-feed reading now rides on
  `JobFeedCompleted`/`JobFeedFailed` and `JobService.complete(id, reading)`/`fail(id, why, reading)`
  writes it beside the terminal `moveTo`. The ordering stops being a timing property and becomes a
  structural one; the two cannot be observed apart because they are one write. The alternatives
  both lose here, and neither is a near miss:
  - **a `boundedElastic` hop of `onProgress`** (#101's shape) defers the write *past* the state it
    must precede. A feed is removed from `feeding` the moment it ends, so the timer never writes
    that job again and whatever is on the row then is what it keeps for ever - which is how a live
    twelve-block job recorded `blocksSent 4` and a three-block one recorded `0` before #62;
  - **`@TransactionalEventListener(AFTER_COMMIT)`** (#103's shape, the bullet above) defers it
    further still. It is correct for the *opposite* requirement - #103 needed the transition
    durable **before** the feed started - and widens exactly the wrong gap here.

  **The trade, stated rather than hidden:** a final reading is now lost **exactly when its
  transaction is rolled back**. A `move` overtaken at flush takes the reading with it, where before
  the two were independent transactions; a merely *refused* one still records it, because the
  entity is managed and Hibernate's dirty check flushes the checkpoint columns even though `apply`
  returns `Refused` without saving - which is correct, since a reading is a fact about what was
  sent rather than part of the move. The window is the few milliseconds
  between a feed ending and `FeedOutcomes`' hopped task running, and losing a transition there is
  already at-most-once by design. Do not try to close it with a second transaction - that is the
  thing #102 removed.

  Pinned by **`JobFeedOutcomeTest`** in `:backend:core`: a job at `RUNNING` with a *stale*
  checkpoint already on the row, then a `JobFeedCompleted`/`JobFeedFailed` carrying the exact one,
  read back from `PROPAGATION_REQUIRES_NEW` inside an `AFTER_COMMIT` listener on the terminal
  `JobStateChanged`. Seen to fail under the mutation that writes the transition first and publishes
  the reading after it - `expected: <12> but was: <4>`, every run, no race - which is what makes it
  evidence. `PrintJobIntegrationTest.theFirstAnswerThatSaysAJobIsOverAlreadySaysWhereItGotTo` is
  the same claim over HTTP.
- **A job is failed when the transport abandons blocks, and the count it is failed on is a lower
  bound.** `BlocksAbandoned` says how many framed blocks the send window was still holding when an
  unanswerable `Resend:` made it renumber the session; `JobFeeder.watchForAbandonedBlocks` turns the
  first one into a `JobFeedFailed` whose reason contains the word *abandoned*, because a job that
  lost blocks cannot be resumed from its checkpoint - a checkpoint records what was *sent*, and what
  went missing is the difference between sent and accepted. What the count does **not** include is a
  block released early by a stray `ok`: that one has already left the window and is gone from the
  tally, which is reachable on the unnumbered acknowledgement dialect
  (`ConnectivityIntegrationTest.aStrayAcknowledgementResynchronisesAnUnnumberedSession` is exactly
  that shape and reaches the resynchronisation holding nothing at all). So the number in the reason
  is the floor of what was lost, never the ceiling, and nothing at this layer can produce the
  ceiling - an `ok` covers acceptance into the planner and what a firmware did with a block after
  that is not something a host is told.
- **A watcher started by a new feed is no longer handed the previous feed's last event** (#85).
  `PrinterReactor.updates()` used to replay its latest message, so `watchForAbandonedBlocks` could
  see an earlier job's `BlocksAbandoned`. It now opens with the snapshot, which carries no event
  about blocks, and `watchTheLink` sees a linked connection state its filter drops. Keep it that
  way: nothing that *happened* - as opposed to something the aggregate *holds* - goes into
  `PrinterState.snapshot()`.
- **A decision taken on `updates()` races a decision taken on the feed's own `Mono`, and on a short
  file the race is even.** Both halves of "did this print finish or break" travel asynchronously and
  on different threads: a `BlocksAbandoned` crosses `gEvent()`'s `publishOn(executor)` and then
  `updates()`'s, both onto that machine's aggregate thread - the shared `Schedulers.single()` when
  this was measured, its own `p3d-printer-<id>` since #54 - while the feed's completion arrives on
  the netty thread through `PublisherQueue`. Measured against `MockPrinter`, which answers instantly:
  the transport announced the abandonment at `T+0`, the aggregate saw it at `T+4ms`, `updates()`
  delivered it at `T+9ms`, and an eighteen-block file ran out at `T+9ms` - so
  `PrintJobIntegrationTest.aJobWhoseBlocksWereAbandonedFailsRatherThanReportingCompleted` passes
  about half the time (4 of 9 runs) against a correct implementation. It is not a problem on a real
  print, where the abandonment lands thousands of blocks before the end. **#54 did not close it**:
  the per-printer thread removed the farm's queueing from the gap and left the race itself exactly
  as measured - it is two paths, not two speeds. The fix is to make the completion path consult the
  fact rather than race it - a count on the aggregate
  beside `blocksInFlight`, read where `JobFeeder.finished` decides - which is one hop rather than
  two, and still not a guarantee. A guarantee needs the transport to answer "did this session
  abandon anything" synchronously.
- **A move is not validated against the machine.** Nothing checks a target against the declared
  bed volume, so an operator can drive the toolhead into a frame. An absolute move could be checked
  against `MachineSpec.bedVolume`; a relative one could not without tracking position, and the
  declared volume is often absent anyway. Left undone rather than half-done.
- **A cancel does not home, park or disable the steppers.** It cools and retracts - see
  *A stopped print's cool-down is the aggregate's* for what exactly it sends. Homing drags the
  nozzle across the part; disabling the steppers drops Z on a machine without a brake. Both need a
  machine profile richer than B4's, and getting either wrong breaks a part or a printer.
- **A pause does not park either**, so the nozzle sits over the part and will ooze onto it. Real
  firmware has `M125`/`M601` for this and both need safe coordinates the farm does not know.
- **Progress is approximate while a job runs and exact once it ends, and the column names say
  neither.** `blocks_sent` and the rest are a checkpoint written about once a second, not a ledger,
  so a *running* job is read to within one interval and anything needing an exact count mid-print
  needs a different mechanism and a reason. **A job that has ended is different and is now a
  contract**: see *every way a feed ends writes down an exact reading* below.
- **Resuming after a *disconnect* is still not implemented, and resuming after a *pause* is.** The
  difference is whether the machine kept its state. A paused printer is connected, hot and
  positioned, so a resume is a seek - skip the blocks it has and carry on. A reconnected one has
  none of that and would need the file's state-setting commands replayed up to the resume point;
  that job fails with its position recorded instead. Do not collapse the two.
- **A resume reads its position from the checkpoint, so the checkpoint has to be exact when a feed
  stops.** It was not, and the cost was a printer extruding over what it had already printed: the
  timer's readings lag by up to a second, so a resume restarted thousands of blocks early. The feed
  takes one exact reading when it stops and the checkpoint is monotone rather than state-gated.
  **A "latest wins" checkpoint is a different thing from a "highest wins" one, and only the second
  is safe to resume from.**
- **Every way a feed ends takes an exact reading, through one method** - `JobFeeder.reading`,
  called by the timer, by `stop` and by `finished`; who *announces* it differs by caller, which is
  #102 above. That is a contract callers may rely on: **a job
  in a terminal state records the blocks it actually sent, not a timer reading**, and on a
  `COMPLETED` job that number is the file's block count exactly - it is literally the number
  `JobFeedCompleted.progress().blocksSent()` carries, since that reading is what gets written.
  It took issue #62 to get there, and the shape of the mistake is the thing to remember: the exact
  reading **existed and was correct** and simply was not on the path a job takes when it ends
  *normally*, because `finished` removed the feed before `stop` could have published one. Pause had
  it; completion did not. Measured live at a 60-second checkpoint interval, a twelve-block file
  finished `COMPLETED` with `blocksSent 0, bytesSent 0/0`, and with `blocksSent 12, bytesSent
  136/136` after. **Nothing read the number, which is why it survived** - a resume reads it and a
  resume only follows a pause - so a field with one reader on one path is a field that is wrong on
  every other path and nobody notices.
- **The exact reading is not published *before* the event that moves the job - it is published
  *on* it** (#102). `JobFeedCompleted` and `JobFeedFailed` are what `jobs` turns into a terminal
  state, so a checkpoint published after one lands on a row an operator has already been shown as
  finished, and one published just before it buys that order with a JDBC transaction on the netty
  thread the feed ended on. Carrying it means `jobs` writes both in one transaction. The two
  remaining publishers of `JobProgressed` are the `@Scheduled` timer and `JobFeeder.onJobStopped`,
  and neither can be on an event loop: `JobStateChanged` is published only from `JobServiceImpl`
  (inside its `TransactionTemplate`, or from a startup/`@ApplicationModuleListener` path), and every
  caller of a `JobService` write verb is already off the loop.
- **`inFlight` on a `COMPLETED` job is routinely non-zero, and that is the field working.** A feed
  ends when the *file* runs out, not when the firmware has caught up, so the last exact reading
  genuinely records a gap - live runs show `blocksSent 12, inFlight 2`. `blocksSent` is blocks this
  host handed to the transport and `blocksAccepted()` is what came back; reading the first as "what
  the machine printed" is the mistake plan item C4 exposed the second to prevent.
- **On the abandoned-blocks path `blocksSent` still means *sent*, and nothing subtracts from it.**
  The window had framed those blocks and written them; it then renumbered the session and dropped
  what it held. `BlocksAbandoned.blocks` is a lower bound on what was lost - a block released early
  by a stray `ok` has already left the window and is gone from the tally - and subtracting a lower
  bound from `blocksSent` would produce a figure that is neither what was sent nor what was
  accepted, which a resume would then seek to. So the number stays honest about sending, the job is
  `FAILED` rather than resumable, and the reason says in words why its checkpoint cannot be resumed
  from. **Nothing at this layer can produce the number of blocks the machine actually ran; do not
  invent one.**
- **A session carries serialised Java objects**, so changing a class that ends up in one - the
  security context, a principal - can make existing sessions undeserialisable on the next deploy.
  The failure mode is everybody signed out at once, which is survivable, but it is a reason not to
  put application types into a session.
- **Nothing rate-limits the login**, so the sign-in form is open to guessing at network speed.
  BCrypt makes that slow, not impossible.
- **No password policy, and the generated initial password is never required to be changed.**
- **HTTPS is not enforced**, so the session cookie is not `Secure`. Deliberate on a workshop LAN and
  wrong anywhere else.
- **Users are managed over the API only** - there is no page, so creating an operator means a
  `curl`.
- **The whole actuator is ADMIN-only**, so there is no anonymous liveness probe. A deployment that
  needs one needs a deliberate exception rather than opening the lot.
- **An event published while a farm subscriber is mid-snapshot is dropped.** `updates()` is the
  snapshot `concatWith` the live sink, so the sink is not subscribed until the snapshot completes -
  and the snapshot is now asynchronous, one `Mono` per machine. The window is milliseconds and the
  sink is lossy by design, so nothing is *wrong*; but a dashboard can miss a state change that
  lands exactly as it attaches, and the fix (subscribe the sink first, then prepend the snapshot)
  wants its own change rather than being smuggled into D2.
- **First fit does not prefer the least capable machine that fits.** A job with no requirements
  takes the first eligible printer in roster order, so it can occupy the one big machine a
  restricted job was waiting for. Observed live. Fixing it means ranking candidates, which is a
  cost model and which D1 explicitly rules out - so it wants arguing for before it is built.
- **A module that only reads has no obvious place to be tested end to end.** `FarmScheduler` is
  unit-tested against three stubs and verified by hand against two stand-in printers; there is no
  `:app` test that drives a whole farm, because standing two printers up in one needs the probe
  machinery rather than a context.
- **`JobStateChanged` has no durable listener, so the registry records nothing for it.** The
  registry is wired, its table is there, and it is proven by the queue's own `MDeletedEvent`
  listener - but a job's own events are at-most-once until something listens with
  `@ApplicationModuleListener`. C3 will be the first.
- ~~**A job holds a file id with no foreign key, by design, and nothing stops the file being
  deleted.**~~ **Fixed** by #240 - the store refuses; see *A delete is atomic against an upload of
  the same bytes, and refused while a live job holds the file*. Still no foreign key, still by
  design: a finished job's record must outlive its file. **What still holds nothing**: an SD-card
  transfer or a download streaming the bytes. A delete during one removes the blob under an open read
  - on Linux the read finishes from the unlinked inode, on Windows `deleteIfExists` fails, the WARN
  says so and the blob stays unreferenced (the sweep below would collect it).
- **A blob whose row is lost is never collected.** Deleting a file removes both, but a crash
  between writing the bytes and committing the row leaves bytes nothing refers to. That order is
  deliberate - the other one leaves a row pointing at content that is not there, which is a file
  that lists fine and fails when a print starts - so the debt is the sweep, not the ordering.
- ~~**An upload has no size limit, and since #181 it costs temp space as well as blob space.**~~
  **Fixed** by #239 - see *every stored file is capped by `p3d.files.max-bytes`*. What is left: the
  limit is per file, not per farm, so many uploads under it can still fill a disk (a quota is a
  different feature); and a body cut off mid-stream is answered 413 while the client may still be
  sending, so a client that does not read the response before it finishes writing can see a reset
  instead - the same trade every server that refuses a large body makes.
- **A binary SD-card transfer cannot carry a file larger than the heap, so it refuses one instead.**
  `MbpTransfer` in `:gcode` holds the whole file by construction - it does no I/O, which is what
  keeps `:gcode` portable - so `SdUploader` collects a `byte[]` and caps it at
  `p3d.sd.binary-max-bytes` (64 MiB). A 200 MiB sliced part is therefore a 409 naming the limit, and
  the operator's only route is the ASCII path, which streams and takes it. The real fix is a
  block-at-a-time entry point in `:gcode` - named as future work in `MbpTransfer`'s own javadoc -
  after which the ceiling and the collector both go away rather than being raised. Deliberately out
  of scope for #122: raising the number would make the failure mode an out-of-memory error on a
  farm instead of a refusal on one request, which is the worse of the two.
- **A binary transfer that is refused is refused by the server, and the UI's checkbox is advice.**
  `hasBinaryFileTransfer()` is read from the machine's own `Cap:BINARY_FILE_TRANSFER`, so a machine
  nothing has ever asked `M115` reads as incapable and a binary request to it is a 409 rather than a
  silent ASCII run. That is correct - reporting success for a mode nobody asked for would hide a
  client bug - but it means a page that renders its controls before the handshake lands can offer a
  checkbox the next request refuses. The snapshot `updates()` opens with carries the profile, so a
  page that waits for it is right; one that does not sees a refusal it could have predicted.
- **An over-long card name is prevented, not detected, and nothing reads the firmware's own
  refusal.** `LongFileNameProbe` against MarlinSim (bugfix-2.1.x, compiled Nov 18 2026), 2026-11-21:
  with `Cap:LFN_WRITE:0`, `M28 ninechars.gco` answers `open failed, File: ninechars.gco.` *and* `ok`
  - nothing written, and the next content line runs live on the machine instead. Eight base
  characters opens; nine does not, and neither does a space at seven. So `SdUploader` substitutes a
  DOS-8.3 name itself (`MachineProfile.hasLongFilenameWrite()` is the gate, `Cap:LFN_WRITE` and not
  `Cap:LONG_FILENAME`). There is still **no decoder for `open failed, File:…`** in `:gcode`, so if
  the substitution ever produced a name a firmware refused anyway - a fingerprint collision, a
  stricter build - the transfer would report `DONE` with an empty file on the card. Named as
  follow-on in `doc/specs/INTEGRATION_TESTS_spec.md`.
- **The slicer metadata windows are bounded to 64 KiB at each end of a file.** A slicer that writes
  its summary somewhere in the middle of a large file is not read. That is the price of not
  tokenizing two hundred megabytes of motion commands to find four numbers, and it is the right
  trade until a real file turns up that needs otherwise.
- **Only the extruder count has both a declared and a discovered source.** Bed volume and nozzle
  diameters are declared-only, not because that is right but because B2 asked `M115` and nothing
  asks `M503`, which is where Marlin reports axis limits and the configured nozzle. When something
  does, they become overrides resolved the way the extruder count is and no type changes shape.
- **Nothing validates a spec against reality.** A farm can declare four nozzles on a machine whose
  firmware reports one extruder, and nothing says so - not the form, not the API, not the page that
  shows both halves side by side. That is deliberate for now, because the override exists precisely
  for machines whose firmware is wrong, but a warning where the two disagree would be worth having
  before D1 starts matching jobs against it.
- **Giving up on a machine is silent except on that machine's own event stream.** When the attempts
  run out the lifecycle goes to `OFFLINE` with the reason and the roster persists it, but nothing
  pushes that to a user who is not watching that printer's SSE channel. The farm-wide stream of plan
  item D2 is where it belongs; a notification surface is not in this plan at all.
- **`BUSY` can outlast the machine's busy phase by one reply.** It is left when a reply arrives and
  the busy notices have been quiet for the timeout, so a machine that finishes work and then says
  nothing stays `BUSY` until it speaks again. Survivable because `M155 S1` makes it speak every
  second, and it is the price of keeping a scheduler out of the aggregate.
- ~~**`IDLE` proves a reply arrived, not that this session can send.**~~ **Fixed.**
  `ONLINE -> IDLE` waits for a `BlockAcknowledged` now - see *One enum is the connection state*
  above. The entry is kept because the shape of the mistake is worth remembering: the lifecycle
  moved on *inbound traffic*, and auto-report traffic left running by a previous session satisfies
  that, so a machine whose outbound half was dead read as healthy. A health signal has to be
  something the failure cannot produce.
- **A reconnected session used to be unable to send anything, and that is fixed in the transport.**
  A new session started its window at `N1` while the firmware, still powered and never reset,
  remembered its last line, so every block was rejected and the outbound half was dead for good -
  **only the first session after a printer powered on had ever worked.** `:backend:terminal` now
  opens each session with `M110 N0` and resynchronises a `Resend:` it cannot answer; see
  `reactive-transport-dev`. Nothing in this layer sends `M110`: the line counter belongs to the
  transport, and a caller that sends one as text desynchronises the window without moving it.
- **Kotlin is one file in this layer** (`core/msg/ManagementEvents.kt`), which is enough to pay for
  the Kotlin plugin on `:backend:core` but not enough to settle a language convention. Decide per
  module, and use the `kotlin-tooling-java-to-kotlin` skill when converting.
- ~~**`backend/printer-management` ships a datasource URL from a library module.**~~ **Gone** with
  the merge - `:app` is the only module that configures anything now. The trap it taught is worth
  keeping: a test-scope `application.properties` **replaces** the main one rather than merging, so
  a test that only wants a different datasource must use a profile overlay
  (`application-test.properties` plus `@ActiveProfiles`) or it silently drops every other setting.
- **A package boundary is no longer a compile error.** Six Modulith modules share one Gradle
  module, so only `ApplicationModulesTest` stands between `files` and `jobs`. It is fast and it is
  proven to bite, but it runs in `:app` - a change compiled in isolation will look fine.
- ~~**`FarmEvents` has the same unserialised-sink bug `PrinterReactor` was just fixed for, and it
  fires on a laptop.**~~ **Fixed.** `FarmEvents` feeds its sink through `Outbox` now, and
  `FarmEventsEmissionTest` forces the collision. Two things it taught are kept: the bug was found
  *live* - a two-minute simulator session dropped a real `IDLE -> CONNECTING` with
  `the farm stream dropped ConnectionStateChanged (FAIL_NON_SERIALIZED)` - and **the log line is
  part of the bug**, because that wording is indistinguishable from the backpressure drop
  `directBestEffort` is chosen for. It survived two earlier rounds of fixing this exact class of
  defect elsewhere, which is the argument for grepping for `tryEmitNext` rather than fixing the
  instance in front of you.
- **The roster still tries to write facts onto a machine that has been deleted, and only a WARN
  says so.** The other half of #93's capture, left deliberately: the same listener backlog that
  carried the stale `MRegisteredEvent` also carries `MFirmwareReportedEvent`/`MCapabilityReportedEvent`
  for the deleted machine, and `MachineManagementImpl`'s `@Transactional` listener writes them to a
  row that is gone - `the roster's facts about c50717f6… could not publish
  MCapabilityReportedEvent[… SD_WRITE …]` with `ObjectOptimisticLockingFailureException: Unexpected
  row count (expected row count 1 but was 0) [update printer_entity set profile_learned_at=? where
  id=?]`. The tombstone fixes the *resurrection*, not this: nothing is resurrected and nothing is
  dialled, so the cost is one failed transaction and one WARN per straggler. Fixing it properly
  means the roster knowing an id is gone - the same tombstone one module along, or
  `findById`-returning-empty being an ordinary answer rather than an exception - which is
  `printer-management`'s shape to decide, not a line in `core`.
- **A listener that throws still skips the roster report behind it.** `PrinterReactor.onEvent` runs
  `roster.publishEvent(message)` then `report(event)`, and Spring's multicaster propagates a
  listener's exception - so a synchronous `@EventListener` on `EventMessage` that throws costs the
  `MFirmwareReportedEvent` after it. The sink is now immune (see *A safe sink refuses a concurrent
  emission*) and these two are not. Fixing it means deciding what a thrown listener should mean,
  which is a change to the dispatch rather than to this method.
- **`PrinterReactor.onConnected` holds a terminal it has not started yet, and a concurrent
  disconnect would trip over it.** `this.terminal = terminal` is assigned, the handshake is sent,
  and `terminal.start(...)` only runs when the zip is subscribed; `HostTerminal.stop()` dereferences
  an `outSide` that `start` creates, so a `disconnect()` landing in that window is a
  `NullPointerException` out of a REST call. The window is microseconds and has always existed;
  deferring the start widened it slightly. The honest fix is in `:backend:terminal` - `stop()` on a
  terminal that never started should be a no-op - which is `reactive-transport-dev`'s to make.
- ~~**One `Schedulers.single()` serialises every aggregate in the farm.**~~ **Fixed** by issue #54 -
  see *One aggregate, one thread* above. The entry is kept because the shape of the mistake is
  worth remembering: `Schedulers.single()` reads like "a single thread for this" and returns the
  **JVM-wide cached one**, so a per-object scheduler was never allocated and nothing said so. The
  symptom was farm-wide and the code looked per-printer.
- ~~**A concurrent `connect()` and `disconnect()` can still both decide to act.**~~ **Fixed** by
  issue #80, by confinement rather than by atomics - see *One aggregate, one thread* above for the
  mechanism. Both commands are still *taken*; the one taken second is the one that stands, which
  is the whole of what serialising buys and is what
  `PrinterReactorThreadingTest.aDisconnectThatRacesAConnectLeavesNoDialRunning` pins - with latches
  forcing the interleaving rather than a loop hoping for it. The entry is kept for the estimate it
  got wrong: it said closing this "means deciding what a concurrent connect and disconnect *mean*,
  which is a command-semantics question rather than a threading one". It did not. The semantics
  fell out of the ordering for free, and the previous repair - making one field `volatile` - had
  bought the happens-before and none of the atomicity. **A field made `volatile` to survive a
  second writer is a note saying the second writer should not be there.**
- ~~**A stale `MachineSpec` can overwrite a fresh edit, in `PrinterReactorManager.redeclare`.**~~
  **Fixed** by `MSpecDeclaredEvent` (#93). The entry is kept because the estimate in it was wrong
  in the way these estimates usually are: it called the window "one transaction rather than the
  whole listener queue … lower stakes than the connection case", and "no observed failure" was
  true only because nobody had instrumented `redeclare` yet. Instrumented, it was **4 isolated runs
  in 6**, and the cost was not a late value but a command that is never sent again. **An
  unmeasured window is not a small one.**
- ~~**`PrinterDirectory.Entry.state` has no production reader.**~~ **Fixed** by issue #83: the field
  is deleted, so `Entry` is now `(id, name, connection, profile, spec)` - what a machine *is*, with
  where it *is* left to the aggregate. The audit behind #76 found every reader asking something
  else already (`PrinterReactorManager` the event's own `getState()`, `FarmEvents` the runtime,
  `CoreConfiguration.aggregates()` only `profile()` and `spec()`, `FarmScheduler`
  `printers.connection(id)`), leaving two *tests* as the only readers anywhere. **The reason to
  delete rather than repair is that the staleness was structural, not occasional**: the value
  arrived on `MRegisteredEvent`, re-published about seven times per connect, and the
  `MConnectionChangedEvent` that would correct it travels the same single-consumer listener queue
  *behind* those republications - so while a backlog drains the copies in front are *guaranteed* to
  carry the older state. That is why `redialAtStartup` had to pick a different discriminator in the
  first place, and a field whose only possible reader has already been told not to trust it is the
  write-only `PrinterEntity.connected` column B3 removed, one layer up.
  **The shape to copy when a replica's field loses its last reader: move the assertion to what the
  announcement *caused*, not to the copy it left behind.** `StartupAnnouncementFlowTest` now reads
  `PrinterReactorManager.runtimeOf(id)` - non-null for a machine the roster recorded as linked, null
  for one it recorded as `OFFLINE` - which is strictly stronger, since standing a runtime up is the
  whole of what that persisted state is read for, and `runtimeOf` builds nothing so the assertion
  cannot manufacture its own subject.
- ~~**Three methods still touch the aggregate from the caller's thread, and one of them writes.**~~
  **Fixed** by issue #80 - `handleConnectCmd` and `declared` go through the executor, and
  `blocksInFlight()` stays on the caller's thread as a stated exception rather than an omission.
  Kept for the two estimates in it that were wrong, because both are the kind that get made again:
  it said routing `declared` onto the executor "is a behaviour change, not a tidy-up" because
  `onSpecDeclared` is synchronous inside the roster's transaction and
  `PrinterManagementIntegrationTest` depends on the `PUT` having taken effect when it answers - but
  the executor is single-threaded and FIFO, so the endpoint's caller cannot observe the difference
  and that test did not change; and it said fixing `handleConnectCmd` means "a POST would stop
  being able to report a refusal synchronously" - but `publishOn(executor)` completes the `Mono`
  *after* the aggregate has applied the command, so nothing was given up. **Both objections were to
  blocking, and neither hop blocks.** What remained was two fields with no edge at all,
  `PrinterReactor.terminal` and `commandQueue`, read off the executor by `feed`, `uploadToCard` and
  `interject` (deleted in #236) - correctly not confined, since a 96,000-block feed handing a
  publisher to a queue has no business queueing behind replies. **Closed by #234**, and the estimate here was half right:
  `volatile` alone would not have closed it, because the answer can be stale whatever the edge. What
  closed it was one `volatile` `Session` record for the pairing plus a *contract* for the staleness -
  a block a dead session cannot take is refused with `SessionEnded` - not asking the lifecycle,
  which is just as stale. See *One aggregate, one thread*.
- **There is no written spec for this layer.** This skill is the only authority, so a behaviour that
  callers come to depend on gets written down here, in the change that establishes it.
