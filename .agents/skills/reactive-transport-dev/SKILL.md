---
name: reactive-transport-dev
description: Write or review the reactive transport in this repo - `:backend:terminal`, the Java/Reactor layer that carries G-code to a printer over TCP and reply lines back. Use for Flux/Mono pipelines, hand-written Publisher/Subscriber/Subscription implementations, backpressure and the send window, Sinks, reactor-netty connections, line framing on the wire, and anything measured by StepVerifier. Enforces the Reactive Streams rules the module currently hand-rolls, and rules out blocking calls, unchecked `tryEmit*`, signals after a terminal event, and a second copy of the reply model that `:gcode` already owns.
---

# Reactive transport development

This skill covers `:backend:terminal` only: `HostTerminal`, `PublisherQueue`, `TerminalManager`,
`GFlux`, `GSender`, `Requested` and `msg/`. It is Java 25, plain Project Reactor and
reactor-netty - **no Spring in this module** - and it is the one place in the repository where the
Reactive Streams interfaces are implemented by hand rather than consumed.

## Why this module is hard

Three things make it unlike the rest of the repo, and all three are load-bearing.

**Demand here is not a number a subscriber picked. It is how much room the printer has.**
`CommandProcessor.canProcess()` is `min(subscriptionRequested, blockQueue - sentWithoutAck -
requestedFromGCode)`: the subscriber's demand, bounded by Marlin's own block-queue count read off
the `ok` lines coming back the other way. A change that treats demand as ordinary Reactive Streams
demand will overrun the printer's buffer, and the printer answers that by dropping commands
silently. There is no exception to catch.

**The two directions are coupled.** Replies feed the send window: `onOk` gives credit back,
`onBusy` resets `sentWithoutAck` to 0. So the inbound pipeline is not a read-only observer - it is
half the flow-control loop, and a bug in reply parsing shows up as a stalled or flooded outbound
stream.

**Reactive Streams is implemented, not used.** `CommandProcessor implements Processor<String,
String>, Subscription`, `PublisherQueue implements Publisher<T>, Subscription`, and
`PublisherDescr implements Subscriber<T>, Subscription`. Operators and `Sinks` have the spec
already satisfied inside them; these classes do not. Every rule below exists because something
here can break it.

## The contracts callers depend on

There is no spec document for this module, so the contracts live here. Change one of these and the
change is a breaking change one layer up, whatever the compiler says.

### The send window

`canProcess()` is the tightest of three things - the subscriber's demand, the printer's command
buffer, and what the host can still replay:

```
min(subscriptionRequested,
    max(blockQueue    - sentWithoutAck   - requestedFromGCode - awaitingFrame, floor),
    window.capacity   - window.inFlight  - requestedFromGCode - awaitingFrame)

floor = 1 while sentWithoutAck, requestedFromGCode and awaitingFrame are all zero; 0 otherwise
```

and every counter but the window's own is a `Requested`: atomic, saturating at `Long.MAX_VALUE` for
"unbounded", and **clamped at zero**.

**`sentWithoutAck` and `window.inFlight` are not the same count and must not be merged.** The first
is how much of the printer's buffer this host believes it occupies, and a `busy:` zeroes it because
nothing in flight will be acknowledged while the machine is stalled. The second is what the host
must still be able to *replay*, and a `busy:` must leave it alone, because those are exactly the
bytes a later `Resend:` asks for. They diverge at `onBusy` by design.

The third term is what makes a refused `send` impossible: the slot is reserved before the command is
pulled off the source, so `GSendWindow.send` never returns null with a command in hand. A command
pulled with nowhere to go is a silent drop, which is the failure this module exists to stop.

The clamp is a contract and not a detail. More acknowledgements than sends is a state the transport
cannot rule out - `onBusy` zeroes the in-flight count because nothing in flight will ever be
acknowledged now, and then the `ok` for the command sent just before the stall arrives anyway, as
does an `ok` that reaches the inbound thread before the producer thread has finished counting the
command it answers. A count that went negative would read as *extra* room and send one command past
the printer's buffer for the rest of the session. Marlin answers an overrun by dropping the
overflow in silence.

**The printer's term is floored at one block, and only that term.** `B` is revised by an `ok` and an
`ok` is earned by a block, so a term reading zero with nothing in flight and nothing spoken for is a
door the host shut on itself: nothing goes out, so no `ok` comes back, so no fresher `B` is ever
reported, and neither of the other two terms reopens it - with nothing outstanding both are wide
open. That is what the guard on the floor says: it applies only while `sentWithoutAck`,
`requestedFromGCode` and `awaitingFrame` are all zero. A buffer full of *this host's* blocks has
`sentWithoutAck` above zero, so the floor never fires there and the printer's count stands
unchanged; it fires only into a buffer filled by something else - the card reader, which
acknowledges nothing to this host, so no `ok` is coming unless the host writes one more block.

**The other two terms are not floored, for two different reasons.** The window's is what the host
could still *replay*, so a block it could not answer a `Resend:` with must not be written at all - a
floored `min` there would pull a command that `GSendWindow.send` then refuses, which is the silent
drop this module exists to stop. The subscriber's is rule 1.1, which has no exemption for a host
that would rather send.

**The floor is one block and not the window's capacity**, because one block is what was measured.
Issue #194, `:app:bootRun` against MarlinSim printing 240 `G4 P500` dwells from the card: every `ok`
came back `B0`, the host wrote `N258` and `N259` anyway on demand granted earlier, and both were
acknowledged normally with no `Error:` and no `Resend:`. So at most one block waits in the firmware's
serial receive ring while the command buffer is full, and the capture proves that much safe. How much
ring there is past that is not measured here, and a wider floor would be an unmeasured guess - a
`B0` quietly read as `B3` is the overrun the paragraphs above are about. The same capture is what
makes the closed door worth a floor at all: the session that reached it wrote nothing again for the
rest of the print and 2 min 46 s of idle observation after it, so this is a permanent stall rather
than slow recovery.

What a caller may rely on: between two acknowledgements, the number of commands written is never
more than the last reported block queue or one block, whichever is greater, and never more than the
window can replay. Nothing wider, and no credit invented from a reply.

Pinned by `HostTerminalTest.aPrinterReportingNoFreeBufferStillGetsTheNextBlock` for the floor,
`theFloorReleasesOneBlockAndNotTheWholeWindow` for its width - one grant per `B0` acknowledgement and
not the four the window could hold - and
`theSendWindowTermIsNotFlooredBecauseAnUnreplayableBlockMayNotBeWritten` for the bound the floor may
not reach past, staged out of the printer's own words: `B8`, four blocks outstanding, then a stray
`ok N99 P15 B0` to take the printer's count to zero without releasing any of them and a `busy:` to
zero `sentWithoutAck` without touching the window. Measured live by `probeBlockQueueFloor`
(issue #194): during a card print 20 of 20 `M27` polls reach the wire with the floor, 3 of 20 and then
nothing without it. That probe's first phase is the control that explains why no earlier probe met
this - a host pacing itself off `B` cannot drive `B` to zero, so twelve dwells from this host alone
never see a `B` below 1, with or without the floor.

### An emergency stop is not in the window at all

`HostTerminal.emergencyStop()` writes `M112` **unframed and past every term of `canProcess()`**, and
it is the one write in this module that costs the send window nothing: no line number, no checksum,
no `sentWithoutAck` credit, nothing told to `GSendWindow`. A session that survives the stop numbers
its next block exactly where it would have.

**Why it cannot be a priority.** Both terms `canProcess()` is bounded by - the printer's block queue
and the window - count a G-code command stream that a wedged firmware is by definition not
advancing, so they are zero precisely when a stop matters - and the floor above does not reopen
them, because it is guarded on nothing being outstanding and a wedged firmware is wedged on blocks it
has not acknowledged. With them at zero `processRequest` never
calls `subscription.request(n)` again, so `PublisherQueue` is never asked for a value and never
resolves anything in `EMERGENCY`'s favour: the item sits un-pulled behind a printer that has stopped
talking. Measured at the `:app` level with a `MockPrinter` holding acknowledgements from block 5, and
pinned here by `HostTerminalEmergencyTest.anEmergencyQueuedAsAGCodeSourceNeverReachesAShutWindow` -
which shows the queued `EMERGENCY` source is **not even subscribed**. Priority decides who gets
demand; it cannot conjure demand the printer's buffer is refusing to release.

**Why unframed and not "framed but written early".** Framing means asking `GSendWindow.send` for a
number, and that call *refuses* once the window is full. Measured, by routing the lane through
`window.send` and re-running `HostTerminalEmergencyTest`: with a printer reporting `B8` and then
going quiet on four outstanding blocks the framed stop was **never written at all** (the verifier
timed out), and with the window one block deep it went out as `N2 M112*35`, taking a number and a
slot nothing would ever acknowledge. Unframed is also the faithful reading of the firmware - Marlin's
emergency parser reads `M112` off the serial RX bytes ahead of the command queue and the line-number
bookkeeping, and reads neither the `N` nor the `*` - and Marlin's ordinary queue takes a bare line
anyway, since `GCodeQueue::get_serial_commands` checks continuity only on a command carrying an `N`
and a checksum only on one carrying a `*`. That last part is **read off the firmware, not measured
here**: the starved case cannot be staged against a live printer, which is why `:app`'s own test for
it uses a `MockPrinter` that withholds acknowledgements, and why no probe covers the lane.

Four things a caller depends on:

- **It is written from the one drain loop**, parked by `CommandProcessor.writeEmergency` the same way
  `writeRaw` and `rewind` park their work. There is no second writer of the socket and no second
  toucher of `window`/`sentWithoutAck` - which is the constraint that rules out poking the connection
  from the caller's thread, however urgent the caller is.
- **It still spends one unit of the subscriber's demand.** Rule 1.1 has no exemption for an
  emergency, and an unasked `onNext` is the exact failure the send window exists to prevent. That is
  not the demand that starves: the subscriber on this side is `reactor-netty`'s send, whose demand is
  room in a socket queue, and the terms a stalled printer closes are its buffer and the window. A
  stop raised with no socket room is parked and goes out when room appears - `completeIfDrained`
  counts it as owed, like a replay.
- **It goes out ahead of everything, including the session's own `M110`.** An unnumbered line needs
  no agreed sequence to take a place in, which is the only thing the opening block is owed for.
- **It does not abort an exclusive source holding `PublisherQueue`.** A transfer that is still
  *flowing* is preempted and failed with `Preempted` by queueing at `EMERGENCY`, which is unchanged
  and still tested. The lane is about the wire and nothing else, so a caller that wants both does
  both.

`:backend:core` therefore calls `terminal.emergencyStop()` rather than relying on
`queue.addPublisher(EMERGENCY, Mono.just("M112"))` to reach the wire.

### A session opens with `M110 N0`

The first block of every session is the counter reset, framed and written through the drain loop
like any other block: `CommandProcessor` builds it in its constructor from `GSendWindow.reset(0)`
and `write()` puts it in front of everything, including a replay.

**Why it is not optional.** The window numbers from `N1`; a firmware that was not power-cycled
remembers the line it last accepted. So the first block of a reconnection is answered with
`Error:Line Number is not Last Line Number+1, Last Line: n` and a `Resend: n+1` for a block this
host has never held - the window has nothing to replay, and every block after it is rejected on the
same grounds. The session is alive, reads as healthy, and cannot send anything ever again.

That was not hypothetical. Against the simulator, a plain Disconnect/Connect with no process
restart reached exactly that state, which means **only the first session after a printer powers on
had ever worked**. Spec 7.2 names `M110 N0` as how a host starts a session and exempts `M110` from
the continuity check precisely so that it can be sent when the sequence is not yet agreed.

Three consequences worth knowing before changing this:

- **It costs a unit of demand and a buffer slot**, like any other block. A printer that has
  reported nothing is credited with one command, so the first G-code block waits for the reset's
  `ok`. That is why `canProcess()` returns zero while the reset is owed - the same rule a pending
  replay obeys, and for the same reason: there is no agreed sequence for a block to take a place in
  yet.
- **Its `ok` acknowledges no block in the window.** `reset` does not record the `M110` as
  outstanding, so `GSendWindow.acknowledge()` answers false for it and logs at debug. The credit
  (`sentWithoutAck`) is still applied, which is the half that matters - without it the host would
  believe it has a slot the printer does not.
- **Every send-window test now opens with `N1 M110 N0*124` and an `ok`.** That prelude is the
  handshake, not ceremony.

### An acknowledged block is announced

An `ok` that releases a block from the window is republished on `messageFlux()` as
`BlockAcknowledged(lineNumber, inFlight)`. `GSendWindow.acknowledge()` returns the number it
released (null for a stray), `applyWindowEvents` emits, and the layer above counts.

**Why an `ok` stopped being swallowed.** The stated reason was that it said nothing a subscriber had
not already learned from the send window. No subscriber can see a send window, so what it actually
said was nothing to anybody - and two things needed it:

- **Progress has to be measured in acknowledgements.** The alternative is counting what the host
  handed over, and that is wrong in the one case that matters: after a `Resend:` the transport
  replays blocks the counter already counted, so progress overstates and then walks backwards. A
  block is announced under the number it was *first sent with*, so a replay does not double-count.
- **It is the only proof a session can send.** "A reply arrived" is satisfied by `M155 S1`
  auto-reports an earlier session left running and by a backlog queued while nothing was listening -
  both of which reach a host whose outbound half is dead. An acknowledgement cannot be produced that
  way.

Three things to know before changing it:

- **It is emitted from the drain loop, and must be.** The window is the only thing that knows which
  block an `ok` answered - the bare `ok` most builds send carries no number, so the correspondence
  is the window's FIFO order and nothing on the wire - and the window may only be touched there.
- **That is why `replays` is no longer `Sinks.unsafe()`.** The unsafe sink promised external
  serialisation, which held while every emission came from the netty inbound thread. The drain loop
  runs on whichever thread got there first, so the promise broke and the safe sink replaced it.
- **The `ok` that closes a resend announces nothing**, and neither does the `ok` for the session's
  own `M110` - neither releases a block. The first is `rewinding`; the second is `reset` holding
  nothing outstanding.

**It is not a count of what the firmware has *executed*.** `ok` means queued, which is the whole
reason the send window exists. A block acknowledged is a block the planner accepted.

**A resend does not re-enter the source, and a caller counting its own emissions may rely on that.**
A replay comes out of `GSendWindow` into `CommandProcessor`'s `replaying` deque and is written from
there; `pending`, which `onNext` fills from the source, is never revisited. So a layer above that
counts what it handed over is monotone across a resend - it runs ahead of the firmware by the send
window and by nothing else. The plan's decision 3 said otherwise and was corrected; see
`aResendReplaysWithoutPullingTheSourceAgain`, which pulls five blocks for the seven that go out.

### An abandoned block is announced too, and only when one really was

A `Resend:` the send window cannot answer restarts the numbering and drops everything the window was
holding - see *Resynchronising a session that has drifted* below for why that is the right local
answer. What is **not** local is the consequence: those are lines of a job that will never reach the
machine, and a print that lost them used to run to the end of its file and report `COMPLETED`.

So `CommandProcessor.resynchronise` publishes `BlocksAbandoned(lineNumber, blocks)` on
`messageFlux()`:

- `lineNumber` is the number the firmware's `Resend:` named - the one this host does not hold.
- `blocks` is `GSendWindow.getInFlight()` read **before** `reset(0)`.

Four things a caller depends on:

- **It is emitted from the drain loop**, through `HostTerminal.emit`, like a `BlockAcknowledged` and
  for the same reason: that is the one thread allowed to read the window, so the ordering on the bus
  is the protocol's own. Not from the inbound thread, and not through a sink of its own.
- **The count is read before the reset and the record goes out after it**, so a subscriber never
  sees the event in front of the state it describes.
- **Nothing abandoned, nothing announced.** `abandoned > 0` is the gate and it is behaviour rather
  than tidiness: a resynchronisation that dropped nothing cost nothing, the name would be untrue,
  and the firmware answers each of the next blocks with the *same* unanswerable `Resend:` - only the
  first of that pile-up is holding anything, so without the gate one lost print is announced three
  times. A consumer that fails a job on this record would then fail one that lost nothing.
  `aResynchronisationThatDroppedNothingAnnouncesNothing` pins it, and
  `aPrinterErrorIsPublishedAsAValueAndTheBusKeepsRunning` fails without it too.
- **`blocks` is a lower bound, not "how many lines the firmware never ran".** It is what the window
  was still holding. A block released early by a stray `ok` has already left the window and is not
  counted - `ConnectivityIntegrationTest.aStrayAcknowledgementResynchronisesAnUnnumberedSession` is
  that case and reaches `resynchronise` with `getInFlight() == 0`. There is no honest upper bound at
  this layer: an `ok` covers acceptance into the planner and nothing here is told what happened
  after.

A job that gets one of these **cannot be resumed from its checkpoint**, which is why `JobFeeder`
fails it rather than retrying. The checkpoint records what was *sent*; what was lost is the
difference between what was sent and what was accepted, which is exactly what the checkpoint does
not hold. Replaying from it would re-run blocks the machine executed and skip the ones it did not -
the same reason a resynchronised session renumbers rather than patches (see *Resynchronising a
session that has drifted* below).

### The queue hands demand to one source at a time, and says when one finishes

`PublisherQueue` drains several sources into one subscriber, highest priority first, so an
emergency stop reaches the wire ahead of a print that is already streaming. Four things about it
that a caller depends on:

- **All the outstanding demand goes to the head source and none is held back.** That is what makes
  preemption work - the demand follows whatever is now highest priority - and what the previous
  head did not spend returns to the pool when it completes.
- **Equal priorities come out in the order they were added.** A heap is not stable and two
  interactive commands at `REGULAR` are the normal case; without the tie-break a user who pressed
  Home and then Set Temperature could get them the other way round, which on a printer is a
  different thing happening.
- **`addPublisher` returns a `Mono<Void>` that completes when that source is exhausted.** The queue
  used to remove a finished source and tell nobody, so a print that reached the end of its file was
  invisible to the layer that queued it. Plan item C3 is the first caller that needs it.
- **A source that emits without demand is cancelled and its excess dropped**, loudly. Forwarding it
  would be an `onNext` the send window never asked for, and the send window is the only thing
  stopping the printer's buffer being overrun - which Marlin answers by dropping commands in
  silence. A loud drop is the better of two bad outcomes; a well-behaved source never reaches it.

**The demand accounting is atomics plus a drain loop**, the same mechanism `CommandProcessor` uses
and the only one this module has. It was half of one, and the compound race a lock could not close
is `peek` then `reset` then `request(n)`: two threads that each peeked the same head would each have
claimed the demand, and one of them would have handed a source a zero.

### Resynchronising a session that has drifted

A `Resend: n` for a block the window no longer holds means the firmware has named a block this host
cannot produce. `CommandProcessor.resynchronise` answers it by starting the numbering again rather
than patching it, and owns the two decisions `GSendWindow` cannot make:

- **When a session is deemed lost:** at the first `Resend:` that cannot be answered. Not a judgement
  call - there is no sequence left that both ends agree on.
- **What happens to the abandoned blocks:** they are dropped, with a WARN naming how many. They
  cannot be replayed under the new numbering without re-framing them, and the window holds the
  *bytes* it emitted rather than the commands behind them - spec 8.3 makes the checksum a property
  of the bytes, which is the whole reason it keeps them that way. Re-reading bytes this module
  itself framed in order to renumber them would put a second parser back in the transport. It would
  also be unsafe: a relative move replayed under a new number is a move made twice.

**The layer above *is* told**, as `BlocksAbandoned` - see the section above. It used to be a WARN and
nothing else, which told nobody, so a print whose remaining blocks had just been thrown away still
reported `COMPLETED`.

**Why the host cannot simply answer the `Resend:`.** Measured against MarlinSim (Marlin
bugfix-2.1.x) on 2026-11-01, with the firmware's `last_N` pushed to 14 and a block numbered the way
a fresh session numbers its first:

```
  -> N1 G21*27
     Error:Line Number is not Last Line Number+1, Last Line: 14
     Resend: 15
     ok
```

The `Resend:` names **`last_N + 1`** - a number this host has never framed. So after a
session-numbering disagreement the requested block is *never* in the window, however much the window
is holding, and `resendFrom` can only answer empty. Repeating the block produces the same three
lines for ever. Compare the recoverable control, which is what a mistyped checksum looks like and is
answered completely:

```
  -> N2 G90*19      Error:checksum mismatch, Last Line: 1
                    Resend: 2
                    ok
  -> N2 G90*18      ok N2 P15 B3
```

**`M110 N0` repairs it, and the firmware reads the parameter rather than the line's own `N`:**

```
  -> N7 M110 N0*122    ok N7 P15 B3
  -> N1 G21*27         ok N1 P15 B3
```

That settles a worry worth not re-raising: `GSendWindow.reset(0)` frames the `M110` with the number
that was *next* and then numbers the following block the same, so on a fresh window both are `N1`.
The firmware takes the counter from the parameter, so the duplicate number is harmless on the wire.
Do not "fix" `reset` for it.

Prevention is already in place and already works - the opening `M110 N0` of every session, see *A
session opens with `M110 N0`* - and the reconnect probe shows its `ok` coming back before the first
real block goes out. What prevention cannot cover is the two ends disagreeing *after* the opening,
and that is what the announcement is for.

### What a caller may hand to the outbound side

**One bare block per item.** No `N` field, no `*` checksum, no line terminator, and no trailing
comment. `CommandProcessor` frames what it is given verbatim through `GEncoder.frame`, which does
not parse it: a terminator inside a payload splits the block and leaves the `N` on one side of the
break and the `*` on the other, and a comment runs to end of line and swallows the checksum field
behind it.

**The line counter is the transport's, not a caller's.** An `M110` sent as text moves the firmware's
counter without moving `GSendWindow`'s, and the session desynchronises on the next block. The
window's own `reset(to)` is the way to move it; nothing calls it yet (see the debt list).

**Numbering happens in `CommandProcessor.onNext` and nowhere earlier.** `PublisherQueue` reorders by
`Priority`, so a number assigned upstream of it reaches the wire out of sequence, which is the one
thing Marlin rejects outright.

### The drain loop owns the send window

`GSendWindow` is portable Kotlin with no atomics in it and is not thread-safe, and the three things
that touch it arrive on different threads - a command on whichever thread the source produces on, an
`ok` and a `Resend:` on the netty inbound loop. So none of them touches it directly: `onNext` parks
the payload, `handleBackpressure` and `rewind` park an event, and the `wip` drain loop applies all of
it on one thread, which is also the only thread that writes. The guard is an `AtomicInteger`, so the
hand-off carries the happens-before the window's plain fields need.

That single writer is also what the replay needs. A `Resend:` must put its blocks on the wire in
their original order and *before* anything pulled since; a write issued from the inbound thread
could promise neither, and would break Reactive Streams rule 1.3 into the bargain.

**A replayed block takes a unit of the subscriber's demand of its own.** The unit it spent when it
was first written is gone - this is a second `onNext`, and the rule that none goes out unasked has no
exception for a retransmission. `canProcess()` is zero while a replay is waiting for that demand.

### `messageFlux()` carries two things that are not replies

Everything else on that flux is something the machine said, as `:gcode` decoded it. The two
exceptions are both facts about the send window, which is the one thing here a subscriber cannot see
into: `BlockAcknowledged` - see *An acknowledged block is announced* - and `BlocksAbandoned` - see
*An abandoned block is announced too*. Anything else added to the bus that is not a decoded reply
wants the same justification: a fact the layer above needs and genuinely cannot see from here.

### An answer that is a block of lines arrives as one value

Two answers are not one line, and a subscriber gets each as a single value rather than as a burst to
re-assemble: `M20`'s listing as one `SdFileList`, and - issue #144 - `M115`'s capability block as one
`CapabilitiesReport`. Three things a caller depends on:

- **A single `CapabilityRs` never reaches the bus.** The fold is `ReplyFlux.accumulate`, and the
  burst is scoped to "every reply that is a `CapabilityRs`", ended by the first reply that is not.
  `CapabilitiesInterleaveProbe` is why that scope is safe: measured against MarlinSim on 2026-11-20,
  the header, all 38 `Cap:` lines and the closing `ok P15 B3` arrive at one millisecond offset, with
  `M155 S1` ticks strictly outside the burst on both sides (0 ms before, 651 ms after).
- **Zero `Cap:` lines means no report, not an empty one** - a firmware older than Marlin 1.1.9
  answers `M115` with the header alone, and nothing is invented for it. A burst the stream ended
  inside publishes nothing either, the same answer an interrupted `SdFileList` gets and for a sharper
  reason: a capability missing from a truncated list reads as one the firmware does not have.
- **The reply that closed the burst is still emitted, after the report.** It is almost always the
  `ok`, and it has to reach the send window as credit or the sender stalls by a block for the rest of
  the session - which is why the fold is a `concatMapIterable` and not a second `handle` stage, whose
  `SynchronousSink` permits one emission per input. `ReplyFluxCapabilitiesTest` pins both halves; the
  live check is `probeCapabilitiesFold` (38 lines on the wire, one report on the bus, no bare
  `CapabilityRs`).

**The console's view is unchanged by any of this.** `decodedAs` annotates the *line* - 38
`[CapabilityRs]` annotations still cross `observeTraffic` - for the same reason `End file list` reads
as `SdFileListEnd` rather than as the `SdFileList` it assembles.

### `messageFlux()` terminates when the connection does, and at no other time

A firmware error is a **value**. It goes down the flux as the `ErrorRs` it is, like any other reply,
because on a Marlin an error is routine protocol traffic that the printer recovers from by itself:

```
>> N3 M105*1
<< Error:checksum mismatch, Last Line: 2
<< Resend: 3
<< ok
```

`onError` on this flux means the inbound side is gone - the socket, or the decoder - and
`onComplete` means it closed. Those are the only two. Routing `ErrorRs` to `tryEmitError` used to
terminate the replay sink, which is permanent: one mistyped checksum killed the reply bus for the
rest of the session, for the subscriber that was there and for every subscriber that resubscribed
afterwards, while the printer carried on answering normally.

Which errors are fatal is **not** decided here. `:gcode` keeps the machine's own words as text on
purpose, and the host is the layer that judges them.

One `onError` is the transport's own judgement rather than the socket's: `HostTerminal.LinkSilent`,
from the silence watchdog below. It means the same thing to a caller - the link is gone - and the
socket is closed beside it.

### A link that falls silent is closed, once it has proved it talks

Issue #228. A serial-TCP bridge (ESP3D and the like) that loses power or Wi-Fi sends no FIN and no
RST, so the socket stayed open for ever: the machine read as linked, a job as running, and an
emergency stop was written into nothing. Nothing else noticed - `ConnectionLifecycle` has only a
busy timeout, and `SdStatusPoll`'s `M27` every 3 s is written into the dead socket without error
and simply never answered; no layer times out an unanswered block.

`TerminalManager` now dials with `SO_KEEPALIVE` and `CONNECT_TIMEOUT_MILLIS`
(`p3d.terminal.connect-timeout`, 5 s - netty's default is 30 s per attempt). Keepalive is the OS
backstop and not the detector: its first probe waits for the OS idle time, two hours by default.

The detector is `HostTerminal`'s **silence watchdog** (`p3d.terminal.silence-limit`, 15 s; zero
turns it off). Four things a caller depends on:

- **It is armed only once the link has proved it is self-clocking**: `Cap:AUTOREPORT_TEMP:1` in
  this session's `M115` answer *and* a `BareTemperatureRs` actually arriving after it - the
  `M155 S1` heartbeat `PrinterState.onOnline` asks every machine for. Before that, silence proves
  nothing and nothing is timed. Two alternatives were rejected. *"Something is in flight"*: an `ok`
  is owed only when the slowest block ends - `G4 P60000`, `M400` behind a long move, an autotune -
  and nothing at this layer bounds that. *A probe `M105` before dropping*: it is a block, so it
  waits behind a full planner like any other and needs a window slot a wedged session does not
  have; unframed, its `ok` is credit this host never spent (the emergency lane's narrowness, below,
  is the same argument). The `Cap:` half is what keeps an `M109`'s progress lines - bare
  temperatures from a firmware with no auto-report - from arming it and then firing when the
  heating ends.
- **Every chunk the socket delivers restarts the timer**, before framing: a partial line or one no
  decoder claims is the printer talking. It is `Flux.timeout` on the raw inbound, each timer
  `supervised.asMono().then(Mono.delay(limit))`, so there is no hand-written subscriber and no timer
  at all until the arm.
- **On firing, both halves end with `LinkSilent` and then the socket is closed - in that order.**
  The outbound's error is parked for `CommandProcessor`'s drain loop (`fail`), because an `onError`
  from the timer's thread could overlap an `onNext` there (rule 1.3), and the drain loop schedules
  the close only after signalling it. Measured in `:app` with the close first: it completed
  reactor-netty's send, `PrinterReactor`'s `Mono.zip` of the two halves completed empty ahead of the
  bus error, and the drop was announced as "the machine closed the connection".
  `aSupervisedLinkThatFallsSilentIsClosedAfterTheLimit` pins the order. The close runs on
  `boundedElastic`, because `closeAfterFlush` may wait its `CLOSE_BUDGET` and the timer's thread is
  a non-blocking one. Cancelling a reactor-netty receive does not close the channel, so without
  the close a session whose redial kept failing would hold the dead socket until the process ended.
  `PrinterReactor`'s retry chain then sees an ordinary dropped link: `CONNECTING`, backoff, redial.
- **A stop takes its timer with it.** `stop()` cancels the inbound, which cancels the timeout
  operator and its pending delay - one close, the stop's own.

The accepted cost: an operator who sends `M155 S0` mid-session on a supervised link is dropped after
the limit, and the redial's handshake turns the report back on. Fifteen seconds is **chosen, not
measured** - fifteen missed reports at 1 Hz, against Wi-Fi hiccups TCP would have ridden out, each
of which would otherwise cost a host-streamed print. `HostTerminalSilenceTest` pins all of it on a
`VirtualTimeScheduler`; `SilentLinkIntegrationTest` in `:app` is the end-to-end case against a
`MockPrinter` that freezes with its socket open. The `:app` test context runs the limit at 3 s and
it costs nothing there: the mock has no clock and never auto-reports unless a test pushes a line,
so nothing else in the suite ever arms it.

Measured end to end on 2026-12-31: `:app:bootRun` with the production 15 s, against MarlinSim on
`localhost:8099` behind a scratch TCP proxy that could stop forwarding with both sockets open and
refuse new connections (a bridge that lost power). Armed 1 s after `IDLE`; last line received
`00:04:59.829`, link closed `00:05:14.831` (15.002 s), `CONNECTING` with reason *the printer has said
nothing for 15 s ...*, four refused redials, `OFFLINE` at `00:05:35` when `ConnectionPolicy` ran out;
unfrozen, a Connect reached `IDLE` again. A dial to the unroutable `10.255.255.1` failed
`ConnectTimeoutException ... after 5000 ms`. And the quiet case met by accident: the first session
of that run found the simulator still auto-reporting from an earlier client and never answering
`M110` - no `Cap:` lines, so nothing armed, and it sat at `ONLINE` as before this change.

### A reply reaches the subscriber whenever it subscribed, and whatever thread published it

Two things a caller may rely on, and neither used to hold:

- **The bus holds a backlog of `HostTerminal.BACKLOG` (256) replies for a subscriber that is not
  there yet.** `start()` begins reading the socket as a side effect of being called, and a caller
  cannot subscribe `messageFlux()` any earlier than that - `start()` is the call that builds the
  two halves. So the gap is the caller's by construction and the transport covers it. The sink was
  `replay().latest()`, a history of **one**: measured, six replies emitted with nothing attached
  arrive as one. `M115` answers with `FIRMWARE_NAME:`, five `Cap:` lines and an `ok`, so the whole
  opening exchange of a session fitted in that hole.
- **Two threads publishing at once lose nothing.** Every emission goes through one drain loop -
  `HostTerminal.drainBus()`, the same atomics-plus-drain-loop as everything else here - and the
  sink is only ever touched by the thread inside it.

The second one is the trap, because the code that had it looked careful. A **safe** `Sinks`
answers a concurrent emitter with `FAIL_NON_SERIALIZED`, and checking the result is not handling
it: `emit` logged the failure and dropped the reply. Measured, two threads into a safe sink:
**26,640 of 40,000 emissions refused**. It needs two threads genuinely running at once, so it
reproduces on a loaded CI runner and never in a single-threaded unit test - and the two threads
are real and named in this file already: a decoded reply off the netty inbound loop, and a
`BlockAcknowledged` released inside the send window's drain loop, which runs on whoever got there
first.

A terminal signal goes through the same queue, so it is the **last** thing on the bus rather than
something that can overtake a reply still waiting to go out, or be refused by a collision and leave
a bus that never ends.

**Do not replace this with a contract on the caller.** "Subscribe to `messageFlux()` before calling
`start()`" is an invariant nothing can enforce and the compiler cannot see, and the test suite
agreed with the bug for exactly that reason: every test in `HostTerminalTest` but the three named
below subscribes the bus before `start()`, which no caller can do.

### A binary transfer is a third writer on the same wire

`HostTerminal.binaryTransfer(String cardName, byte[] data, Mono<Void> cancel)` returns a cold
`Flux<Long>` that drives Marlin's Binary Protocol - `:gcode`'s `MbpSendWindow` and `MbpTransfer`
state machines, with the clock and the thread discipline they deliberately do not have, in
`MbpTransferDriver`. Eight things callers depend on:

- **The outbound carries `byte[]`, not `String`.** `CommandProcessor implements
  Processor<String, byte[]>`, `write0` encodes `US_ASCII` itself, and `TerminalManager` uses
  `sendByteArray`. A packet starts `AD B5`, and `sendString` encodes UTF-8 - every byte above `0x7F`
  becomes two. A `String` abused as a byte holder is an invariant no compiler and no `trim()`
  respects, so the boundary carries bytes and the ASCII encoding happens in the one place that
  writes. `HostTerminal.hex(byte[])` is what the traffic log shows.

- **Every packet goes out followed by one `\n` that is not part of it** (`writeRaw0`), and the
  traffic log shows the packet without it. A printer behind a Wi-Fi bridge is reached through a line
  buffer: ESP3D's telnet server forwards to the UART only on `\n` or after 1500 ms of silence
  (`TIMEOUT_TELNET_FLUSH`), and Marlin abandons a packet whose next byte is 500 ms late
  (`packet_max_wait`). Measured 2026-11-17 on ESP3D 3.0.0.8b1 in front of Marlin bugfix-2.1.x:
  without it SYNC and QUERY answered only after 1.5 s, and FILE OPEN - length byte `0A` - was
  forwarded as `AD B5 01 11 0A`, answered `Datastream timeout` / `rs1`, and every resend was cut at
  the same byte, so no transfer got past opening the file; with it each packet is acknowledged in
  10-20 ms. The firmware drops the byte unread: between packets `BinaryStream` sits in `PACKET_WAIT`,
  which hunts `AD B5` with a two-byte window and has no timeout, and a `\n` that lands after the
  CONTROL CLOSE is an empty ASCII line. MarlinSim is a plain socket, so only a bridged printer shows
  any of this. `everyPacketIsFollowedByANewlineThatFlushesALineBufferedBridge` pins it.

- **The progress `Long` is the cumulative count of payload bytes the firmware has acknowledged** -
  `MbpTransfer.bytesWritten` after each accepted block, one per block. Not a percentage and not a
  delta. It jumps to the file's full size on the final block, which is what makes 100% exact, and
  `:backend:core` keeps exactly this for the ASCII path so it maps straight on. **An empty file
  reports nothing and completes**, because there is no block to acknowledge. The readings are
  buffered and the transfer never waits on the subscriber's demand for them: the firmware times a
  silent stream out in ten seconds, so a packet held for a slow progress subscriber would fail the
  transfer.

- **The caller holds the wire exclusively, and it cannot be arranged from here.**
  `PublisherQueue.addExclusivePublisher(Priority.REALTIME, …)` with a source that emits `M28 B1` and
  then stays alive emitting nothing until the flux ends - a `Mono.just("M28 B1")` *completes*,
  releases the exclusivity, and lets another source write an ASCII line into the middle of a packet
  the firmware is mid-header on. **No mode gate was added to `canProcess()` for this**: the queue
  already provides the exclusion and a second mechanism would be two half-mechanisms. (The transient
  `rawPackets` term in `canProcess()` is a different thing and stays - it keeps an ASCII block from
  being pulled while a packet is parked.)

- **The `M28 B1` is the caller's to send, as an ordinary numbered block.** Its `ok N4 P15 B3` is
  ASCII window credit like any other. The driver cannot send it: there is no path from here into the
  send window, and an unnumbered copy poked at the wire would be credit the window never counted.

- **Nothing is written until `BinaryModeSwitched` arrives.** Marlin reads serial into a command
  queue and executes `M28 B1` later, out of that queue; bytes written in between are eaten by the
  *ASCII* reader and become garbage commands. `echo:Switching to Binary Protocol` is written from
  the execution stage, so it is the one signal the mode really changed - and measured, it arrives
  *before* the `ok`, which is why waiting on it beats waiting on the `ok`. The wait is timed, so an
  incapable printer fails rather than hangs.

- **A cancellation completes; it does not error.** `cancel` firing drives `MbpTransfer.abort`, which
  still leaves binary mode through a `CONTROL CLOSE` and then *completes*. The caller tells cancelled
  from failed with a flag it set before firing `cancel`, exactly as the ASCII path does; an
  `onError` would show the operator a failure when they asked for a stop. Any other give-up is an
  `MbpTransferDriver.Failed` carrying `MbpTransfer.reason` **verbatim** - `:gcode`'s reason strings
  are the diagnosis, and no resynchronise-and-retry is added on top of `MbpTransfer`'s documented
  decision not to.

- **`messageFlux()` does not carry `MbpRs`.** A packet-stream reply is protocol traffic the transport
  owns, like an advanced `ok` or a `Resend:`; an `MbpOk` published as a reply would read as an
  acknowledgement of something it has nothing to do with. Everything else a transfer produces does
  reach the bus - measured mid-transfer: `echo:SD card ok`, `echo:Now fresh file:`,
  `Writing to file:`, `//action:notification`, `echo:SD card released`.

**The decoder order is mode-gated, and the order is forced.** `ReplyFlux.claim` tries
`MbpRsDecoder` first while `HostTerminal.binaryMode` is on, then `MarlinRsDecoder` for whatever it
declines. `rs<n>` is a line of **both** protocols: `MarlinRsDecoder.decode("rs7")` answers
`ResendRs(lineNumber = 7)`, a base-protocol *line* resend, while in binary mode `rs7` is a *packet*
resend, and nothing in the text distinguishes them - only the host knows which mode it put the
printer in. `:gcode` keeps the two registries apart for exactly this reason
(`MbpRsTest$NotInTheMainRegistry` pins it); registering both would give one line two claimants.

Without the gate a packet resend reaches the ASCII send window, matches nothing it holds, triggers
`CommandProcessor.resynchronise`, restarts the line numbering and publishes a `BlocksAbandoned` -
**a healthy ASCII session destroyed over a reply that was never about it.**
`aPacketResendInBinaryModeLeavesTheAsciiSessionAlone` is that test, and removing the gate also
breaks two others.

The flag is **set eagerly** (before `M28 B1`'s `ok` could arrive) and **cleared lazily** (after the
`CONTROL CLOSE`'s `ok`), and both are safe for one measured reason: `MbpRsDecoder` claims
`ok<digits>` only - `MbpOk.decode("ok P15 B3")` declines, `digitsEnd` hitting a blank right after
`ok` - and Marlin writes its numbered ASCII acknowledgement `ok N4 P15 B3`, never `ok3`. So an ASCII
`ok` crossing the boundary either way falls through to `MarlinRsDecoder` and still credits the ASCII
window. `MbpTransferProbe` measured that exact ordering: the `ok N4 P15 B3` for `M28 B1` arrived
*after* the echo and after the host had already written its `SYNC` packet.

**Two measured numbers and two chosen ones.**

| | value | |
|---|---|---|
| the firmware's payload buffer | **96 bytes**, not the stock 512 | measured, `<< ss1,96,0.1.0` |
| the sync id across sessions | **not reset** by connecting or by `M28 B1` | measured: `ss1`, `ss8`, `ss0`, then `ss15`, `ss22`, `ss29` on consecutive runs |
| reply timeout | 2000 ms | **chosen** |
| attempts per packet | 5, the first transmission included | **chosen** |

The 96 is what forces the construction order: `MbpTransfer` reads `MbpSendWindow.blockSize` *at
construction* and `MbpSendWindow.on(MbpStreamSync)` is what clamps it, so the sequence is
`SYNC` -> `ss` -> `new MbpTransfer(...)` -> `start()`. Build the transfer first and it slices
512-byte blocks and `window.send` throws
`payload of 512 bytes exceeds the negotiated block size of 96` on the first write;
`theFirmwaresBufferSizeIsAdoptedFromTheHandshake` is the test that catches it, and it does fail when
the order is reversed. The sync id being session-sticky is why it must be adopted from the `ss`
rather than assumed to be zero.

The two chosen numbers are **not** measurements - every reply in the capture came back inside a 1.2 s
read window. What fixes them is the firmware, which times a stuck transfer out itself after ten
seconds (`:gcode`'s `MbpTransferBusy` javadoc), so 5 x 2 s lines the host's budget up with the
firmware's rather than fighting it. Both are constructor arguments on `MbpTransferDriver`, and the
`Scheduler` is too - which is what lets `anUnansweredPacketIsSentAgainAndThenGivenUpOn` drive the
timeout on a `VirtualTimeScheduler` instead of waiting ten real seconds.

**And it is a third drain loop, not a third pipeline.** `MbpSendWindow` and `MbpTransfer` are
portable Kotlin with no atomics and are explicitly not thread-safe - the same contract as
`GSendWindow`, for the same reason: they port to C. Three threads arrive at the driver (a reply on
the netty inbound loop, the retry timeout on a scheduler thread, a cancellation on a caller's
thread); all three park an intent and run the loop, and only the thread inside it touches the state
machines, the timer, or `CommandProcessor.writeRaw`. The `AtomicInteger` guard carries the
happens-before their plain fields need. `writeRaw` then parks the packet for the *other* drain loop,
so the driver never writes to a socket either.

A throw out of `:gcode` is contained in that loop rather than let out. `:gcode` answers a bad
*reply* with a value and throws only on a call the driver got wrong (a payload wider than the
negotiated block, which is exactly what the construction-order bug produces); letting it unwind
would go through the netty inbound subscriber and take the whole session's reply stream with it.

### Closing the socket does not throw away what was written

`stop()` may not discard a block `write0` already handed over. That is a guarantee about *ordering*
and the transport is the only layer that can make it, because the gap it covers is invisible from
anywhere else: **a write returns two event-loop tasks short of the wire.**

```
CommandProcessor.write0 -> MonoSendMany.onNext : queue.offer(bytes); eventLoop.execute(run)
[event loop] run        -> ctx.write(bytes)    : into the outbound buffer, NOT flushed -
                                                 reactor-netty's default send predicate is b->false;
                                                 then eventLoop.execute(asyncFlush)
[event loop] asyncFlush -> ctx.flush()         : the bytes reach the socket
```

A `Connection.dispose()` landing between `run` and `asyncFlush` closes the channel, and
`AbstractChannel.close` fails everything still unflushed. **The bytes are dropped in silence** - no
error reaches the writer, whose `onNext` returned long ago, and nothing on the bus says so either.

**And closing is not the only teardown step that can discard it.** `SendManyInner` answers a
*cancel* by clearing its queue, so a `run` that has not executed yet finds the subscription
cancelled, drops the bytes and never writes them - and `PrinterReactor.disconnect` cancels the
outbound, because the live session's `Mono.zip(events, gCode)` hangs off the dial chain it disposes.
Queueing the close behind the cancel cannot help: the discard happens *inside* the very `run` the
close is queued behind.

`TerminalManager.closeAfterFlush` is how both are kept: the close is an event-loop task that flushes
and then disposes, **and it waits for that task**. Waiting is the half that queueing alone cannot do
- once it returns, the loop has run everything queued before it, the bytes are on the socket and the
channel is shut, so a cancel afterwards has an empty queue to discard. `disconnect()` is ordered
`terminal.stop()` first and `attempts.dispose()` second for exactly that reason. Submitting rather
than closing inline matters even when the caller *is* the event loop - an inline `close()` from
inside an inbound callback would jump a `run` still queued behind it - and that caller skips the
wait, since it would deadlock on itself and is ahead of nothing it queued.

**The wait is a lifecycle call waiting for two queued tasks, not pipeline code blocking.** The
callers are `PrinterReactor`'s own per-printer thread and the farm's shutdown thread, both of which
already block. `CLOSE_BUDGET` is one second: a loop that cannot run two tasks in that is wedged, and
a wedged loop will not deliver the bytes however long it is given.

Measured (Windows, reactor-netty 1.3.7, 2026-11-17):

| | lost |
|---|---|
| write, then `dispose()` on the next line | **39/40** |
| the same with 1-2 scheduler hops between, as the disconnect really has | **40/40**, **38/40** |
| through the `TerminalManager -> HostTerminal` stack over a loopback socket | **6/20** -> **0/60** |
| write, then *cancel*, then close - the `disconnect()` order | **18-20/20**; **20/20** with the loop parked |
| write, then close, then cancel - the order now | **0/20** |

That was issue #129: `HandshakeIntegrationTest` on CI received `[]` where it expected a session's
two off-switches. The first fix (queue the close behind the write) moved the failure to
`GracefulShutdownIntegrationTest` with the same `[]`, which is how the second hole was found - one
symptom, two causes, and fixing either alone leaves a flake.

Two things not to conclude from it. **`PublisherQueue.addPublisher`'s `Mono` is still not a flush
signal** - it means "the source is exhausted", and a caller that reads it as "on the wire" is wrong
again the moment a second thread is inside the drain loop. And **no timeout fixes this**: the
answer is an ordering, not a duration, which is why `PrinterReactor.GOODBYE_BUDGET` stayed at one
second and only its reasoning was corrected.

A test for this needs a **real socket** - a `Sinks` wire has no netty in it and cannot have the
defect - and must **force the interleaving**: `TerminalManagerCloseTest` parks the channel's event
loop so the write, the close and the cancel are all queued behind it, and each of its two race
tests fails every run without its half of the fix.

### A console sees the wire, and it is a consumer rather than a flux

`HostTerminal.observeTraffic(Consumer<TerminalTraffic>)` reports **every line that crossed the
wire, in both directions**, as the raw text with the decode as an *annotation*
(`decodedAs` = the decoded reply's simple class name, or null). It is the console's stream and it is
deliberately not a view of `messageFlux()`. Censused by `TerminalConsoleProbe` against MarlinSim
(Marlin bugfix-2.1.x) on `localhost:8099`, 2026-11-18, over 106 received lines:

| | lines | |
|---|---|---|
| UNCLAIMED | **10** | the whole boot banner - `decode` drops these, nothing reaches a subscriber |
| RENDERABLE from the decoded event | 81 | |
| LOSSY - `encode()` is not the line | 3 | `echo: Last Updated:` re-encodes as `echo:Last Updated:` |
| CONSUMED as flow control | **12** | every `ok P15 B3`, withheld from the bus on purpose |

**25 of 106 cannot be rendered from a decoded reply**, and the outbound direction has no
subscriber-visible form at all - which is the whole argument for carrying raw lines.

Six things a caller depends on:

- **A consumer, not a second `Sinks`.** The sink has to outlive a redial - a new `HostTerminal` is
  built on every reconnect - so `PrinterReactor` in `:backend:core` owns it and its lifecycle, and
  this class's subscriber-facing surface stays one flux. The field is `volatile` for the same reason
  `binaryMode` is: set on the aggregate's thread before `start()` is subscribed, read from the netty
  inbound loop and from whichever thread is in a drain loop, and a reference write is atomic.
- **Three report sites, all through the one `outbox` and `drainBus()`**, so one drain loop
  serialises them and **no new concurrency enters the class**: `CommandProcessor.write0` (the framed
  block, `decodedAs` null), `CommandProcessor.writeRaw0` (`hex(packet)`, since a packet has no
  printable form), and `ReplyFlux.decode`. `ReplyFlux` is `static` and cannot reach the drain loop,
  so the callback is a constructor argument - a consumer and not a copy of the observer, for the
  same reason `binaryMode` is a `BooleanSupplier`: it changes under a live subscription.
- **A received line is reported before the early return that drops it.** That is the half that
  recovers the ten UNCLAIMED lines, and `decode` has three `return`s the report must precede.
- **`decodedAs` is a property of the line, not of what the line produced.** `claim(line)` is
  evaluated **once**, up front, and the existing control flow then uses that value - the registry
  was inverted so a line is read once. So `End file list` reads as `SdFileListEnd` and never as the
  `SdFileList` that line assembles, and a listing entry (`TEST.GCO 47`) reads as null, which is
  honest: it was never a claimable reply. A console annotates the text in front of the operator.
- **A traffic item is not gated on `busEnded`.** The reply bus ending is the inbound half dying; the
  console's stream is not the reply bus, and the last lines of a session are the ones an operator is
  looking at when something went wrong. `publish` routes a traffic item ahead of that check, which
  is the one place the asymmetry with the lines above it needs a comment.
- **`SENT` is the framed block**, `N12 M105*31` and not what the operator typed: the `N` field and
  the checksum are the send window's, and a console showing what was asked for rather than what
  happened would hide exactly the fault that lives in those two fields. An outbound block has
  `decodedAs` null - it is not a reply and there is nothing to decode it as.

An observer must not block or throw: it sits on the path a block takes to the wire, and a throw out
of the drain loop would leave `emitting` non-zero and wedge the reply bus for the rest of the
session - so `publish` catches a `RuntimeException` from it and logs. `HostTerminalTrafficTest` is
the proof, and each of its tests asserts the **pair**: the line is reported *and* what reaches
`messageFlux()` is unchanged, which is what keeps this from becoming a second copy of the bus.

## The layering rule

| Layer | Where | May depend on |
|---|---|---|
| **Portable core** | `:gcode` `code/core/**` | nothing but the Kotlin stdlib - see `low-level-protocol-dev` |
| **Protocol edge** | `:gcode` `marlin/**`, `protocol/**` | the core, and nothing else - no backend module |
| **Transport** | `:backend:terminal` - this skill | the two above, Reactor, reactor-netty, Lombok, SLF4J |
| **Application** | `:backend:api`, `:app` | anything |

**The transport may use `:gcode`; `:gcode` may never use the transport.** The dependency is
one-way in `build.gradle` and must stay that way: the core's whole claim is that it ports to JS/TS,
C and Rust, and nothing that imports Reactor ports anywhere.

## IMPORTANT - one parser, one model, and this module propagates it

A firmware reply is decoded **once**, by `MarlinRsDecoder`, in `ReplyFlux`. From there the transport
routes typed `GRs` values and never looks at the text again.

**Do not add a transport-local reply type.** If a line needs reading that `GRs` cannot express, the
change belongs in `:gcode`'s `protocol/` or `marlin/event/`, where the corpus and ~170 tests are -
not here.

**And `GRs` is what leaves this module.** `messageFlux()` carries the decoded reply itself. There
used to be a `ReplyEvents` bridge here turning each one into an `api.msg` record - `TemperatureRs`
into `TemperatureReported`, nullable `BigDecimal` into zero-filled `double` - and that whole
parallel model is deleted. The dependency rule is `backend -> terminal -> gcode`, and this module
is the "propagate" in it: a Marlin farm has no use for a second vocabulary for what a Marlin said,
and the translation only ever lost information (an absent target and a target of zero arrived
identical).

What has *not* changed is the direction of the dependency, which is the thing that matters:

| | models | because |
|---|---|---|
| `:gcode` `GRs` | what the wire can say: seven sensor kinds, a map of hotends, nullable targets, `BigDecimal` | it is what a printer sends, and the module must port to JS, C and Rust |
| `api.msg` | only what no firmware has a word for: a connection moving, a block acknowledged | it is about the host, and `:gcode` could not state it |

`GRs` must never implement an `api` type to make this work. It did once - `GRs extended GEvent`,
`OkRs extended OKReceivedEvent` - which made the one module that depends on nothing depend on the
application's vocabulary. Publishing it *as* `GRs` is what makes the bridge unnecessary rather than
inverted.

So: **route on `GRs` inside, publish `GRs` outside.** The send window still matches `OkRs<?>`,
`BusyRs<?>` and `ResendRs`; everything else goes on the bus as itself, and a line no decoder claims
is dropped at `ReplyFlux` with a `#traffic` debug line.

**One answer, one value on the bus - including the answers that span several lines.** A stage after
`.handle(this::decode)` - `ReplyFlux.accumulate`, reached through `concatMapIterable` (see *An answer
that is a block of lines arrives as one value* above for why that operator and not a second `handle`
- the `SynchronousSink`/one-emission-per-input reasoning is the same here) - folds an `M119` endstop
report, an `M503`/`M92` settings burst and an `M115` capability block into one `EndstopReport` /
`SettingsReport` / `CapabilitiesReport` each, through `:gcode`'s `EndstopReportReader`,
`SettingsReportReader` and `CapabilitiesReportReader` - **one shared stage, not three**, since the
three readers' `offer` methods type-check against disjoint `GRs` subtypes and a decoded reply can
only ever be one of them. Same problem `SdFileListReader` solves for `M20`, different cut: a listing
has a terminator line and these three have none, so the scope for each is **membership of its own
family**, ended by the first reply that is not a member of whichever one is open, and a burst a dead
socket interrupts is lost the same way an interrupted `SdFileList` is. Family scoping is measured,
not assumed, and twice over: `MultilineInterleaveProbe`, 2026-11-19, MarlinSim on `localhost:8099`,
with `M155 S1` ticking throughout, found the `M119`/`M503` report's lines and its `ok P15 B3` all at
22ms, the auto-report ticks at 0ms and 691ms, nothing inside either answer; and
`CapabilitiesInterleaveProbe` as above. The generic rule ("accumulate everything until `ok`") was
rejected for this transport and stays rejected: a `busy:` notice or a `Done printing file` really
does land between an unrelated command and *its* `ok`.

This module ran a second parser (`terminal.msg.Replay`) until it was deleted, and the cost is worth
remembering, because every item was invisible until something was measured against a real printer:

- its advanced-`ok` pattern read `ok P15 B3 N100`, line number **last**, while Marlin writes it
  **first**. `HostTerminalTest` pinned the wrong form, so the suite agreed with the bug.
- it claimed bare `busy:` only, so Marlin's `echo:busy: processing` fell through to a plain message
  and `onBusy` never fired - the send window was never told the printer had stalled.
- it parsed line numbers with `Integer.parseInt`, throwing on malformed input arriving off a serial
  link, where `:gcode`'s rule is that errors are values.
- `PrinterReactor` one layer up was decoding the same line a *second* time with `MarlinRsDecoder`,
  so every reply was read by two parsers that disagreed.

Route on the **family interfaces** - `OkRs<?>`, `BusyRs<?>` - rather than on concrete classes. That
is what they are for: `SimpleBusyRs` and `BusyNotice` are one notice in two spellings, and a reply
type added to `:gcode` under an existing interface then arrives here already routed.

## Reactive Streams rules this module must obey

These are the parts of the specification the hand-written classes are responsible for. Each one is
listed because the current code either depends on it or breaks it.

### Never signal after a terminal signal

`onComplete` and `onError` are final. `PublisherQueue` has that flag now: `terminate` sets it before signalling and every path reads it,
so a source that completes or fails after a cancel reaches nobody. It used to signal `onError` and
*then* hand the failed source's demand on, which is an `onNext` after a terminal event - and it did
not fire only because the cancel one line above had already zeroed the count it passed.

### Never call `onNext` without demand

`PublisherQueue` counts what it handed each source and drops what comes back over that, rather than
forwarding it. It used to forward straight to `subscriber.onNext(t)` with no check, which happened
to work because every producer was request-driven and was guaranteed by nothing.

### `request(n)` must be safe to call from any thread, and `n <= 0` is an error

Demand accounting is one consistent mechanism, never half of one. In `CommandProcessor` that
mechanism is **atomics plus a drain loop**, and both halves are needed:

- `Requested` is an `AtomicLong` behind compare-and-set, with `Operators.addCap` for the saturating
  add. It was a plain `long` read-modify-written from `request`, `onNext`, `handleBackpressure` and
  `cancel` - four methods, at least two threads - and `sentWithoutAck` was a `volatile int` doing
  `+= 1` on the producer thread and `--` on the netty inbound thread. `volatile` publishes a write;
  it does not make a read-modify-write atomic.
- `processRequest()` is a `wip` drain loop. Atomic counters make each one safe on its own; they do
  not make `canProcess() -> inc/dec -> subscription.request(n)` one step, and two threads that each
  read the same room will each claim it.

`PublisherQueue` is the same mechanism now - a `PriorityBlockingQueue` behind a `wip` drain loop -
and it got there by the same route. Half-synchronising it (a `synchronized` request path, unguarded
signal paths, a `PriorityQueue` that is not thread-safe) was correct only while nothing raced, and
the case this class exists for is precisely the race: preempting a running print means
`addPublisher` on a request thread while the netty loop is draining.

### A `Subscription` may arrive before or after the first `request`

`PublisherDescr` buffers the demand and replays it in `onSubscribe` now. It used to call
`subscribe()` and then `subscription.request(n)` on the next line, which works only while every
upstream calls `onSubscribe` synchronously from inside `subscribe`.

**Every Reactor operator tried does** - `publishOn`, `delaySubscription` and `Mono.fromFuture` all
hand over a subscription immediately and defer only the values - so the test for it needed a
publisher written to defer it. That is worth knowing before dismissing this class of bug as
theoretical: the specification allows late `onSubscribe`, a hand-written publisher may well do it,
and a subscriber that assumes otherwise is correct only by the grace of its sources.

### Cancellation must be idempotent and must not resurrect the stream

`HostTerminal.stop()` cancels both halves and then disposes the connection. All three are needed
and the third is the one that is easy to leave out: cancelling a `Subscription` does not close a
socket, and `CommandProcessor.cancel` used to paper over that by answering a cancel with
`subscriber.onComplete()` - a terminal signal from a cancel path, which also completed
`reactor-netty`'s outbound and so happened to end the session.

**Removing the violation without replacing what it was accidentally doing leaks the connection.**
That is not hypothetical: a disconnect reported `OFFLINE`, sent its `M155 S0`, and left the socket
`Established` on the printer. `TerminalManager` passes `conn::dispose` in now. The rule to take
from it: when a wrong mechanism is also load-bearing, find out what it was holding up before
taking it away.

### Checking what `tryEmit*` returns is not the same as handling it

`Sinks.tryEmitNext` returns an `EmitResult` and **fails silently when it is not `OK`**, so every
call here branches on the result. That is the easy half, and `HostTerminal` passed it while losing
replies: a `FAIL_NON_SERIALIZED` answered with `log.warn` is a *checked* drop, and the message on
the wire is just as gone as it would have been with the result discarded. Ask what the failure
means before deciding what to do with it:

| result | what it means | what to do |
|---|---|---|
| `FAIL_NON_SERIALIZED` | another thread is emitting right now | **retry, do not drop.** Nothing is wrong except the timing |
| `FAIL_OVERFLOW` | the subscriber is too slow for the backlog | drop and say so - something real is wrong |
| `FAIL_TERMINATED` | the bus has already ended | drop quietly; this is the normal end of a session |
| `FAIL_ZERO_SUBSCRIBER` | only a `directBestEffort`/`directAllOrNothing` sink says this | choose a buffering sink instead |

The retry must not be `emitNext(..., EmitFailureHandler.busyLooping(...))`: that busy-waits on the
netty inbound loop and throws when the wait runs out, which is the wrong answer twice over.
`HostTerminal.drainBus()` is the shape to copy - park the value and let whichever thread holds the
loop publish it - and because it is the only path to the sink, `FAIL_NON_SERIALIZED` is now
unreachable there.

### `Sinks.unsafe()` means you promise external serialisation

`replays` was `Sinks.unsafe().many().replay().latest()`, which opts out of the serialisation the
safe variant does for you and is correct only while every emission comes from one thread. That held
while emissions came from `ReplaySubscriber.onNext` and the `onOk` it calls - both the netty event
loop. `BlockAcknowledged` broke it, because a block is released inside the drain loop and the drain
loop runs on whichever thread got there first.

**It is the safe sink now**, and what that bought was a *report* of the collision rather than a
silent one - it never stopped the reply being lost, because the safe sink's answer to a collision is
to refuse the emission. The serialisation the unsafe sink asked for is real work and it had to be
written: `drainBus()`. Two lessons, and the second is the one that was missed for a whole release:
an unsafe sink is a promise about threads, so adding an emitter means re-checking the promise; and
a safe sink does not keep that promise for you, it only tells you when you broke it.

## Patterns that work here

### Frame lines on the wire with a stateful buffer, not `flatMap` over characters

`ReplyFlux.frame` is a stateful buffer over the incoming chunks: it appends each chunk to a kept
`StringBuilder`, cuts at every `\n` it finds, and leaves whatever did not end in one for the next
call. `concatMapIterable(this::frame)` turns what it returns back into individual lines, in order -
the operator `accumulate` already used downstream for the same reason, and the deliberate
replacement for `flatMap`. The two properties any framing stage here owes are both pinned by
`ReplyFluxFramingTest`: a reply split across TCP reads is rejoined
(`aLineSplitAcrossTwoReadsIsRejoined`), and a chunk holding several replies yields several
(`aChunkHoldingSeveralRepliesYieldsThemAllInOrder`).

**This replaced `flatMap(s -> Flux.fromStream(s.chars()...)).bufferUntil("\n"::equals)`**, which
boxed every character of every reply into its own `String` and pushed it through an inner `Flux` -
the hot path doing that per byte - and which was the wrong operator besides: `flatMap` does not
preserve order across inner publishers, so two chunks in flight could in principle interleave their
characters and frame nonsense lines. It never did, by two accidents of the pipeline around it
rather than anything the operator itself promised: (1) the source is one netty channel-read thread,
so a chunk's `onNext` had returned before the next one started, and (2) nothing between the socket
and `ReplaySubscriber` bounded demand below unbounded, until issue #144 found that `accumulate`'s
own prefetch (`concatMapIterable`'s `Queues.XS_BUFFER_SIZE`, 32) had quietly become exactly the
"operator with a prefetch" this note used to warn about - safe only because the fold is fully
synchronous and replenishes its demand inside the same `onNext`, never leaving an inner
half-drained (`ReplyFluxCapabilitiesTest#framingSurvivesTheFoldBothAcrossAReadAndWithinOne`).

**`frame` needs neither accident**, by issue #149: it has no inner publisher at all, so a chunk is
sliced in the one call that received it and there is nothing left to interleave regardless of what
bounds demand downstream. `ReplyFluxFramingTest#orderSurvivesManyRepliesCutAtArbitraryChunkBoundaries`
is the test that would notice if that stopped being true - 300 replies cut at chunk boundaries from
1 to 40 characters wide, nowhere near a line boundary, framed whole and in order.

**It also no longer `.trim()`s the assembled line.** `.trim()` stripped the leading two-space
indent `SettingsValue`'s unprefixed shape - what `M503 S0` and a bare `M92` read-back answer in -
uses as its whole decode guard, so both were silently dropped (logged `<- (unread)`) and never
reached the bus; see the (now-fixed) debt entry below. `stripTrailing()` removes the line
terminator and nothing in front of it, which is what both shapes of `M503` and every other decoder
on this wire have always been handed to work with.

### Keep blocking out of the pipeline

No `block()`, `blockFirst()`, `toIterable()`, `Thread.sleep`, or synchronous socket reads in
anything that runs on an event loop. The probes under `src/test` are the exception - they are
`main()` programs driving a real printer, not pipeline code.

### Log traffic on its own logger

`HostTerminal` keeps `TRAFFIC_LOGGER` (`...HostTerminal#traffic`) separate from the class logger so
that wire bytes can be turned on without the rest. Put `-> ` and `<- ` lines there, nothing else.
`TerminalManager` currently has three `System.out.println` calls in its `doOn*` hooks and a
`printStackTrace` in the fourth: those are debris, and new ones are not acceptable.

### Logging costs nothing per block at INFO

Issue #235: a print used to log several INFO lines per block, each with a `String.format`'d window
report built whatever the level - measured, 206 INFO lines for a 50-block print against 26 for a
5-block one, and 175 eagerly formatted arguments across the two. The rules now:

- **Per-block, per-`ok`, per-reply and per-request lines are TRACE or DEBUG**; once-per-stream
  lifecycle lines are DEBUG. INFO is for what happens once a session or once a transfer, and for the
  rare anomaly (`ok N.. released .. blocks - .. acknowledgement(s) were lost`).
- **An argument that costs formatting is lazy, through the SLF4J 2 fluent API** -
  `log.atTrace().setMessage(..).addArgument(report).log()`, `addArgument(ok::encode)`,
  `setCause(t)` for a throwable. No `isXxxEnabled()` guards; one idiom in the file. A plain object
  argument (`log.debug("-> {}", block)`) is already lazy and stays a parameterised call.
- **WARN stays WARN** for a `Resend:` replay, a resynchronisation, a refused send and a source error
  - their report is lazy too, it just happens to be wanted.
- **`#traffic` is the wire log**, DEBUG, one line per wire line, and is not part of this rule.

`HostTerminalLoggingTest` is the guard: a Logback `TurboFilter` (consulted before the level check,
so it sees an eager call's built arguments even when the line is off) proves no call was handed a
pre-formatted report or a pre-encoded `ok`, and the INFO+ count must not grow from 5 blocks to 50.

### Prefer an operator to a hand-written Subscriber

Every hand-rolled `Subscriber` is another copy of the rules above. If a change can be expressed
with `handle`, `concatMap`, `limitRate`, `onBackpressureBuffer` or a `Sinks` type, that is the
version to write. `CommandProcessor` is hand-written because its demand depends on the *reply*
stream, which no operator knows about - that is a real reason. "It was easier to see" is not.

### Documentation duty

The code documents itself; the comment block is not allowed to get in its way. One class-level
block per type - `HostTerminal`, `CommandProcessor`, `PublisherQueue` - carries the demand contract,
which thread signals and which drains, and what a terminal signal means; it is not restated per
method. `HostTerminal`, `GSender` and `TerminalManager` keep compressed javadoc on the public
methods `:backend:core` actually calls - a description and a corner case, not an essay. Everywhere
else a method needs nothing beyond its name and signature.

A one-line `//` naming a Reactive Streams rule number - `// Rule 3.9: ...`, `// rule 2.4 forbids a
terminal signal here` - is the sanctioned exception: it is doing real work nothing else on the line
does, and it survives a trim. Prose that only restates the next statement does not.

A probe's header comment is its specification, not decoration: what it measures, how to run it
(`[host] [port]`, defaulting to `localhost 8099`), and the numbers or wire lines it captured. A
captured number - `675` against `687` bytes, a firmware version, a date - is evidence a design was
built on, and losing it in a tidy-up is a regression, not a cleanup.

## Testing

`reactor-test` is a dependency and is used in exactly one place (`PublisherQueueTest`). It should be
the default for anything with demand in it.

- **`StepVerifier` for pipelines.** `expectNext`, `thenRequest`, `expectNoEvent`, `verifyComplete`.
  A test that subscribes and collects into a list proves the values but says nothing about demand,
  and demand is what this module is about.
- **`TestPublisher`** for driving a subscriber under test, including `TestPublisher.createNoncompliant`
  to prove the code survives a badly-behaved upstream.
- **`VirtualTimeScheduler`** for anything with a timeout - never a real sleep.
- **Sinks for the wire.** `HostTerminalTest` constructs `HostTerminal` over
  `Sinks.many().multicast().onBackpressureBuffer()` and feeds it lines, and
  `HostTerminalBinaryTest` does the same for the packet stream, replaying the measured session line
  by line. That is the right shape for a protocol-level test: no socket, no sleep, deterministic.
- **A packet assertion reads the bytes back; it does not re-encode them.** `HostTerminalBinaryTest`
  decodes what was written with `:gcode`'s `MbpPacketReader` - a different piece of code from the
  `MbpCodec` that produced them - rather than comparing against `MbpCodec.encode`, which would
  recompute the expectation the way the code under test does and pass by construction. The one
  literal is the `SYNC` packet's `AD B5 00 01 00 00 01 03`, which `MbpSendWindow`'s javadoc states
  independently.
- **A `StepVerifier` that can hang is a build that hangs.** `verifyComplete()` blocks for ever when
  the completion never comes, which is exactly the failure a binary-protocol test produces when a
  reply goes unrouted - use `.expectComplete().verify(TIMEOUT)` so it reports in seconds instead.
- **The probes are not tests.** `EmulatorTemperatureProbe`, `GCodeLiveProbe`, `GCodeCorpusProbe` and
  `TerminalRecoveryProbe` need a printer on `localhost:8099` and must never be wired into `check`.
  They exist because the unit tests cannot catch a reply shape the firmware actually sends - which
  is how the `ok N…` bug was found. Run one when you change reply handling.
- **`TerminalConsoleProbe` is the one for the traffic observer** (`:backend:terminal:probeTerminalConsole`),
  and the only thing that can count how much of a machine's own output a decoded reply cannot
  reproduce - the census under *A console sees the wire* is its output. Its control is that the claim
  is falsifiable: if every line were claimed, published and round-tripping, the raw line would be
  redundant and the feature wrong.
- **`MbpTransferProbe` is the one for the binary protocol**, and the only thing that exercises the
  arrangement `:backend:core` has to build: an ASCII `M28 B1` and a packet stream as two writers on
  one wire, with the first still holding the queue's exclusivity while the second runs. It writes a
  250-byte file, checks the card reports 250 byte-exact, and deletes it again. No unit test can make
  the claim, because the byte count only exists on the far end.
- **`TerminalRecoveryProbe` is the one for the send window**, and the only thing that measures the
  resend loop end to end: it taps the wire between the processor and the socket, breaks one framed
  block's checksum, and checks that the firmware rejects it, that the host sends the same bytes
  again, and that the session carries on. No unit test can do that, because it needs a peer that
  rejects something.
- **Subscribe the bus where the caller can subscribe it.** Most of `HostTerminalTest` subscribes
  `messageFlux()` *before* `start()`, which no caller can do, and that is how a one-element history
  survived: the tests agreed with the bug.
  `everyReplyOfABurstReachesASubscriberThatAttachedAfterTheSocketWasRead` is the one that subscribes
  afterwards, and it is the only shape that can catch a loss in that window.
- **Make a race happen rather than hoping for one.** A concurrency defect that reproduces three runs
  in five on CI reproduces never in a test that just starts two threads.
  `aReplyIsNotLostBecauseAnotherThreadWasPublishingAtTheSameMoment` holds one thread *inside* the
  sink with a subscriber that blocks on a latch, and delivers the burst while it is in there - so
  the collision is scheduled, and the test fails deterministically without the fix. Blocking in
  `onNext` is exactly what pipeline code may never do and exactly what the test needs.

Run the module's tests with `:backend:terminal:test`. The Gradle summary line only prints on
failure, so count them out of the XML the way `protocol-dev` does.

## Review checklist

- [ ] no transport-local reply type - decoding goes through `:gcode`'s `MarlinRsDecoder`, and
      routing matches the family interfaces rather than concrete classes
- [ ] `:gcode` still does not depend on `:backend:terminal`
- [ ] every `tryEmit*` result is handled - and a `FAIL_NON_SERIALIZED` is retried, not logged away
- [ ] a reply cannot be lost by *when* a caller subscribed or by *which thread* published it
- [ ] no signal after `onComplete` / `onError`; terminal state is checked on every path
- [ ] no `onNext` without demand
- [ ] demand accounting is one mechanism, not half-synchronised
- [ ] `onSubscribe` may arrive late - no `subscription.request` on a field that may be null
- [ ] no `block()`, `sleep`, or blocking I/O on a pipeline thread
- [ ] traffic goes to `#traffic`, not to `System.out`
- [ ] demand is asserted with `StepVerifier`, not inferred from a collected list
- [ ] a change to reply handling was run against a live printer with one of the probes

## Known debt in this module

Live examples of what this skill rules out, so nobody copies them as precedent:

- **`HostTerminal.onBusy` frees the slot but does not pull.** It zeroes `sentWithoutAck` and then
  nothing moves until the next `request(n)` or `ok` arrives; `processRequest()` is not called. The
  tests work around it with an explicit `thenRequest`. Adding the call is a flow-control change
  against hardware and wants a probe behind it.
- ~~**`messageFlux()` no longer carries lines no decoder claims**~~ - the boot banner, a calibration
  report. (The `M503` dump this entry used to name is no longer one of them: `SettingsRsDecoder`
  claims its `echo:` lines and they now cross as one `SettingsReport` - see *One answer, one value on
  the bus* above.) The rest are still dropped from the bus with a `#traffic` debug line, and
  that is right: the layer above did nothing with them anyway. **Answered** for the console case by
  `observeTraffic` - see *A console sees the wire* above - which reports every received line
  *before* the drop, plus the outbound direction the bus never had. Not the `Flux<String>` this
  entry asked for, and the reason is in that section: the sink has to outlive a redial, so it
  belongs to `PrinterReactor` rather than to a `HostTerminal` that is rebuilt on every reconnect.
- **`:backend:terminal` declares `implementation project(':gcode')`** while `messageFlux()` now has
  a `:gcode` type in its public signature. It compiles only because `:backend:api` declares `:gcode`
  itself; a consumer that does not would fail. The fix is `api` rather than `implementation`, which
  needs the `java-library` plugin in `p3d.java-conventions`.
- ~~**A resynchronised session drops the blocks it abandoned, and nothing above is told.**~~
  **Fixed** - it is a `BlocksAbandoned` on `messageFlux()` now; see *An abandoned block is announced
  too* and *Resynchronising a session that has drifted* above for why the blocks are still dropped
  rather than replayed (the policy did not change, only the fact that the conclusion now leaves the
  module). `JobFeeder` fails the job on it. Kept here for the half that is still open, below.
- **`BlocksAbandoned.blocks` is a lower bound and there is no upper one** - the same case as *An
  abandoned block is announced too* above
  (`ConnectivityIntegrationTest.aStrayAcknowledgementResynchronisesAnUnnumberedSession`,
  `getInFlight() == 0`). A consumer must read the number as "at least this many" and not as a tally.
- ~~**A failing expectation in a send-window test hangs the JVM instead of failing.**~~ **Fixed**,
  and the warning it came with was exactly right. `cancel()` no longer answers with
  `subscriber.onComplete()`, so a mismatched expectation now reports in about three seconds instead
  of spinning at 100% CPU - but the entry's other half came true the moment it was removed:
  completing the outbound was what ended `reactor-netty`'s send, so `stop()` cancelled both halves
  and left the TCP connection `Established`. Observed on a live disconnect, not reasoned about.
  `HostTerminal` now takes a third constructor argument - how to dispose the connection - because
  it never held one and so could only ever have ended a session by faking a completion.
- **`onWait` is still an empty `// TODO Unsupported yet`.** `wait` means the firmware has an empty
  buffer and nothing to do, which is a different statement from `busy:` and currently says nothing
  to the window at all.
- **An `ok` that arrives while the window is empty is logged and lost.** `applyWindowEvents` calls
  `GSendWindow.acknowledge()`, which answers null for a stray acknowledgement, so the credit is not
  held for the next block sent and nothing is announced. A printer cannot acknowledge a block it has
  not received, so this is only reachable by a test that fakes the ordering -
  `anAcknowledgementArrivingMidEmissionIsCreditAndNotExtraRoom` does exactly that, and leaves the
  window one block narrower for the rest of its run. Worth knowing before that test is extended, not
  worth a deferred-credit counter today.
- **The line number in a `BlockAcknowledged` restarts at 1 when a session resynchronises.** It is
  the wire's number, and `GSendWindow.reset` is what moves it - so a consumer that treats the
  sequence as monotonic over the life of a connection is wrong after the first resync. The other
  half of this is now answered: the moment the numbering restarts is the moment a `BlocksAbandoned`
  goes out, so a consumer *is* told, and the instruction it carries is to fail the job rather than
  to renumber against it. What is still true is the narrow reading: a `BlockAcknowledged` means "the
  firmware took this block" and is not a position in a job.
- **It counts blocks *queued*, not blocks executed.** `ok` covers acceptance into the planner, which
  is the whole reason a send window exists. For C4's "estimated remaining" that is the right signal
  to start from and not the right signal to stop at: at the end of a job the planner still holds
  seconds of motion that has been acknowledged and not performed.
- ~~**`CommandProcessor.onComplete` has `subscriber.onComplete()` commented out.**~~ **Fixed** - an
  exhausted source now completes the stream, once everything it handed over is on the wire.
  Completing directly from `onComplete` would have dropped commands: a payload sits in `pending`
  until there is demand to write it, and `write0` refuses to write once the stream is terminated.
  So the source's completion is recorded and the drain loop decides when it becomes one.
  **It does not wait for acknowledgements** - this stream carries blocks to the wire, and whether
  the firmware took them is what `BlockAcknowledged` answers block by block.
- ~~**`PublisherQueue` uses a `PriorityQueue` with partial synchronisation.**~~ **Fixed** - it is
  a `PriorityBlockingQueue` behind the same `wip` drain loop `CommandProcessor` uses, and the entry
  is kept because of what the rewrite turned up. Four of the rules it broke were invisible: the
  equal-priority-in-heap-order and the over-producing-source-forwarded cases are told above (*The
  queue hands demand to one source at a time*); new here are **a second subscriber silently
  replacing the first**, and **`request(0)` ignored** where rule 3.9 makes it an error. Two others -
  signals after a cancel and after an error - were *latent*: the code shape was wrong and the wrong
  path happened to read a zero and return. A test that pins a rule the implementation gets right by
  accident is worth having before the accident stops happening.
- **`CommandProcessor`'s `wip` drain guard has no test that fails without it.** It is the half of
  the demand-accounting fix that closes the compound race - two threads each reading the same room
  out of `canProcess()` and each claiming it - and there is no way to schedule two threads onto a
  two-instruction window on demand. What is pinned instead is everything around it: `RequestedTest`
  stress-tests the counters, and `HostTerminalTest` pins the window arithmetic deterministically,
  including an acknowledgement that lands mid-emission. Removing the guard breaks no test, which is
  the thing to know before someone simplifies it away.
- **The reply bus's backlog is 256 and not unbounded.** A subscriber that attaches after more than
  that many replies have been published sees the most recent 256, and the oldest are gone. It is a
  number, not a proof, and it is twenty-five times the opening exchange it exists for - the real
  guarantee would be "buffer until the first subscriber, then stream", which is
  `multicast().onBackpressureBuffer()`. That was measured and rejected for now because it drops a
  value outright once a subscriber has attached and left (`tryEmitNext` answers `OK` and nobody
  receives it) and because it would take the replay out from under
  `aSubscriberArrivingAfterAnErrorStillGetsReplies`. Revisit it if anything ever subscribes
  `messageFlux()` long after a session opens.
- **`TerminalManager` prints to `System.out`** from three of its four lifecycle hooks, calls
  `printStackTrace` from the fourth, and has no error handling on `connect()`.
- **`addPublisher`'s `Mono` can complete before the block it carried has been written.** The usual
  path writes inside `CommandProcessor.onNext` - the drain loop runs on the calling thread - and
  `Mono.just`'s `onComplete` arrives after that, which is why `PrinterReactor.sayGoodbye` works at
  all. But `processRequest()` returns immediately when another thread already holds `wip`, so the
  payload is left in `pending` for that thread and the source completes first. The window is
  nanoseconds and the other thread is already going round again, so the write lands long before any
  `stop()` two scheduler hops later - but it is a hole, and a caller wanting a true "this block is
  written" signal needs one from `CommandProcessor` rather than from the queue. Found while fixing
  #129; not the cause of it.
- **`GFlux` captures its `FluxSink` from `Flux.create` into a field**, so `onG` NullPointers if
  anything emits before the first subscribe, and a second subscriber overwrites the field.
- ~~**`ReplyFlux`'s framing `.trim()`s a received line, which destroys a guard a decoder reads.**~~
  **Fixed** (#149), together with the framing rewrite the *Patterns* section asked for - they were
  one change, as this entry said they would have to be. `ReplyFlux.frame` is a stateful buffer with
  no inner publisher (see *Frame lines on the wire* above), and the assembled line is
  `stripTrailing()`'d rather than `trim()`'d, so the leading indent `SettingsValue`'s unprefixed
  shape decodes on survives. Measured against MarlinSim on `localhost:8099`, 2026-11-20, through the
  real `TerminalManager`/`HostTerminal` stack (`SettingsLeadingIndentProbe`): with the fix, `M503 S0`
  folds its 13 unprefixed lines into one `SettingsReport` and a bare `M92` folds into a one-entry
  one, both on `messageFlux()`; the same probe run against the pre-fix code reported **zero**
  `SettingsReport`s for either and timed out waiting for them, each line logged `<- (unread)` as the
  entry above described. `ReplyFluxFramingTest` pins the leading indent at the `ReplyFlux` level
  directly (`anM503S0DumpDecodesToOneSettingsReport`, `aBareM92ReadBackDecodesToASettingsReport`) and
  `ReplyFluxMultilineTest` (#35) and `ReplyFluxCapabilitiesTest` (#144) still pass unchanged, so the
  rewrite did not disturb the accumulation stage sitting on top of it.
- **There is no written spec for this module.** `:gcode` has `doc/specs/GCODE_spec.md` and its
  Appendix B; the transport has this skill and nothing else. Seven contracts are written down now -
  the send window, the emergency lane that is exempt from it, what a terminal signal on
  `messageFlux()` means, the silence watchdog, the binary transfer, what
  closing the socket may not throw away, and the traffic observer, all
  under *The contracts callers depend on* above - and anything else callers come to rely on goes in
  the same place, in the change that establishes it.
- **A binary packet parked by `writeRaw` with no downstream demand can be retransmitted into a
  second copy of itself.** `canProcess()` returns 0 while a packet is parked, but the driver's retry
  timer does not know the packet has not been *written* yet - it only knows no reply came back - so
  after two seconds of zero demand it parks the same bytes again and both go out when demand
  arrives. Harmless in practice (the firmware re-acknowledges a packet it has already processed, and
  `reactor-netty`'s send requests unbounded, so zero demand means a send that has stalled anyway)
  and not worth a "written yet?" flag across the two drain loops today. Worth knowing before
  `rawPackets` is made a single slot.
- **`HostTerminal.stop()` does not stop a transfer in progress.** It cancels the two halves and
  disposes the connection; the `MbpTransferDriver` hears nothing, waits out its 5 x 2 s, and then
  fails its flux into a socket that is already gone. The `cancel` `Mono` is the way to stop one, and
  `:backend:core` holds it - but a disconnect that races a transfer leaves a scheduler task alive for
  up to ten seconds. Closing it means `stop()` knowing about `binaryDriver`, which is a wiring change
  rather than a field change.
- **Nothing proves what happens if two `binaryTransfer` fluxes are subscribed at once.** The second
  `enterBinaryMode` overwrites `binaryDriver`, so the first stops receiving replies and times out
  while its packets still reach the wire, interleaved with the second's. The caller's exclusivity
  contract rules it out and `:backend:core` honours it, but nothing here enforces it and no test
  pins the behaviour. A `compareAndSet` on the driver slot that failed the second subscriber loudly
  would be the honest version.
- **The emergency lane carries `M112` and nothing else, and that narrowness is load-bearing rather
  than lazy.** Marlin's emergency parser also claims `M108`, `M410` and `M876`, and the same
  out-of-band write would reach them - but `M112` is the only one of the four after which the
  firmware does not answer. `kill()` never returns, so no `ok` comes back; the other three are *also*
  executed out of the ordinary command queue and *do* produce one, and that `ok` is a credit this
  host never spent. It would reach `handleBackpressure` as a free `sentWithoutAck.dec()` and a
  `window.acknowledge()` that releases the oldest block the window is holding - a false
  `BlockAcknowledged` and a block dropped from the replay set. So `emergencyStop()` is deliberately
  no-arg and `writeEmergency` is package-private: widening it to any emergency-parser command means
  first deciding what to do with the acknowledgement it earns, and that needs a printer to measure
  rather than an argument to add.
- **`HostTerminal.stop()` does not force a parked emergency out.** It sets `terminated`, after which
  `write0` refuses, so a stop raised in the same breath as a disconnect can be discarded if the
  socket had no room for it. The window is the same one `closeAfterFlush` closes (see *Closing the
  socket does not throw away what was written*), and a stop raised by a caller who is also tearing
  the session down is arguably moot - but it is a hole, and the honest version is `stop()` draining
  the lane before it terminates.
