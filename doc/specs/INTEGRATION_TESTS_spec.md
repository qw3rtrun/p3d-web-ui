# Integration Test Specification

**Scope.** What an integration test is in this repository, where one lives, what it may assert on,
and how a printer is mocked for it. It covers the tests in `:app` and nothing else.

**Out of scope.** Unit tests and module-slice tests, which belong to the module that owns the code
and are governed by that layer's skill. The browser: no test here drives a page or a Vue component
(issue #43 item 2). The simulator: no test here opens a connection to `localhost:8099` (item 3).

**Terminology.** *Must*, *should* and *may* describe what a conforming test is expected to do.
A **feature** is defined in §1. An **observable** is defined in §3.

**Authority.** This document is the written authority for `:app`'s tests. It was established by
[issue #43](https://github.com/qw3rtrun/p3d-web-ui/issues/43), whose eight numbered constraints it
implements; where this document and the issue differ, the issue is the requirement and the
difference is called out in §8.

---

## 1. What a feature is

> *"Tests should be split by Feature, like TemperatureControlIntegrationTest, SdCardIntegrationTest,
> ConnectivityIntegrationTest, PrinterManagmentIntegrationTest, etc."* — #43 item 5

A **feature** is *something a person can ask the farm to do, named by the endpoints that do it*. It
is not a class, a module, or a layer. The test is for the whole vertical: a request enters at HTTP
and the consequences are observed at HTTP, at the SSE stream, and at the machine.

Three tests of whether something is a feature:

* **it has at least one endpoint.** A capability with no HTTP surface is not a feature yet; it is
  either internal or unfinished, and §7 records the one exception that exists.
* **a user would name it.** "Set the hotend temperature" is part of *temperature control*; "the send
  window widens on an advanced `ok`" is not a feature, it is how the transport works.
* **it fails as a unit.** If half of it breaking would leave the other half useful, those are two
  features.

**Every GitHub issue labelled `feature` must leave behind an integration test here** (#43 item 8).
It may extend an existing class where the work extends an existing feature; it introduces a new
class where the work introduces a new one.

---

## 2. The shape of a test

| | |
|---|---|
| **Where** | `app/src/test/java/org/qw3rtrun/p3d/` |
| **Named** | `<Feature>IntegrationTest` |
| **Extends** | `FarmIntegrationTest` |
| **Boots** | the assembled application on a random port, `@ActiveProfiles("test")` |
| **Signs in** | as the administrator, through the browser's own form-login flow |
| **Talks to** | a `MockPrinter` on a loopback port, registered through `POST /api-manager` |

### 2.1 The package is flat, and must stay flat

Every test class sits directly in `org.qw3rtrun.p3d`, beside `ApplicationModulesTest`. It is
tempting to group them into `org.qw3rtrun.p3d.it`, and that **must not be done**: Spring Modulith
derives the module model from package layout, a direct sub-package of the base package *is* a
module, and `ApplicationModules.of(StandaloneApp.class, …)` reads the classpath of the JVM running
the tests. A new sub-package here is a new module in the application's declared structure, reported
by the only test that verifies it.

### 2.2 One context for the whole module

Every class carries the same annotations, so Spring caches one application context and the suite
pays for one boot. Two consequences are load-bearing:

* **state leaks between classes**, so `FarmIntegrationTest.tidyUp()` deletes every machine a test
  registered. Deleting is what releases the runtime — `MDeletedEvent` reaches
  `PrinterReactorManager.release`, which stops the reactor, disposes any retry in flight, closes the
  terminal and completes the update sink. A mock closed without that leaves a reactor redialling a
  dead port for the rest of the suite;
* **a class that adds a `@TestConfiguration`, a `@MockitoBean` or a property forks the context** and
  costs a second boot. Do not, unless the thing being tested is the configuration itself.

### 2.3 Sign-in

Once per suite, cached by port, performing the flow a browser performs: `GET /login` for the
`XSRF-TOKEN` cookie, `POST /login` with the form, keep the `SESSION` cookie, send `X-XSRF-TOKEN` on
every write. A mock exchange would skip the CSRF hand-off, which is issued by one filter and checked
by another.

**Everything runs as the administrator.** Which role may do what is a separate question with a
separate test — `FarmSecurityTest` in `:frontend:web-ui` drives every role against every surface —
and restating that matrix here would be a second copy to keep in step.

### 2.4 The file a test uploads

Three features need a G-code file in the store before they can be driven at all: the store itself,
a print job that names a file the farm holds, and an SD upload that writes one onto a card. Putting
one there by any means other than `POST /api-files` is what §3 forbids, so `FarmIntegrationTest`
carries `upload(…)` — the browser's own request, raw body and the name in `X-File-Name` — and
tidies away what it stored, for the same reason it deletes machines.

**The bytes are generated, not checked in**, by `GcodeFixture`. Three reasons, in increasing order
of how much they cost to find out the hard way:

* **one file cannot be all of them.** #50 needs slicer comments at the top, a summary at the
  *bottom*, none at all, and one file larger than a single socket read; #51 needs a known estimated
  time and line count to divide a progress figure by; #53 needs one small enough that every line the
  farm writes to a card can be read back out of `MockPrinter.commands()`. Six resources are six
  things to keep in step;
* **a checked-in `.gcode` has the line endings Git felt like giving it.** The store counts lines and
  hashes bytes. On a Windows working copy with `core.autocrlf=true` every `\n` becomes `\r\n`, so
  the size and the SHA-256 both change and a test that pinned either fails on one developer's
  machine and nobody else's;
* **a fixture carries a mark, and it is not optional.** The store is content-addressed and the whole
  module shares one database, so two tests that happened to build the same file would be handed each
  other's record — the store working exactly as designed and the tests lying. The mark goes in as a
  coordinate rather than a comment, so an unsliced fixture stays genuinely comment-free. It follows
  that `cura("x").named("a.gcode")` and `cura("x").named("b.gcode")` are *the same bytes under two
  names*, which is what the de-duplication test needs to say and the only way to say it.

`GcodeFixture.blocks()` is the second observable's half of this: **the blocks a feed will actually
put on the wire**, which is not the line count, because blank and comment-only lines are dropped
rather than sent. A test asserting what reached the machine needs that list and needs it
independently of the server. It is not a G-code reader and must not become one — `GcodeLines` in
`:backend:core` is, and it tokenizes every line through `:gcode` because `G1 X10 ; wipe` is a real
line. What `blocks()` relies on is a property of these fixtures alone: every comment in one is a
whole line of its own. A fixture that broke that would make it quietly wrong.

---

## 3. The two observables

A test here **may assert on exactly two things**, and both are at the system's boundary:

1. **what came back over HTTP or SSE** — the status, the JSON body, the event stream;
2. **what reached the machine** — `MockPrinter.commands()`, the bare G-code the farm wrote, and
   `MockPrinter.written(name)`, what ended up in a file on its card.

The second of those two is one observable and not a third. A card is part of the machine, and an
upload is the one feature where *what the machine did with what it was sent* is not deducible from
the traffic: between `M28` and `M29` a line is stored rather than run and is acknowledged either
way, so `commands()` is identical whether exclusivity held or not. The difference is only visible in
the file. See §4.5.

It **must not** assert on anything between them. No autowired service, no repository, no
`ApplicationEventPublisher`, no aggregate, no `PrinterDirectory` (#43 item 4). A test that needs one
has found a gap in the HTTP surface, and that is a finding to report rather than a licence to reach
inside.

### 3.1 Why the wire counts as a boundary and not a probe

The machine is the far end of the system under test, exactly as the browser is the near end.
Asserting what arrived there is not reaching into the middle.

It is also the only assertion that has ever caught this repository's recurring failure. **Three
features shipped complete, green and silent**: the motion commands, then the Storage tab's five
buttons, then the Storage tab's two replies. Each answered 200, each had passing tests at both ends,
and each put nothing on the wire or dropped everything coming back. A test that stopped at the HTTP
response would have passed on all three.

So the rule is: **a test of a command asserts the G-code that reached the machine; a test of a reply
asserts the event that reached the stream.** A feature with both halves asserts both.

**It caught a fourth one before it was merged.** The first CI runs of this suite failed
intermittently, three runs in five, and never locally. The message was the whole diagnosis:

```
The machine received [M110 N0, M115, M155 S1]
and the stream carried [ConnectionStateChanged, ConnectionStateChanged, ...]
```

`M115` went out and the printer answered — the `ok` must have been processed, because `M155 S1` is
only pulled after it — and the `FirmwareInfoRs` with five `CapabilityRs` from that same answer
reached nobody. The cause was a *safe* `Sinks.Many` being handed two threads: it refuses the second
with `FAIL_NON_SERIALIZED`, and both `HostTerminal.emit` and `PrinterReactor.onEvent` treated that
as something to log rather than something to retry. Two of the three instances were fixed with this
work; the third is [#55](https://github.com/qw3rtrun/p3d-web-ui/issues/55).

Three things about that are worth keeping, because they are what this document is arguing for:

- **no unit test in either module could have caught it.** The loss is on the seam between
  `:backend:terminal` and `:backend:core`, and it needs two threads genuinely running at once;
- **the module's own suite agreed with the bug.** Every test in `HostTerminalTest` subscribed the
  reply bus *before* `start()` — which no real caller can do, since `start()` is the call that
  creates the thing you subscribe to;
- **the failure was only diagnosable because the wait printed both observables.** See §3.2.

### 3.2 Waiting

Everything is asynchronous — a dial, a handshake, a round trip, an event reaching a subscriber. Use
`await(what, condition)`, which polls to a deadline and reports *what it was waiting for* when it
expires.

A fixed pause is permitted **only where the claim is that something did not happen**, and must say
so at the call site. Waiting a fixed time for a result is a test that is slow when it passes and
flaky when it fails. It is `quiet()` on the fixture and nowhere else: four classes had grown a
private copy at two different durations, which made "how long is long enough to disprove this"
something each one answered on its own instead of once, against the positive case it is measured
against — a dial, a handshake and a round trip on loopback.

Three rules that were each learned by a CI failure nobody could reproduce:

- **Wait for something that actually guarantees what comes next.** `connectAndWait` returns at
  `IDLE`, which is the firmware acknowledging the *first* block of the session — `M110 N0`.
  `M115` and `M155 S1` are queued behind it and are usually still in flight, so a test that then
  cleared the machine's command log found the handshake landing in the cleared log and read it as
  its own traffic. Worse, "`M155 S1` reached the machine" does **not** mean the aggregate read the
  firmware report: the `ok` closing `M115` is handled on the netty inbound thread, which writes the
  next block itself, while the `FirmwareInfoRs` from the same reply is queued onto the aggregate's
  scheduler. Two threads, no happens-before. Use `connectAndLearn` or `connectAndSettle`, which
  wait on the aggregate's own emission.

  **And those are still not enough for anything read back from the roster**, which is a third hop
  and a slower one: the aggregate emits, and `core` then tells `printer-management` on the
  machine's own `p3d-listener-<uuid>` thread, through a transaction. Every Thymeleaf page is in
  that position, because `MvcPrinterController` renders from the roster rather than from the
  aggregate — `monitor.html` gates its Storage and Settings tabs on `printer.profile.hasSdCard()`
  and `hasEeprom()`. Issue #93 measured the cost: `theSettingsBlockHasMovedOffTheMonitorTab` asked
  for the page between the two hops and the tab was legitimately absent, in 3 of 10 loaded runs,
  0.2 to 0.9 s after the handshake had finished. Use `awaitCapability(id, capability)`, and when a
  page gates on something that is not a capability, wait on the roster's copy of *that* rather than
  assuming this one implies it.
- **Build the evidence into the failure message, lazily.** A CI-only failure is diagnosed by what
  its message carries and nothing else. Use the `Supplier<String>` overload of `await` so the
  evidence is sampled *after* the wait rather than before it, and name both observables — what the
  machine received and what the stream carried. The diagnosis above is one such message.
- **`:app` sets `testLogging { exceptionFormat 'full' }`** for the same reason. Gradle's default
  prints the exception class and a line number, which discards the message entirely.

### 3.3 A prefix, or the whole list

`MockPrinter.sent("M104")` asks whether something arrived. `assertEquals(List.of(…),
printer.commands())` asks what the request caused and nothing else. They are not interchangeable,
and which one a test wants follows from what the feature can get wrong:

* **a prefix is enough when the command stands alone.** "`M104` went out carrying `S210`" is the
  whole of setting a temperature; a stray extra command would be a different feature misbehaving.
* **the whole list is required when the unit is more than one command**, because then the bugs are
  an element *missing* and an element *extra*, and a prefix check sees neither. `M23` without its
  `M24` selects a file and prints nothing; `G91` and a move without the closing `G90` leaves the
  machine in relative mode, and what breaks is the *next* absolute move somebody makes. Both are
  silent at the moment they happen.
* **the whole list is also how a parameter letter is pinned.** `M106 S200 P1` and `M106 I1 S200`
  both start with `M106` and both are accepted by the firmware without complaint; only one of them
  sets fan 1.

Wait on the **last element** and then compare the list, rather than waiting on the comparison. A
wait on list equality reports a missing final command as a timeout with no diff, which is the one
failure the form exists to diagnose; waiting on the last element names the expectation and the
arrivals in its own message, and the `assertEquals` after it gives the diff for everything else.

#### 3.3.1 One sender ticks on its own clock, and it impersonates the handshake's last block

Everything else on the wire is something a test asked for. `SdStatusPoll` (#147) is not: it sends a
bare `M27` to every linked, SD-capable machine every three seconds, and the period is deliberately
*not* overridden for tests — a `@TestPropertySource` forks the Spring context, which was measured
twice to turn a different handful of unrelated tests red each run (`application-test.properties`
and `PrintStatusIntegrationTest` both carry that finding). So a tick inside an exact-list assertion
is a fact of the shared context, and a test asserting a list has to say which `M27`s are its own.

Two filters, and **which one is right depends on whether the handshake's own `M27` is the thing
being asserted**:

* `withoutSdStatusPoll(printer)` drops *every* `M27`. Right wherever the list is about something
  else entirely — a move, a print, a typed line.
* `withoutPolledSdStatus(printer)` keeps the handshake's own and drops the ticks. Required wherever
  the list contains the handshake, because for every SD-capable profile `M27` **is** the last block
  `lastHandshakeBlock()` names, so the advice above — wait on the last element, then compare —
  is satisfied by a tick standing in for it.

The rule it uses is **adjacency**: the handshake's `M27` is the one immediately behind `M114` or
`M154 S1`, because `PrinterState.startReportsFor` queues both inside a single
`on(CapabilitiesReport)` task and every other sender reaches the aggregate through
`PrinterReactor.handle`'s `publishOn(executor)` onto that machine's one thread — so a tick is
serialised strictly before or strictly after the pair, never inside it.

**And a tick can land before the handshake's tail, not only after it.** That was got wrong first
time: `ConnectivityIntegrationTest` truncated at the first `M27` on the grounds that the poll "only
starts ticking once a machine is connected". `linked()` is true from `ONLINE`, which
`PrinterState.onOnline` reaches *before* it queues `M115`, and `onOnline` does not reset the
profile — so the card is already known and the poll has the whole `M115` round trip to tick in. CI
caught it on PR #191 (#192):

```
expected: <[M110 N0, M115, M155 S1, M114, M27]>
but was:  <[M110 N0, M115, M155 S1, M27, M114, M27]>
```

A tick's earliest slot is **exactly after `M155 S1`** — `linkEstablished()` and both `g.` calls are
one task on the machine's single thread, so nothing can get between `M110 N0`, `M115` and
`M155 S1`. That leaves three positions: there, behind the finished handshake, and the head of a log
`connectAndSettle` has just cleared. `HandshakePollFilterTest` pins the filter against the capture
above and against all three.

**The immune case is narrower than "a first connect"**, and the short form of it is a trap worth
naming: it is a machine whose *roster row carries no* `Cap:SDCARD`, because the profile is then
`MachineProfile.unknown()` until `on(CapabilitiesReport)` replaces it and that is the same task
that queues the tail. Every test in this module registers a fresh machine through
`POST /api-manager`, so every first connect here is in that case — which is why only the reconnect
tests ever flaked. The first connect after a **restart** of an established farm is *not*:
`CoreConfiguration.aggregates` seeds the aggregate from `PrinterDirectory`'s persisted
capabilities, so the card is known before the socket opens.

Two limits of the adjacency rule, both properties of the filter and never of production, both
named rather than guarded because a guard would need a fact the log does not carry: the anchor
needs an `AUTOREPORT_POS` line in the `M115` answer (a firmware with `Cap:SDCARD:1` and no
`AUTOREPORT_POS` at all would have its handshake `M27` behind `M155 S1`, where the filter drops it
— no `MockPrinter` profile is like that, and a new one that was would fail its own test loudly);
and a bare `M27` from `PrinterControl.sendRaw` or from fed file content is indistinguishable from a
tick, neither of which can happen inside a handshake window.

**Do not filter where the absence of `M27` is the claim.** A profile answering `Cap:SDCARD:0`, or
answering no `M115` at all, must be asked nothing about a card by the handshake *or* by the poll —
both read the same `hasSdCard()`. Those tests read `commands()` raw and say so at the call site.

Both halves of this are measured rather than argued, 2026-12-08, against
`FIRMWARE_NAME:Marlin bugfix-2.1.x (Nov 18 2026 11:55:10) MACHINE_TYPE:MarlinSim` on
`localhost:8099`.

**That it happens at all**, in the assembled application and not only under `MockPrinter`:
`:app:bootRun` against the simulator with `p3d.printer.sd-status-poll-interval=60` (sixty times the
production rate, because the window between `M155 S1` going out and `M114` following it is three to
five milliseconds on loopback) and `HostTerminal#traffic` at `DEBUG`, driven through
`POST /api-printer/{id}/connect` for thirty connect/disconnect cycles. The opening five blocks of
each session, tabulated:

```
 17 x  [M110 N0, M115, M155 S1, M114, M27, M110 N0]
  5 x  [M110 N0, M115, M155 S1, M114, M27, M27]
  4 x  [M110 N0, M115, M155 S1, M27, M114, M27]      <- the CI failure, on a real printer
  3 x  [M110 N0, M115, M155 S1, M27, M114, M110 N0]
  1 x  [M110 N0]                                      <- session 1, never answered; see below
```

Seven of the twenty-nine complete sessions put a tick between `M155 S1` and `M114`, as framed:

```
>> N1 M110 N0*124    >> N1 M115*39    >> N2 M155 S1*98    >> N3 M27*21    >> N4 M114*35
```

Two things in that table are *not* the finding. The trailing `M110 N0` is the documented
resynchronisation of spec 7.2 — thirty rapid redials to one simulator instance leave its line
counter where the last session left it, so it answers `Error:Line Number is not Last Line Number+1,
Last Line: 0` / `Resend: 1` and the host reopens the numbering; it appears in clean and interleaved
sessions alike. And session 1 is the immune case, caught by accident: it never got an `M115` answer,
so the card was still unknown when session 2 opened, and session 2's handshake came out clean while
every session after it was exposed.

**That it costs nothing**: `:backend:terminal:probeHandshakeInterleave` ran the handshake with and
without an `M27` inserted after `M155 S1`, numbered the way `GSendWindow` numbers. The inserted
block answered `Not SD printing` / `ok N3 P15 B3`, every block in both runs was acknowledged by its
own `N` 1:1 and in order, neither run produced an `Error:` or a `Resend:`, and the interleaved run
with the insertion removed is identical to the control. So the production code is left alone and the
tests do the distinguishing — suppressing the tick would mean the scheduler reading whether this
session's tail has fired, and `PrinterState.handshakeTailStarted` is confined to the aggregate
thread by design.

---

## 4. The mocked printer

`MockPrinter` binds an ephemeral loopback port and speaks Marlin over it. A machine is registered at
that port through `POST /api-manager`, so **nothing about the application is reconfigured for a
test** — the farm simply has a printer there.

### 4.1 Why the socket is the seam

There is no bean to override. `PrinterReactorManager.startReactor` says
`new TerminalManager(entry.connection())` inline, so nothing between the aggregate and the wire is
replaceable; what *is* replaceable is the address, because a machine carries a host and a port.

That is the better seam anyway, and it is the reason this issue needed no production change at all:

| mocking at | would skip |
|---|---|
| `PrinterControl` | `:backend:core` — the aggregate, the lifecycle, the reactor |
| `TerminalManager` / `HostTerminal` | `:backend:terminal` and `:gcode` — framing, the send window, decoding |
| **the machine** | **nothing** |

With the machine mocked, the send window numbers and checksums real blocks, `GEncoder` frames them,
`MarlinRsDecoder` reads real reply lines, `SdFileListReader` assembles a real listing, and the
aggregate routes all of it.

### 4.2 What it says is measured

Every reply string in `MockPrinter` is a line from
`gcode/src/test/resources/marlin-replies.census.txt`, captured from a running MarlinSim by
`ReplyCorpusProbe` and carrying the decoded type beside each line. Nothing is invented.

| line | type it decodes to |
|---|---|
| `ok N2 P15 B3` | `AdvancedOkRs(planner=15, blockQueue=3, lineNumber=2)` — what a **numbered** block is answered with, and so what every block this farm sends is answered with |
| `ok P15 B3` | `AdvancedOkRs(planner=15, blockQueue=3, lineNumber=null)` — the same firmware answering an **unnumbered** block |
| `ok` | `SimpleOkRs` |
| `ok T:210.00 /210.00 B:25.00 /0.00 @:11 B@:0` | `OkTemperatureRs` — the answer *is* the acknowledgement |
| ` T:210.00 /210.00 …` (**leading space**) | `BareTemperatureRs` |
| `FIRMWARE_NAME:Marlin bugfix-2.1.x … EXTRUDER_COUNT:1 …` | `FirmwareInfoRs` |
| `Cap:AUTOREPORT_TEMP:1` | `CapabilityRs` |
| `echo:SD card ok` | `SdCardOk` |
| `Begin file list` / `NAME.GCO 47` / `End file list` | assembled into one `SdFileList` |
| `File opened: TEST.GCO Size: 47` / `File selected` | `SdFileOpened` / `SdFileSelected` |
| `X:10.00 Y:10.00 Z:5.00 E:10.00 Count X:800 Y:800 Z:2000` | `PositionRs` |
| `echo:busy: processing` | `BusyNotice` |
| `Error:…` | `ErrorRs` |
| `echo:Unknown command: "…"` | `UnknownCommand` |

**`M28` and `M29` are in the census now, and this section no longer holds the only copy** — #66.
`ReplyCorpusProbe` writes, lists and deletes a `test.gco` as part of its session, so the SD-write
exchange is a captured block like every other, at `marlin-replies.census.txt:132-148`:

```
SdFreshFile      echo:Now fresh file: test.gco
SdWritingToFile  Writing to file: test.gco
ActionRs         //action:notification test.gco
AdvancedOkRs     ok N1 P15 B3
AdvancedOkRs     ok N2 P15 B3        <- G28, stored rather than executed, and still acknowledged
...
SdDoneSaving     Done saving file.
AdvancedOkRs     ok N6 P15 B3
SdFileListBegin  Begin file list
(none)           TEST.GCO 47
SdFileListEnd    End file list
```

| line | type it decodes to |
|---|---|
| `echo:Now fresh file: test.gco` | `SdFreshFile` |
| `Writing to file: test.gco` | `SdWritingToFile(file)` |
| `//action:notification test.gco` | `ActionRs` |
| `Done saving file.` | `SdDoneSaving` |

All four are reproduced in `MockPrinter`, rather than only the two the feature reads. Unlike the
busy notices around an `M84` — timing chatter, deliberately left out — these are a fixed part of
`M28`'s answer.

Three more facts are in that block and all three are load-bearing:

* **the wire is a file sink and every stored line is still acknowledged.** `N2 G28*17` was answered
  `ok N2 P15 B3` and went into the file. That acknowledgement is why a stray command during a
  transfer is invisible from the host, and it is what `MockPrinter` reproduces;
* **the stored line carries no `N` and no `*`.** The four payloads came back as `TEST.GCO 47`, which
  is `G28`, `M117 Created`, `M118 Done` and `M118 P0 Done-P0` plus a `CRLF` each — 5 + 14 + 11 + 17.
  That is what lets a test compare the card's contents against a fixture's blocks directly;
* **numbering is required while saving** and is not while executing. That one is *not* in the
  census — the corpus probe does not send a line it knows will be refused — and stays where
  `SdWriteProbe` measured it on 2026-11-01:

  ```
  >> G28   << Error:No Checksum with line number, Last Line: 1
           << Resend: 2
           << ok
  ```

**Why this took its own piece of work.** `marlin-replies.census.txt` is a *derived snapshot* of
`marlin-replies.txt`, which is one `ReplyCorpusProbe` session; `GReplyCorpusTest` recomputes the
census from the corpus and compares it line for line, so a line can only enter the census by
entering the capture. Hand-writing one into a capture is forging it, which is why #53 left the
transcript here instead and why #66 was a recapture rather than an edit. The same rule holds for
whatever is added next: **measure it, or mark it UNMEASURED.**

**A reading is not a measurement**, and #66's recapture is what forced that to be said. The fields
of a captured line and their order are what the census proves; the numbers in them are whatever the
machine was doing that afternoon, and the simulator is not rebooted by a disconnect, so it is
wherever the last session left it. Two rows above are affected and neither is now verbatim in the
census:

* `ok T:210.00 /210.00 B:25.00 /0.00 @:11 B@:0` was captured from a machine whose hotend had been
  left hot; the 2026-11-09 capture of the same reply is `ok T:25.00 /0.00 B:25.00 /0.00 @:0 B@:0`;
* `X:10.00 Y:10.00 Z:5.00 E:10.00 Count X:800 Y:800 Z:2000` is the same line with `E:20.00` now,
  because the probe's closing `G1 E10 F100` advances the logical `E` by ten every run even as the
  firmware answers `echo: cold extrusion prevented`.

`MockPrinter` still sends both as they were, and that is correct: a reply *shape* that is not in
the census must be measured, and a captured shape whose readings moved does not have to be measured
again.

**UNMEASURED around it, and marked as such in `MockPrinter`:** what a machine with no card answers
an `M28`. The simulator always has a card, so it could not be provoked; the mock acknowledges and
says nothing more, and no test drives it. `M20` also upcases a name to DOS 8.3 (`test.gco` listed
as `TEST.GCO`) where the mock stores it verbatim; the upload tests use names already in that form,
so nothing depends on the difference.

**An `M29` with no file open is measured now** and was not before: the probe sends one, at
`marlin-replies.census.txt:146`, and the firmware answers `ok N8 P15 B3` and nothing else. The
mock's "acknowledge and say nothing more" is what the machine does rather than a guess.

**Unmeasured, and marked as such in the code:**

* **everything a machine with no card says.** The simulator always has a card, so the no-card replies
  could not be captured. `MockPrinter` answers `echo:No SD card`, which is Marlin's documented
  wording, and **no test may assert on that text.** The no-card tests assert the *absence* of
  `SdCardOk` and `SdFileList`, which is what the Storage tab actually keys on and is independent of
  the wording.
* **`open failed, File:…`.** Not in the census and nothing decodes it, so it is dropped as unread.
  `File deleted:…` is in the census now — `marlin-replies.census.txt:147`, from the `M30` that
  removes the probe's own `test.gco` again — but still decodes to nothing, so it is just as unread
  on the bus. Deletion is asserted by listing the card again either way: "it was deleted" can only
  honestly mean "it is no longer there".

  **Issue #148 measured what provokes it.** `LongFileNameProbe` against MarlinSim (bugfix-2.1.x,
  compiled Nov 18 2026, `Cap:LFN_WRITE:0`), 2026-11-21: an `M28` for a name that is not already DOS
  8.3 — a base over eight characters, an extension over three, or any character outside
  `A-Za-z0-9` (a bare space was enough on its own, at seven base characters) — is echoed
  `echo:Now fresh file: <name>` and then immediately `open failed, File: <name>.`. The `M28` line
  still answers `ok`, so nothing in the ordinary acknowledgement path notices; the file never opens,
  so `G28` sent as the next "content" line executed for real (a full home, answered with a position
  report) instead of landing in the file, and the closing `M29` answers a bare `ok` with no
  `Done saving file.` An exactly-8.3 name (`EIGHTCHR.GCO`) opens, writes and lists normally; a
  9-character one (`ninechars.gco`) and a 7-character one with an embedded space (`my file.gco`)
  both fail identically. **This is why `SdUploader` now shortens a name itself before `M28` goes
  out on a machine that has not reported `Cap:LFN_WRITE`** (`MachineProfile.hasLongFilenameWrite()`)
  rather than relying on the firmware to truncate or rewrite it — there is no decoder for the
  refusal, so nothing downstream would otherwise notice the write never happened, and the content
  meant for the file would run on the machine instead. Still **unread on the bus**: a decoder for
  `open failed, File:…` and a typed `FAILED` outcome for `SdUploader` when it fires anyway (a
  collision in the generated name, or a firmware bug) is named as follow-on work, not built here —
  prevention is in scope for #148, detection of a prevention that failed is not.
* **`start`.** Decoded by `StartRs` but absent from the capture, because the probe attaches to an
  already-running simulator. `MockPrinter` does not send a boot banner.

Anything added here that is not in the census **must** be marked UNMEASURED at the call site and
added to this list, or measured first with a probe.

**Which commands are acknowledged is measured too, not only what the answers say.** `G21`, `M83` and
`M84` were added to the plain-`ok` arm with #51 because a print job and the cool-down after a
cancelled one send them, and they were falling to the `default` arm — so every print the suite drove
would have put three `echo:Unknown command` lines on the event stream that a real machine does not
send. Measured against a running MarlinSim rather than assumed:

```
>> N2 G21*24          << ok N2 P15 B3
>> N9 M84*22          << echo:busy: processing (x2), ok N9 P15 B3
>> N13 M83*42         << ok N13 P15 B3
>> N14 G1 E-2 F2400*7 << echo: cold extrusion prevented, ok N14 P15 B3
```

### 4.2.1 How an acknowledgement names its block — #61

The capture above contradicted what this document and `MockPrinter.ok()` used to say:

> *"No `N` on the advanced form, because the census shows MarlinSim does not write one on an ordinary
> `ok`"* — `MockPrinter.ok()`, before #61

**That was a census line read out of its exchange.** `ReplyCorpusProbe` sends most of its steps
unnumbered and five of them framed, so the census records both answers side by side and the rule
that picks between them is visible in it:

| probe step | block sent | census line |
|---|---|---|
| `position after the move` | `M114` | `AdvancedOkRs ok P15 B3` |
| `framed position` | `N2 M114*…` | `AdvancedOkRs ok N2 P15 B3` |
| `the resend the error asked for` | `N3 M114*…` | `AdvancedOkRs ok N3 P15 B3` |
| `framed temperature` | `N1 M105*…` | `OkTemperatureRs ok T:210.00 …` — no `N`, no counts |

That is Marlin's `ok_to_send`: with `ADVANCED_OK` built in it always writes `P` and `B`, and it
copies the `N` field **only when the command it is answering carried one**. `M105` never reaches
`ok_to_send` at all — it answers from the gcode handler and returns — which is why the fourth row
has neither. The eleven numbered blocks in the §4.2 transcript measure the same rule a second time.

Put to a running MarlinSim directly, both arms and the switch between them:

```
>> M110 N0        << ok P15 B3                                  unnumbered
>> N1 M114*38     << X:0.00 Y:0.00 …   << ok N1 P15 B3          numbered
>> N2 M114*37     << X:0.00 Y:0.00 …   << ok N2 P15 B3          numbered
>> M114           << X:0.00 Y:0.00 …   << ok P15 B3             unnumbered, mid-session
>> N3 M114*36     << X:0.00 Y:0.00 …   << ok N3 P15 B3          numbered, and N3 is still accepted
```

**The fourth line corrects something the §4.2 capture is easy to over-read.** There, an unnumbered
`G28` was answered `Error:No Checksum with line number`, a `Resend:` and a bare `ok` — but that
capture was inside an `M28` transfer, where Marlin requires every line to be numbered and
checksummed. Outside one, an unnumbered block is ordinary traffic: it is acknowledged without an
`N`, it costs the sequence nothing, and the next numbered block is accepted as though it had never
happened. So "a session that is not numbering" is not a second acknowledgement dialect — it is the
`ok P15 B3` arm, which `MockPrinter` has and no test can reach.

**So one firmware speaks two shapes and the block decides which, and this farm only ever sees the
first.** `GSendWindow` numbers every block, so a real session is numbered throughout; the un-numbered
`ok P15 B3` is a shape production never produces. `MockPrinter.ok()` now follows the firmware's rule
rather than one half of it, and the unnumbered arm is kept and unreached.

**What that was costing.** `CommandProcessor.applyWindowEvents` chooses between
`window.acknowledge(number)` and the FIFO `window.acknowledge()` on whether the reply named a line.
With the mock never naming one, **the whole suite ran the FIFO branch** and the named branch — added
by [#30](https://github.com/qw3rtrun/p3d-web-ui/pull/30) after an `ACK = -1` sentinel in a
`Queue<Integer>` let a stray `ok` shift the window permanently — was exercised by nothing. It is now
the branch every test in this module takes, which is checkable rather than asserted: mutate the mock
to answer `ok N<n+1000> P15 B3` and no block is ever released, so
`ConnectivityIntegrationTest.connectingReachesIdleAndSendsTheOpeningHandshake` fails with
`timed out after PT30S waiting for machine … to reach IDLE`. Before #61 that mutation could not be
written down, because there was no number to make wrong.

**The two branches only differ when the wire misbehaves**, which is why nothing in the suite changed
when the shape did: a numbered `ok` names exactly the block FIFO order would have released, so in a
well-behaved exchange the releases, `inFlight` and therefore `canProcess` are identical and the same
commands go out in the same order. The difference appears on a **stray** acknowledgement — one for a
line this host never sent — where the named branch releases nothing and the counted one releases
whatever is at the front. `ConnectivityIntegrationTest` puts the same stray to both dialects and
asserts the two different command lists that reach the machine: a byte-identical replay against
`marlin()`, a second `M110 N0` against `legacyOk()`.

**The census is not changed by this and must not be.** `GReplyCorpusTest` recomputes
`marlin-replies.census.txt` from the raw capture and compares line for line, so a line can only enter
it by being captured; hand-writing one would be forging a measurement. Nothing needed adding here —
both shapes were already in it. What it lacked was the `M28`/`M29` pair, and
[#66](https://github.com/qw3rtrun/p3d-web-ui/issues/66) closed that by recapturing: the 2026-11-09
corpus has the SD write in it, and §4.2 points at the census rather than at a transcript.

**#53's probe run settles it beyond doubt, and adds the converse.** Every one of the eleven numbered
blocks in the `SdWriteProbe` transcript above came back as `ok N<n> P15 B3` — `ok N1 P15 B3` through
`ok N11 P15 B3`, with no exception, including the ones answered from inside a file save. The one
bare `ok` in the whole run is the answer to the one line that was sent **without** a number, behind
an `Error:` and a `Resend:`. So the rule is not "mostly numbered": the acknowledgement carries the
number of the block it answers whenever that block had one. That is the evidence
[#61](https://github.com/qw3rtrun/p3d-web-ui/issues/61) wants, captured while the probe was running
for something else. `MockPrinter.ok()` is still unchanged — changing it rewrites the acknowledgement
every test in this module receives, and that is #61's work and not #53's.

### 4.2.2 What a firmware does when the two ends disagree about a line number — #60

`MockPrinter` could not be a machine that had outlived a host session, and
[#60](https://github.com/qw3rtrun/p3d-web-ui/issues/60) is the bug that hid behind that. A fresh
mock starts at line 0 and a fresh host numbers from 1, so the two agree **by construction** and no
block in this suite had ever been rejected. On a bench the opposite is the ordinary case: a printer
remembers the number it last accepted and outlives every host that talks to it.

Measured by `ResendDriftProbe` against MarlinSim bugfix-2.1.x on 2026-11-01, which pushes the
firmware's `last_N` to a known value on a raw socket rather than waiting for the far end to happen
to be in the state. Verbatim, in four steps:

```
### 2 - THE CASE: a fresh session's first block, N1, against last_N = 14
  -> N1 G21*27
     Error:Line Number is not Last Line Number+1, Last Line: 14
     Resend: 15
     ok

### 3 - and again twice, which is what a host that cannot answer the Resend does
  -> N1 G21*27    Error:… Last Line: 14 / Resend: 15 / ok
  -> N1 G21*27    Error:… Last Line: 14 / Resend: 15 / ok

### 4 - does M110 N0 repair it? And which N does the firmware read from it?
  -> N7 M110 N0*122   ok N7 P15 B3
  -> N1 G21*27        ok N1 P15 B3

### 5 - the control: a Resend: the host CAN answer (bad checksum, right number)
  -> N2 G90*19   Error:checksum mismatch, Last Line: 1 / Resend: 2 / ok
  -> N2 G90*18   ok N2 P15 B3
```

Four facts come out of that, and each one is load-bearing somewhere:

* **the `Resend:` names `last_N + 1`, not the number that was rejected.** 15 is a block this host
  has never framed, so `GSendWindow.resendFrom(15)` finds nothing, `CommandProcessor.resynchronise`
  starts the numbering again, and everything the window was holding is dropped. The issue's own
  transcript reads `Resend: 1`; that was abbreviated, and the number is what decides whether the
  window can answer;
* **it never recovers on its own.** Step 3 is the same three lines for ever. What ends it is the
  host's `M110`, not patience;
* **`M110` repairs it, and the firmware reads the *parameter* `N`.** `N7 M110 N0` leaves the counter
  at 0, so the next block may be `N1`. That is why `GSendWindow.reset(0)` framing the `M110` with
  the number that was next and then numbering the block behind it identically — both `N1` on a fresh
  window — is harmless on the wire, which was an open question from #67's review;
* **a `Resend:` for a number the window *does* hold is a different thing and is fully recoverable.**
  Step 5 is ordinary traffic on a serial line and the mechanism spec 8.5 exists for. Any change that
  treats the two alike is wrong, which is why `PrintJobIntegrationTest` drives both.

`MockPrinter.checkLineNumbersFrom(prefix, lastLine)` reproduces all four, including the rejection's
bare `ok` — no `N`, no buffer counts, the firmware saying it is ready again and acknowledging no
block. It is **disarmed by default**, so nothing else in the module sees any of it.

**A rejected block reaches `blocks()` and not `commands()`.** It arrived on the wire and the
firmware threw it away unread, and that difference is the whole observable of #60: a print that
silently skipped its `G28` homed nowhere.

**It is not a `Profile`**, for the reason §4.2.1 gives about the unnumbered dialect: where a
firmware's counter stands is a property of a *session*, not of a machine.

**What the opening handshake already does, measured separately** by `ResendOnReconnectProbe`, a
second host session against the same firmware process:

```
  -> N1 M110 N0*124
  <- ok N1 P15 B3
  -> N1 G21*27
```

The session's `M110 N0` goes out ahead of everything and its own `ok` comes back before the first
real block, because the send window starts at one outstanding block and `canProcess()` is zero
while the opening is owed. So "guarantee the session is numbered before anything else is queued" —
the third thing #60 asks to consider — **is already the behaviour**, and it is why a reconnect
recovers at all. What it cannot prevent is the two ends disagreeing *after* the opening, which is
why the fixture arms the drift mid-file rather than by reconnecting.

### 4.2.3 What `M27 C` answers, and the pause this mock had wrong — #201

`M27`'s `C` form was the first thing [#201](https://github.com/qw3rtrun/p3d-web-ui/issues/201) had
to measure, because `:gcode` could decode it and nothing had ever sent one. Captured by
`:backend:terminal:probeSdCurrentFile` against
`FIRMWARE_NAME:Marlin bugfix-2.1.x MACHINE_TYPE:MarlinSim` on `localhost:8099`, 2026-12-10 — three
modes, the second and third added because the first drew a wrong conclusion from a single sample.

| line | type it decodes to |
|---|---|
| `Current file: CUR.GCO` | `SdCurrentFile("CUR.GCO")` — the card's DOS 8.3 **upper-case** spelling |
| `Current file: (no file)` | `SdCurrentFile(null)` |

**It is a different answer, not an extra field.** One line, never a byte position, so a host that
wants the name and the progress sends two blocks:

```
>> N27 M27 C*64   << Current file: CUR.GCO      << ok N27 P15 B3
>> N28 M27*44     << SD printing byte 0/269     << ok N28 P15 B3
```

**The spelling is the card's and not the host's.** The file was written `M28 cur.gco` and selected
`M23 cur.gco`, and both of those echo the lower case back (`echo:Now fresh file: cur.gco`,
`File opened: cur.gco Size: 269`) — only `M27 C` upper-cases it, because it reports the DOS name.
This build answers `Cap:LFN_WRITE:0` and `Cap:LONG_FILENAME:0`, and `M28 currentfile.gcode` is
refused outright (`open failed, File: currentfile.gcode.`), so a long name never reaches this card at
all. `MockPrinter.dosName` reproduces exactly that, which is what makes
`PrintingFileIntegrationTest.theNameOnTheWireIsTheShortNameTheServerRemembered` a real test: a
browser matching a printing filename against `GcodeFile.name` alone would never match a file this
farm itself uploaded.

**`(no file)` can lead plain `M27` by one round trip.** At the end of a print one capture read
`SD printing byte 250/269` and then `Current file: (no file)` one block later — the card's file
handle closes at EOF while the last position reading is still live. Not reproduced in the mock, which
models no EOF at all; named here because the *browser* has to tolerate a live `SdPrinting` with no
name beside it, and that is where it is tested.

**And a paused print is a printing print, which this mock had backwards.** `case "M25"` used to clear
`sdPrinting`, so a paused print answered `Not SD printing` — agreeing with a belief
`PrinterMonitor.vue` also held in a comment, and with nothing on the wire. The `pause` mode paused a
genuinely running print and asked five times over seven seconds:

```
>> N30 M25*39     << //action:notification Print Paused
                  << //action:pause
>> N31 M27*36     << SD printing byte 164/269
>> N33 M27*38     << SD printing byte 164/269      (x5, position frozen)
>> N32 M27 C*68   << Current file: CUR.GCO         (named throughout)
>> N41 M24*32     << //action:resume
>> N42 M27*32     << SD printing byte 250/269      (moving again)
```

So `MockPrinter.sdPaused` is now a field of its own: the position stops moving and the reporting does
not. This is the measurement the Monitor tab's hide-when-idle rule rests on — an operator opening the
page on a paused print still gets the island, and Resume with it, within one poll period — and the
mock as it was would have let that rule ship broken. The two `//action:` lines are **not** reproduced:
`:gcode` has no typed reply for either, so they would arrive as untyped action lines and no test could
key on them. They are the honest signal a future "this print is paused" badge should use.

### 4.3 It is deterministic

Nothing in `MockPrinter` runs on a timer. A real Marlin with `M155 S1` writes a temperature every
second; a test that waited for one would be asserting on a clock. A test that wants a reading calls
`reportTemperature(…)`, a busy notice `reportBusy()`, a fault `reportError(…)`.

### 4.4 Stopping the conversation, for a feature that has one

A print job is the first feature here that is not a round trip. It is tens of thousands of blocks
pulled through the send window, and against a mock that answers instantly it is **over before the
test's next line runs** — so the two facts #51 exists to prove, that an interactive command overtakes
a running print and that the print then carries on where it was, have nothing left to observe.

`holdRepliesFrom(block)` stops the machine answering from a named command onwards, and
`answerOne()` / `answerFreely()` move it on again. **What makes that deterministic is the send
window and not a clock**: the host may not have more outstanding than the printer's buffer count
allows — three on `marlin()`, one on `legacyOk()` — so a machine that stops acknowledging stops the
conversation within a few blocks and stops it for good. A test can then sample what is on the wire
and know the number will not move under it, which `FarmIntegrationTest.stalled` asserts
rather than assumes.

It is the same rule as §4.3 rather than an exception to it: the test decides when the machine
answers, and nothing is waited out.

`freeze()` (#228) is the whole-session version: nothing is answered or pushed again, and the socket
stays open - a serial bridge that lost power. It is the one case here that *is* waited out, because
what it proves is a timeout: the host's silence watchdog, which `application-test.properties` runs at
3 s for the shared context. The watchdog arms only on a real auto-report, so it reaches no test that
does not call `reportTemperature(…)`.

**The ordering of two sources is not a race either, and that is a property of the application rather
than of the mock.** `PrinterReactor.handle` applies a command on the aggregate's own executor and
completes its `Mono` afterwards, so a 200 from `/report-temp` means the `M105` is already in the
priority queue — before any acknowledgement is released, and therefore before the job can be handed
another unit of demand.

### 4.5 The wire as a file sink

`M28` is the second feature here that is not a round trip, and it is a stranger one than a print
job: it stops the firmware *executing* what it is sent and makes it store the lines instead,
**acknowledging each one exactly as if it had run it**, until `M29`. `MockPrinter` reproduces that,
which is what makes an upload assertable at all. `written(name)` is the file; `writingTo()` is the
file that is open, or null.

Three things follow, and each is a test that could not otherwise exist:

* **a stray command during a transfer is invisible in the traffic.** `commands()` shows the `M105`
  either way; whether it was *run* or *written into the G-code* is only legible in `written(name)`.
  That is the fault the whole feature exists to prevent and the reason the file is an observable.
* **a cancel is distinguishable from a tear-out.** A transfer stopped properly has an `M29` behind
  it, so `writingTo()` is null and the card holds a short but closed file; one torn out leaves the
  file open, and the next command goes into it. `SdCardIntegrationTest` asserts the second half by
  sending an interactive command afterwards and checking the file did not grow — which is exactly
  what `SdUploadProbe.stopRun` does against a real firmware, by asking `M23` for the size twice.
* **the card can be listed afterwards.** The size the mock reports is the payloads plus a `CRLF`
  each, because that is what the probe measured (§4.2) — so "it is really there, at really that
  length" is sayable through `/sd/list` rather than by trusting the transfer.

**What this level cannot prove is exclusivity itself**, and that was established by mutation rather
than assumed. Replacing `addExclusivePublisher` with `addPublisher` in
`PrinterReactor.uploadToCard` leaves every test in `SdCardIntegrationTest` green; demoting the
transfer from `REALTIME` to `BACKGROUND` fails one. Both are correct, because the two mechanisms are
not the same guarantee: priority decides who gets the *next* unit of demand, and exclusivity covers
the case priority cannot — a source handed demand *before* the transfer was queued and still holding
it. **No endpoint can produce that**, because every source this farm has is request-driven and
spends what it is given at once; it takes a deliberately slow publisher, which is what
`SdUploadProbe`'s `SlowSource` is (675 bytes against 687) and what `PublisherQueueExclusivityTest`
builds. Exclusivity is belt over braces today, and this module tests the braces.

---

## 5. The configuration matrix

> *"Every IntegrationTest should contain a configurations of mocked printer(s), probably with
> different capabilities. And check feature over several configurtions"* — #43 item 6

| Profile | `EXTRUDER_COUNT` | `Cap:SDCARD` | `Cap:EEPROM` | has `M503` | acknowledges with | answers at all | what it is for |
|---|---|---|---|---|---|---|---|
| `marlin()` | 1 | 1 | 1 | yes | `ok N<n> P15 B3` | yes | the baseline — MarlinSim |
| `withoutCard()` | 1 | **0** | 1 | yes | `ok N<n> P15 B3` | yes | the Storage tab's empty state |
| `dualExtruder()` | **2** | 1 | 1 | yes | `ok N<n> P15 B3` | yes | a command for tool 1 is legal |
| `legacyOk()` | 1 | 1 | 1 | yes | **`ok`** | yes | a firmware built without `ADVANCED_OK`: no buffer counts and no line number |
| `withoutEeprom()` | 1 | 1 | **0** | yes | `ok N<n> P15 B3` | yes | the Settings tab is not offered at all |
| `withoutSettingsReport()` | 1 | 1 | 1 | **no** | `ok N<n> P15 B3` | yes | `DISABLE_M503` — a gate that has to be *learned* |
| `withPositionAutoReport()` | 1 | 1 | 1 | yes | `ok N<n> P15 B3` | yes | `Cap:AUTOREPORT_POS:`**`1`** — `M154 S1` instead of an `M114` |
| `withSdStatusAutoReport()` | 1 | 1 | 1 | yes | `ok N<n> P15 B3` | yes | `Cap:AUTOREPORT_SD_STATUS:`**`1`** — an `M27 S3` as well as the one-shot |
| `withAutoBedLeveling()` | 1 | 1 | 1 | yes | `ok N<n> P15 B3` | yes | `Cap:Z_PROBE:`**`1`** and `Cap:AUTOLEVEL:`**`1`** — a `G29` decided by state, not capability (#227). UNMEASURED: answers `G29` as MarlinSim does, `Unknown command` |
| `mute()` | 1 | 1 | 1 | yes | — | **no** | a terminal server with nothing behind it |
| `deadPort()` | — | — | — | — | — | — | an address with nothing listening |

`<n>` is the number of the block being answered — §4.2.1. A profile with `advancedOk` answers an
unnumbered block `ok P15 B3`, which no row above ever reaches, because nothing in this farm sends an
unnumbered block.

A feature is driven over **every configuration where the answer should differ**, and the test says
what the difference is. The three that have earned their place so far:

* **extruder count** decides whether a target for tool 1 reaches the wire at all. The same request is
  driven against `marlin()` and `dualExtruder()`, and the assertion is the opposite each time.
* **card present** decides whether the browser is ever told there is a card. Marlin has no command
  that asks, so the whole feature rests on inferring it from `echo:SD card ok`.
* **how a machine acknowledges** decides how much the host may have outstanding. `mute()` proves
  `ONLINE` and `IDLE` are a real distinction — a socket, against a firmware that has taken something
  this session sent — and that exactly one block reaches a machine that never answers, because the
  send window will not pull another until one comes back. The same axis is the one a **print job**
  has: a job is tens of thousands of blocks through exactly that gate, so `marlin()`'s window of
  three and `legacyOk()`'s window of one are two genuinely different ways of feeding one file, and
  `PrintJobIntegrationTest` asserts the file that comes out is identical. Nothing else about a
  printer changes what a job sends — a feed does not consult an extruder count and does not involve
  a card — so no other profile is driven. **An SD upload has the same axis and only that axis**: it
  is the same stream of blocks through the same gate, so `marlin()` and `legacyOk()` are driven and
  the file that lands on the card has to be identical.
* **whether the machine has settings to manage, and whether it will say what they are.** Two axes
  rather than one, and issue #88 assumed they were the same kind of thing. They are not, and the
  difference is the whole subject of `EepromSettingsIntegrationTest`:

  * `Cap:EEPROM` is **reported**, so the farm reads it and the server decides. A machine without it
    is never offered the tab — the same server-side gate the Storage tab has, for the same reason.
    Note the name: `EEPROM_SETTINGS` is Marlin's *build macro*; `EEPROM` is what reaches the wire.
  * `DISABLE_M503` is **not reported at all**. Marlin's `M115` carries no capability about `M503`
    under any spelling — verified against the live simulator's 38 `Cap:` lines and against
    `Marlin/src/gcode/host/M115.cpp` on `2.1.x`. So the farm cannot read it, and the only wire
    signal is the firmware answering `echo:Unknown command: "M503"`. The gate is therefore *learned
    from a refusal*, cannot be known before the question has been asked once, and what the browser
    is handed is the firmware's own `UnknownCommand` rather than a farm-invented "unsupported"
    event.

  That asymmetry is why `withoutSettingsReport()` exists as a profile of its own instead of being a
  second capability flag on `withoutEeprom()`: a flag would imply the farm could look it up.

* **which auto-reports the machine has**, which is the axis issue #127 added and the one where the
  two halves are measured *differently*. Marlin has exactly three auto-reports and MarlinSim
  advertises one, so the capable side of two of them cannot be measured here at all:

  | | on the simulator | `M154`/`M27 S<n>` sent anyway | what a host can learn from the wire |
  |---|---|---|---|
  | `Cap:AUTOREPORT_TEMP` | **1** | — | — |
  | `Cap:AUTOREPORT_POS` | 0 | `echo:Unknown command: "M154 S1"`, `ok` | **that it is unsupported** |
  | `Cap:AUTOREPORT_SD_STATUS` | 0 | `Not SD printing`, `ok`, then nothing ever | **nothing at all** |

  That last row is why the feature reads capabilities rather than asking. `M154` on a firmware
  without it is *refused*, so the `M503` approach — ask once, learn from the refusal — would have
  worked. `M27 S1` on a firmware without it is *accepted*, byte-for-byte as a bare `M27`, and then
  reports nothing. A host that did not read `Cap:AUTOREPORT_SD_STATUS` would believe it had
  print-progress reporting and quietly never receive a single report. Measured 2026-11-17 by
  `:backend:terminal:probeHandshake`, with the `S0` window as the control in each case: 3
  unsolicited lines in 3400 ms with `M155 S1` on, 0 with it off, 0 for the other two either way.

  **The capability is spelled `AUTOREPORT_POS` on the wire.** The build macro is
  `AUTOREPORT_POSITION` and the G-code is `M154` — three names for one feature, and no `Cap:` line
  appears under any longer spelling among the simulator's 38.

  `withPositionAutoReport()` and `withSdStatusAutoReport()` are **UNMEASURED on their capable
  side** and say so: the simulator is not built with either, so what a capable firmware answers is
  Marlin's documented behaviour. Both profiles therefore acknowledge and push no unsolicited
  report. Assert the command that reaches the wire, never a report arriving — the same rule
  `withoutEeprom()` follows.

* **what a machine's acknowledgement *decodes to*, which is the terminal console's one axis** (#135).
  Everything else about a printer is irrelevant to typing a line — a console does not consult an
  extruder count, a card or an EEPROM — but the *annotation* beside each raw line is read off the
  reply, so a firmware that answers `ok P15 B3` and one that answers a bare `ok` put
  `AdvancedOkRs` and `SimpleOkRs` on the same stream in the same position.
  `theDecodeAnnotationFollowsTheMachineAndNotTheHost` drives `legacyOk()` for exactly that, and an
  implementation that hard-coded the type would pass against `marlin()` alone.

  `marlin()`'s `EXTRUDER_COUNT:1` is used by that test class for a **second, unrelated** purpose, and
  it is worth separating: not as a capability axis, but as the aggregate's *own judgement* made
  visible. `PrinterState.handle(SetHotendTemperature)` drops a target for tool 1 on a one-tool
  machine, so `POST /set-temp` for index 1 sends nothing while `M104 T1 S200` typed at the terminal
  goes out. That asymmetry is the only thing observable from outside the process that proves a
  second send path exists at all — the queue, the send window and the socket are shared, so nothing
  else differs between the two routes.

**`withoutEeprom()` is deliberately not driven against `M500`, `M501` or `M502`**, for the same
reason `withoutCard()` is not driven against an upload. The simulator always has EEPROM, so what a
firmware built without it answers to those commands has never been measured. The profile exists to
prove the *gate* — that the tab is not offered — and a test asserting an invented reply would be a
test of the invention. `withoutSettingsReport()` is marked UNMEASURED on the same grounds: the
simulator cannot be built with `DISABLE_M503`, so `echo:Unknown command: "M503"` is an assumption,
resting on that being how this build answers every code it does not have — measured for `M851`,
`M304` and `M998`.

**`withoutCard()` is deliberately not driven against an upload**, and that is §4.2 being obeyed
rather than a gap in the matrix. It is the one configuration where the answer genuinely should
differ, and what a machine without a card answers an `M28` has never been measured — the simulator
always has one. A profile whose reply was invented and then asserted on would be a test of the
invention. It stays uncovered and named, which is the honest state.

  **The same axis decides something narrower and sharper, which is why `legacyOk()` was kept rather
  than folded into `marlin()` when #61 made the baseline number its acknowledgements.** A firmware
  that names the block it is acknowledging lets the host refuse a stray `ok`; one that does not
  leaves it counting, and a single stray then shifts the correspondence permanently. The two
  `ConnectivityIntegrationTest` tests at the end of §4.2.1 are that difference, asserted as two
  different command lists at the machine.

  **"Acknowledges without a number" was ambiguous and `legacyOk()` is the first reading of it.** It
  is *a firmware that does not report numbers* — `ADVANCED_OK` off, a real Marlin build option, a
  property of the machine, which is the only kind of thing a `Profile` may be. It is **not** *a
  session that is not numbering*: that is a property of a host, no endpoint can put the farm in it
  since `GSendWindow` numbers every block, and §4.2.1 measures that it is not a second dialect in
  any case — an unnumbered block answers `ok P15 B3`, which is an arm `MockPrinter.ok()` already
  has and no test can reach.

Adding a profile is cheap and adding a *field* to `Profile` is the thing to be careful about: each
one multiplies the matrix. Add one when a feature behaves differently, not when a machine could.

### 5.1 A feature with no machine in it

`GcodeFileIntegrationTest` drives over **no** configuration, because it drives over no printer. A
stored file is the farm's and not a machine's: it is uploaded once and can be sent to any number of
them, or to none. The rule in this section is being applied rather than suspended — *every
configuration where the answer should differ*, and here nothing about a printer changes any answer.

Two consequences, and both are fine:

* the second observable has nothing to observe. A feature with no machine asserts only the first;
* **nothing in that class waits.** Every assertion is on the response to a request the test just
  made, so there is no `await` in it at all. That is the exception rather than the rule — see §3.2 —
  and it is worth noticing which features are asynchronous and which only look it.

### 5.2 A feature whose configuration is a second machine

`FarmDashboardIntegrationTest` drives over **no profile distinction either**, and for the mirror
image of §5.1's reason: a connection state is announced the same way by a machine with a card and
one without, so no row of the table above changes any answer. The axis that does is one no other
class varies — **how many machines** — because `GET /api-farm/stream` exists so that a dashboard
holds one `EventSource` rather than one per printer, and a farm that put every machine's events
under the first id it thought of would pass every other test in this module.

So the matrix for that feature is *one machine against two*, and the pairs are deliberately two
different profiles so the demultiplexing is proved across machines that are genuinely not the same.
Three things it can assert that a single-machine test cannot:

* **each machine's events arrive under its own `EventMessage.id`.** Asking one machine for a
  temperature and finding the reading under the other is a failure one stream can have and forty
  cannot — a per-printer stream is addressed by the id in its URL and cannot mislabel anything;
* **each machine's own order survives the merge.** A page told `ONLINE` after `IDLE` draws a
  machine that has just become unusable;
* **a removal reaches one id and not the rest.** On a shared stream, a `MachineLeftFarm` that went
  to every subscriber's every row is the whole farm vanishing from a page while the printers carry
  on printing.

**Subscribing dials nothing, and that is the feature's own assertion.** The obvious wiring for a
farm view is `PrinterControl.updates(id)` per machine, which instantiates a runtime as a side effect
— forty reactors to render a page that is only looking. `FarmEvents` listens on the application
event bus instead. What is observable from out here is the *dial* and not the reactor: whether a
runtime exists is visible through no endpoint, and §3 forbids reaching in to look, so the assertion
is `MockPrinter.sessions() == 0`.

### 5.3 The farm stream has no replay, and what a test must do about it

Two consequences that only bite on `/api-farm/stream`, both written into `watchTheFarm()`:

* **register the machines first.** A per-printer sink replays the machine's current state, so a
  subscriber is handed something immediately. This one has no replay — a replaying sink would hold
  the *farm's* last event rather than each machine's, which is whichever printer spoke most
  recently and is useless — and what a subscriber gets instead is a snapshot built per subscription
  from the machines the farm knows about *at that moment*. Subscribe before registering and the
  stream is correct and silent;
* **wait for the snapshot before causing anything.** `FarmEvents.updates()` is the snapshot
  `concatWith` the live sink, so the sink is subscribed only once the snapshot completes. Each
  machine's snapshot entry arriving is therefore the only signal a test gets that the subscription
  is live.

**There is a window between those two**, milliseconds wide, in which an event reaches nobody — see
[#52](https://github.com/qw3rtrun/p3d-web-ui/issues/52). It is open, closing it means subscribing
the sink before prepending the snapshot, and **no test may depend on it in either direction.** The
way to not depend on it is to cause every asserted live event with *a request made after the
snapshot has arrived*: an HTTP round trip is orders of magnitude outside the window, where a direct
push to a mock is not.

A snapshot entry is also distinguishable from a transition, which is worth knowing when asserting
on one: it states where a machine *is*, so `from` and `to` are the same state.

---

## 6. Feature inventory and coverage

As of issue #43. **Covered** means there is a per-feature integration test in `:app` driving it
through its endpoints against a mocked printer.

| # | Feature | Endpoints | Test | Status |
|---|---|---|---|---|
| 1 | Printer management | `/api-manager` (GET, POST, PUT, DELETE) | `PrinterManagementIntegrationTest` | **covered** |
| 2 | Connectivity | `/api-printer/{id}/connect`, `/connection`, `/stream` | `ConnectivityIntegrationTest` | **covered** |
| 3 | Temperature control | `/set-temp`, `/set-bed-temp`, `/report-temp`, `/auto-report-temp`, `GET /api-printer/{id}` | `TemperatureControlIntegrationTest` | **covered** |
| 4 | SD-card storage | `/sd/mount`, `/release`, `/list`, `/delete`, `/print` | `SdCardIntegrationTest` | **covered** |
| 5 | Motion and machine control | `/home`, `/move`, `/fan`, `/position` | `MotionControlIntegrationTest` | **covered** — and the one that asserts whole command lists, §3.3 |
| 6 | G-code file store | `/api-files` | `GcodeFileIntegrationTest` | **covered** — and the one with no machine in it, §5.1 |
| 7 | Print jobs and queue | `/api-jobs` | `PrintJobIntegrationTest` | **covered** |
| 8 | Farm dashboard | `/api-farm/stream` | `FarmDashboardIntegrationTest` | **covered** — and the one with two machines in it, §5.2 |
| 9 | SD-card *upload* | `/sd/upload`, `/sd/upload/cancel` | `SdCardIntegrationTest` | **covered** — [#53](https://github.com/qw3rtrun/p3d-web-ui/issues/53); and the one with a file on the card as an observable, §4.5 |
| 10 | Identity and access | `/login`, `/logout`, `/profile`, `/api-users` | `FarmSecurityTest` (`:frontend:web-ui`) | covered **elsewhere**, deliberately |
| 11 | Pages | `/dashboard.html`, `/printers/{id}` | `MonitorPageTest` (`:frontend:web-ui`) | **out of scope** — #43 item 2 |
| 12 | Restart recovery | *none* | `StartupAnnouncementFlowTest` | covered, **and it is the exception** — §7 |
| 13 | EEPROM settings | `/store-settings`, `/settings/read`, `/revert`, `/defaults`, `/validate`, and the six setters | `EepromSettingsIntegrationTest` | **covered** — [#88](https://github.com/qw3rtrun/p3d-web-ui/issues/88); and the one whose two configuration axes are *not the same kind of thing*, §5 |
| 14 | Connect handshake and disconnect teardown | `/api-printer/{id}/connect` (both directions), and the application lifecycle | `HandshakeIntegrationTest`, `GracefulShutdownIntegrationTest` | **covered** — [#127](https://github.com/qw3rtrun/p3d-web-ui/issues/127); and the one whose observable is what the farm says *unprompted*, §5 |

| 15 | Terminal console | `POST /api-printer/{id}/terminal`, `GET /terminal/stream` | `TerminalIntegrationTest` | **covered** — [#135](https://github.com/qw3rtrun/p3d-web-ui/issues/135); and the one that reverses a rule this document used to state, §6.3 |
| 16 | Which file is printing from the card | *none new* — `/sd/print`, `/sd/pause`, `/sd/stop`, `/sd/upload`, `GET /api-printer/{id}/stream`, `GET /api-farm/stream`, `GET /api-files` | `PrintingFileIntegrationTest` | **covered** — [#201](https://github.com/qw3rtrun/p3d-web-ui/issues/201); and the one whose *negative* decides the design, §4.2.3. A sibling of `PrintStatusIntegrationTest` rather than part of it: the two rest on two different firmware answers that share a command letter. Its own class doc names what it cannot reach — the island's rendering and the card-name-to-`GcodeFile` match are client-side, so they are a Vitest pure-function test and a component test, not an endpoint test |

### 6.3 The raw-send rule, reversed and narrowed — #135

This section used to read:

> **There is deliberately no endpoint that accepts G-code text**, so there is no console feature to
> test. A control that needs something not listed above needs a backend change rather than a raw-send
> escape hatch.

**[#135](https://github.com/qw3rtrun/p3d-web-ui/issues/135) reverses the first sentence and keeps the
second**, and the distinction is the whole of why this is not simply the rule being abandoned.

The rule existed to stop the *user interface* from routing around a missing backend command — a
button that posts `M106 S200` because nobody wrote `/fan` is a control with no server-side meaning,
no validation, no refusal and no test, and it decays the moment the firmware changes. That hazard is
real and the rule against it stands, now stated as: **a control may not reach for the terminal to do
what a named command should do.** `/fan` exists; a fan slider that posted to `/terminal` would be a
defect, and `PrinterCommandTranslationTest` is still where a control's meaning is pinned.

What the rule got wrong was concluding that *no* endpoint may accept G-code text. A terminal is not a
control working around a gap; it is a feature whose subject **is** the protocol — the thing an
operator reaches for when a machine is misbehaving and no named command covers what they need to
ask. Declining to have one does not remove the need, it moves it to a serial monitor in another
window, where the farm can neither see it nor keep it off the wire during an upload.

Three things make the reversal safe rather than a hole, and all three are asserted in
`TerminalIntegrationTest`:

- **It has its own validation, and it is stricter than a named command's**, because a typed line is
  the one input that can write a different command than the caller asked for. Five gates: the four
  `bareString` characters of [#38](https://github.com/qw3rtrun/p3d-web-ui/issues/38)/[#82](https://github.com/qw3rtrun/p3d-web-ui/issues/82)
  applied to the whole line, §1.3's length budget, no caller-supplied `N`, and the four commands the
  transport owns (`M110`, `M112`, `M28`, `M29`). Each answers **400 with nothing on the wire**.
- **It does not validate G-code**, deliberately, and that is the control on the four gates above —
  without `aCommandTheFirmwareDoesNotHaveIsSentAnyway`, "refuse everything" would pass the whole
  validation section. `M851` goes out and the machine's own `echo:Unknown command` comes back.
- **It shares the queue and the send window with everything else**, so it cannot interleave into an
  `M28` upload: `PublisherQueue` already aborts an exclusive holder only for something that
  *outranks* it, and a typed line is `REGULAR` against an upload's `REALTIME`. Nothing was added to
  the transport for this.

It also **bypasses the printer aggregate**, which is the one place this feature argues with a rule
larger than this document — see `PrinterControl.sendRaw`'s javadoc and `spring-backend-dev`. The
short form: the aggregate's contribution is *interpretation*, and a line the host must not interpret
has nothing to cross it for. `theAggregatesOwnJudgementIsNotAppliedToATypedLine` is that decision as
an endpoint assertion rather than a claim.

**And nothing is persisted** (#135 point 3). There is no `GET` that answers with a history, only a
stream that replays a bounded scrollback of the live session. §3's two observables are unchanged: the
console is read over SSE like any other stream, and what reached the machine is still
`MockPrinter.commands()`.

### 6.1 Why 9 was blocked on 6

An upload writes a file *the server already holds* onto a card: the browser posts the bytes to
`/api-files` first and names the result at `/sd/upload`. Testing the second without the first would
mean putting a file into the store by some other means, which §3 forbids. **That block is lifted**:
`upload(…)` and `GcodeFixture` landed with #50 and are described in §2.4.

### 6.2 What the deferred ones need

**#49 is done**, and it needed nothing new: no profile, no `MockPrinter` reply and no production
change. What it added is §3.3. **#51 is done** — it needed the fixture to be able to upload bytes
and to stop a machine answering, and both now exist, §2.4 and §4.4. **#52 is done** — it
needed two machines in one test, and the fixture supported that except for the parts that are only
a question when a stream carries more than one: `Events` was id-blind, and nothing could remove a
machine mid-test without `tidyUp()` removing it a second time. `Events.from(id)` and its id-scoped
companions, and `deregister(id)`, are what closed that; §5.2 and §5.3 are the rest.

**#53 is done**, and it needed no production change. It needed two things that did not exist:
`M28`/`M29` measured against the simulator, because `Writing to file: <name>` and
`Done saving file.` are decoded types that nothing had ever captured — #66 has since moved that
measurement into the reply census, where a measurement belongs, and §4.2 points at it — and the
card itself as an observable, which is §4.5. `stalled(…)` moved up to `FarmIntegrationTest`
in the same work, because a second feature now needs it and "how long is long enough" is a question
to answer once; `number(…)` moved with it, having been privately copied into three classes.

**[#60](https://github.com/qw3rtrun/p3d-web-ui/issues/60) is the first entry here that needed a
production change**, and it is worth saying why the suite could not have caught it. Every fixture
gap closed above made a *new* fact assertable; this one was a fact the fixture made
**unreachable**. A fresh `MockPrinter` agrees with a fresh host about line numbers by construction,
so no block in eighty-odd tests had ever been rejected, and a whole branch of the transport — the
one that gives up on a session and throws away what it is holding — ran in nothing. The suite was
green and the feature was broken, which is this repository's recurring failure in its fourth shape.
`checkLineNumbersFrom(…)` is §4.2.2 and is what makes the mock able to be a machine that outlived a
host session.

---

## 7. The one exception to "tests call endpoints"

`StartupAnnouncementFlowTest` autowires `MachineManagementImpl` and `PrinterDirectory` and reads
`core`'s replica directly. **This is the only class permitted to**, and it is listed here so that it
cannot grow quietly.

The fact it covers is that `announceTheFarm()` — which runs once, on `ApplicationReadyEvent` —
carries enough for `core` to rebuild its replica from nothing. A replica is empty when the process
begins, so an announcement carrying only a host and a port would leave the farm knowing where to
dial every machine and what none of them were; every declared override would be lost at every
restart.

There is no request that triggers it, no response that reveals it, and a test cannot restart a
context mid-suite. The alternative to an exception is no coverage.

**A new exception needs a paragraph here saying why no endpoint can see the fact.** "It was easier"
is not one.

---

## 8. How this differs from issue #43 as written

Two deviations, both deliberate:

* **item 6 says every integration test should carry several printer configurations.** Two of the
  five classes drive one feature over one configuration throughout — a listing is a listing whatever
  the extruder count — and padding them with profiles that change nothing would be ceremony. The
  rule as applied is in §5: *every configuration where the answer should differ*, and the test says
  what the difference is.
* **item 4 says "not in-the-middle probes"**, and §3 admits `MockPrinter.commands()` as an
  observable. §3.1 is the argument: it is the far boundary, not the middle, and it is the only thing
  that catches the failure this application has shipped three times.

Item 7 is absent from the issue's numbering, which runs 1–6 then 8. Nothing is missing.

---

## 9. Adding a feature test

1. **Name the feature and the endpoints.** If it has no endpoint, it is not ready for a test here.
2. **Add a class** `…/app/src/test/java/org/qw3rtrun/p3d/<Feature>IntegrationTest.java` extending
   `FarmIntegrationTest`. Flat package — §2.1.
3. **Pick the configurations** where the answer should differ, from §5. Add a `Profile` only if none
   fits, and record it in §5.
4. **Teach `MockPrinter` to answer** any command the feature sends, using a line from the census. If
   the line is not in the census, measure it with a probe against the simulator first, or mark it
   UNMEASURED in §4.2 and assert around it. The probe to reach for is `ReplyCorpusProbe`, because a
   step added there puts the measurement *in the census* — #66 is what it costs to measure a reply
   somewhere else and have to come back for it.
5. **Assert both halves** — the G-code that reached the machine, and the event that reached the
   stream. §3. A feature with no machine in it asserts the one half it has, and says so — §5.1.
   If it needs a file in the store first, upload one; §2.4.
6. **Move the row in §6 to covered.**

```
./gradlew :app:test
```

The Gradle summary line only prints on failure; count them out of
`app/build/test-results/test/TEST-*.xml`.
