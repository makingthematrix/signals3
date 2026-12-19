# LogActor - analysis and logging plan

Status: analysis and plan. What is implemented: the log API and the LogActor pipeline (sections
1-3; the `log*` methods take an opt-in `tryFallback` flag for call sites which must not lose
their report, and `ActorSystem.unwrap` silently ignores log messages with no receiver), the debug
flag in the LogActor's state - `Debug` messages are dropped unless `SetDebugLogging(true)` was
sent to the log actor - the switches of section 4 - the direct `Logger` calls there now route
through the system's log actor, the dead-behavior report as a `logWarn` - the switches of section
5 - all `respond*` helpers except `respondActorIsClosed` use `logError(..., tryFallback = true)`,
`respondInvalidId` covered by a test - the debug trace of section 6 (registration, removal,
initialization, pause/unpause, and the requeue retries, all plain `logDebug` gated by the flag) -
and the `LogActorSpec` tests (the pipeline end to end, the dead-behavior warning, the
`respondInvalidId` report, the silent ignore of log messages in a system without a log actor, and
the debug and trace tests of the flag). The plan is complete: the section 4 sites use the fallback form
(`tryFallback = true`), except the two `ActorImpl.tell` wrong-path cases, which are kept direct -
their case implies an empty system, so the log route can never serve them. Since then, the pipeline
gained timestamps: every `LogMsg` carries the time of its creation, the `Logger` API passes it
through to the rendering, and `PrintlnLogger` renders it either as raw epoch millis or as a
formatted date-time (section 10). Section 11 records the log4s integration: the frictions found
(the actor id baked into the message string, the timestamp with no SLF4J counterpart, double
filtering) and their resolutions - the `source` parameter (section 12) and the drafted
`signals3-log4s` adapter module (section 11). Since then the API gained the `trace` level -
`Logger.trace`, `LogMsg.Trace`, the `logTrace` helper, gated by the same LogActor flag as debug
(section 13).

## 1. The mechanism

`LogActor` is the system-level sink for log messages of an actor system:

1. **Creation and registration** - `LogActor.apply` builds an `ActorImpl[LogMsg, Boolean]` with
   `_state = false` (the debug flag), `tags = Set(ActorTag.Log)`,
   `parent = Some(LocalActorRef(system))` and `system = Some(system)`,
   sets its behavior (`"default-logger"`, registered once at the initialization of `object LogActor`),
   and calls `initialize()`. During init, `ActorImpl`'s `onInit` sends
   `Register(LocalActorRef(this), tags)` to the system, so the log actor lands in the system's
   `actorRefs` map under the `Log` tag.
2. **Sending** - an actor's `log(msg)` wraps the message in `WrappedMsg(msg, tags = Set(ActorTag.Log))`
   and bangs it to its system.
3. **Routing** - the message enters the system's `sysStream`; `ActorSystem.unwrap` sees non-empty
   tags, looks up all registered refs whose tags contain `Log` and whose declared `ClassTag` equals
   the wrapped message's (`LogMsg`), and forwards the `WrappedMsg` to each.
4. **Logging** - the log actor's `unwrap` (inherited from `ActorImpl`) checks the protocol tag,
   enqueues the `LogMsg` payload, and the `default-logger` behavior maps it to
   `Logger.trace/debug/info/warn/error` - the pluggable `Logger` instance set via `Logger.set` -
   passing the message's own actor id as the `source` and its timestamp along, so the rendered
   time is the time of the event,
   not the time the log actor got to it.

## 2. The log API

The `log*` methods live in `MutableActor` (so they can be used inside behaviors) and are
`protected[actors]` - currently for the library's internal use:

- `log(msg: LogMsg, tryFallback: Boolean = false): Unit` - abstract, with two implementations:
  - `ActorImpl.log` (ActorImpl.scala:281): sends the message only if the actor is initialized,
    not closed, and has a system - it wraps it in a `WrappedMsg` with the `Log` tag and bangs it
    to the system (the path through the system stream described above).
  - `ActorSystem.log` (ActorSystem.scala:177): sends the message only if the system is
    initialized, not closed, and at least one actor with the `Log` tag and the `LogMsg` protocol
    is registered in it; it tells the `LogMsg` to each of them **directly** (no wrapping, no hop
    through its own `sysStream`).
  - In both: if the guards fail and `tryFallback` is `true`, the message goes through
    `logFallback` (ActorImpl.scala:269) - straight to `Logger`, at its level, with the message's
    actor id as the source, throwable and timestamp included. The method returns nothing, so a
    call site cannot observe whether the route worked - the fallback decision is static, per call
    site.
- `logError(str)` / `logError(str, error)` / `logWarn(str)` / `logInfo(str)` / `logDebug(str)` /
  `logTrace(str)` -
  the level helpers building the `LogMsg` cases. Every one of them accepts the `tryFallback`
  flag (`logError` as an overload, the rest as a defaulted parameter), `false` by default: the
  plain calls ignore the message when the log route is unavailable; a call site which must not
  lose its report passes `true`.

`LogMsg.Error` carries an optional `Throwable`, so a stack trace survives the trip: the
`default-logger` behavior maps `Error(id, msg, Some(err), ts)` to `Logger.error(id.str, msg, err, ts)`.
Every `LogMsg` case also carries a `timestamp: Long`, defaulted to the moment the case is
constructed - i.e. when a `log*` helper runs. It travels with the message through both routes and
through the fallback (section 10), so a report always shows the time of the event itself, not the
time the log actor processed it - which can be a beat later, or arbitrarily later under load.

**Debug filtering** lives in the LogActor's state - a `Boolean` flag, `false` by default. The
`default-logger` behavior drops `Debug` and `Trace` messages unless the flag is on; everything
else is always logged (trace is the more verbose of the two gated levels, so the same opt-in
controls both - see section 13). The flag is toggled at runtime with the `SetDebugLogging(flag)`
message - bang it at the log actor directly (`logActor ! SetDebugLogging(true)`), or route it
through `log` from any actor of the system, like any other `LogMsg`. This makes `logDebug` and
`logTrace` cheap to use for verbose events (lifecycle, registration - see 6): they are silent by
default and appear only when the user opts in. One caveat: the flag lives in the LogActor, so
the **fallback bypasses it** - a `logDebug(str, tryFallback = true)` (or `logTrace`) whose route
is unavailable goes straight to `Logger.debug` unfiltered. A call site which must respect the
debug filter uses the plain form.

The pipeline is covered by `LogActorSpec`: a system, a log actor, a regular actor whose behavior
calls `logInfo`, and a custom `Logger` which intercepts the message and checks it is the one sent;
a second test which registers a partial behavior in `Behaviors`, sets it as the current
behavior of a regular actor, unregisters it, and checks that the next message received by the actor
triggers the dead-behavior `logWarn`, delivered to the custom `Logger` through the log actor;
a third test which bangs an `AskForRef` for a nonexistent actor at the system and checks that the
`respondInvalidId` report reaches the custom `Logger` through the system's **direct** route -
the first test exercising `ActorSystem.log`'s path (the two debug tests exercise it as well,
through the registration reports of newly registered actors), the other three cover the actor-side
`WrappedMsg` route; and a fourth test which checks that a log message sent by an actor of a
system without a log actor is silently ignored - neither delivered nor complained about; and the
flag tests: in the first, the flag is proven processed by a probe sync (a `Debug`
probe is banged at the log actor until one is delivered), after which the registration report
(the direct route) and the initialization report (the wrapped route, a beat slower) of a newly
registered actor reach the custom `Logger`; in the second, a debug message sent while the flag
is off is dropped, and the one sent after the flag is turned on - probe-synced the same way -
is delivered exactly once; the third does the same for a trace message, which the flag gates
exactly like debug (section 13).

## 3. The logging policy

Decided:

- **The log route is used whenever its guards pass.** When they don't - the sender is not
  initialized, or is closed, or has no system (an actor), or has no log actor registered (a
  system) - a plain `log*` call **ignores** the message: not having a log actor is a deliberate
  decision of the user and the library does not second-guess it.
- **A call site which must not lose its report passes `tryFallback = true`**: the message is
  routed when possible, straight to `Logger` otherwise. That - the `default-logger` behavior and
  the shared `logFallback` (the degenerate leg of `log` itself, which goes to `Logger` by
  definition and must never route through the actor it reports on), and the sites kept direct
  because the log route can never serve them (`respondActorIsClosed`, the `ActorImpl.tell`
  wrong-path cases) - is the only code, other than `LogActor`, which may call `Logger` directly.
- **A call site cannot observe the outcome** (`log` returns `Unit`): "sent but no receiver" is
  invisible to callers - and for actor-side messages it is now also silent: `ActorSystem.unwrap`
  drops a `Log`-tagged `WrappedMsg` with no receiver without a word, the mirror image of
  `ActorSystem.log` failing cleanly when the system itself sends. Only a non-log tagged message
  which finds no receiver is reported as unhandled.

## 4. Switched to the new path - done, with the fallback form

All these direct `Logger.error` calls now route through the system's log actor:

| Site | Now | Notes |
|---|---|---|
| `ActorImpl`, dead behavior on the actor's stack (ActorImpl.scala:432) | `logWarn(..., tryFallback = true)` | a warning, not an error: the situation is recoverable - the actor unwinds the behavior and continues. Covered by `LogActorSpec` and by the dead-behavior test in `ActorSpec` (its report is asserted through a `Log`-tagged log sink) |
| `ActorImpl`, `onInitFailed` (ActorImpl.scala:454) | `logError(str, t, tryFallback = true)` | the throwable survives the trip now; the report is published to the *system's* stream before `close()` publishes `ActorClosed`, so it leaves the actor before the closed-actor guards can drop it - the *delivery* of the two events has no guaranteed order (the dispatch is an unordered future per event), but neither depends on the other's |
| `ActorImpl`, `onPauseFailed` (ActorImpl.scala:459) | `logError(str, t, tryFallback = true)` | actor alive, stays open |
| `ActorImpl`, `onCloseFailed` (ActorImpl.scala:460) | `logError(str, t, tryFallback = true)` | close is rolled back, actor stays open |
| `ActorImpl`, `tell(SystemMsg)` wrong path (ActorImpl.scala:183) | `Logger.error` - kept direct | the case implies an empty system, so the guards of `log` always fail and the log route can never serve it - the same reasoning as `respondActorIsClosed` (section 5) |
| `ActorImpl`, `tell(Msg)` wrong path (ActorImpl.scala:196) | `Logger.error` - kept direct | same as above |
| `ActorSystem.tell`, invalid system or actor id (ActorSystem.scala:234, 236, 259, 261) | `logError(..., tryFallback = true)` | the system routes directly to its log actors; the failed lookup does not depend on the broken path, only on the `actorRefs` registry |

`Logger` is not imported by `ActorSystem` anymore; `ActorImpl` still uses it in `logFallback`
(the fallback shared by both `log` implementations, section 2), in the helper kept direct
(section 5), and in the two wrong-path cases above.

Every site of this section which the log route can serve uses the fallback form: the report is
routed through the log actor when the machinery is healthy (an initialized, open sender, a system
with a registered log actor) and delivered straight to `Logger` otherwise - the degraded case
behaves exactly as before the switch, while `Logger` stays silent by default, so a user who did
not opt into logging sees nothing extra either way. The two `ActorImpl.tell` wrong-path cases are
the exception: there the log guards fail by construction (no system), so the fallback form would
be the pre-switch direct call with more machinery in between - they stayed direct.

## 5. The `respond*` helpers - switched, `respondActorIsClosed` kept direct

- **`respondInvalidId`** (ActorImpl.scala:230), **`respondInvalidState`** (ActorImpl.scala:234),
  **`respondUnhandledMsg`** (ActorImpl.scala:238), **`respondActorIsInit`** (ActorImpl.scala:246),
  **`respondNoRefFoundForTags`** (ActorImpl.scala:250) - now call
  `logError(..., tryFallback = true)`: the report is routed through the log actor when the
  machinery is healthy (an initialized, open sender, a system with a registered log actor) and
  delivered straight to `Logger` otherwise - the degraded case behaves exactly as before the
  switch, for actors and systems alike (the fallback lives in `ActorImpl.logFallback`, shared by
  both `log` implementations).
- **`respondActorIsClosed`** (ActorImpl.scala:242) - kept direct: the actor is closed exactly
  when this helper fires, so the log guards always fail - switching would mean the fallback always
  fires, which is the same direct `Logger` call with more machinery in between. The two
  `ActorImpl.tell` wrong-path cases of section 4 are kept direct for the same reason.

The switch of `respondInvalidId` is covered by a test in `LogActorSpec`: a fire-and-forget
`AskForRef` for a nonexistent actor bangs at the system, and its report reaches a custom
`Logger` through the system's direct route. The fallback branch (a system without a log actor
delivers such reports straight to `Logger`) is covered incidentally by the mismatch test in
`DifferentMessageTypesSpec`.

## 6. Silent spots and contradictions worth a new log message

- **`ActorSystem.unwrap`, a log-tagged `WrappedMsg` with no receiver** - **fixed**: a
  `Log`-tagged message which finds no receiver is silently ignored (no log actor in the system
  is a deliberate decision), while a non-log tagged message with no receiver is still reported
  as unhandled. Covered by a `LogActorSpec` test: a system without a log actor receives a log
  message from one of its actors, and the custom `Logger` intercepts neither the message nor an
  "Unable to find a receiver" complaint.
- **`SysRequeue` silent retry** (`ActorSystem.processSysEntry`) and **`requeue` silent retry**
  (`ActorSystem.requeue`) - **done**: the retry branch logs
  `logDebug(s"The actor X is not registered in the system S yet; the [system ]message M was requeued (try n)")`
  - a trace of late-registration problems, silent unless debug logging is enabled. Use the plain
  form, so the flag is respected.
- **Registration and removal** - **done**, logged by the **system**, which sees every
  registration: `ActorSystem.register` logs "The actor X was registered in the system S with
  tags ..." on each fresh registration, and `ActorSystem.removeChild` logs "The actor X was
  removed from the system S" on unregister and on `ActorClosed` - which is also the observable
  "closed" event of an actor (a closed actor cannot report its own closing through the log
  route: the guards of `log` drop messages from closed actors). Deliberately not duplicated:
  `ActorImpl.onInit` self-registrations funnel into `ActorSystem.register`, and logging in both
  places would double every registration in the trace. The `ActorSystem.onInit` self-registration
  is not logged either - it is structurally undeliverable, as no log actor can be registered in a
  system before the system finishes initializing.
- **Lifecycle observability** - **done**: `ActorImpl.initialize` logs "The actor X initialized",
  `pause`/`unpause` log "The actor X paused/unpaused" - all plain `logDebug`, delivered through
  the log actor exactly when the user opts in with `SetDebugLogging(true)`. Covered by a
  `LogActorSpec` test: the flag is proven processed by a probe sync (a `Debug` probe is banged at
  the log actor until one is delivered - the dispatch of a stream event is a separate, unordered
  future per event, so a `SetDebugLogging(true)` told before other messages cannot be assumed to
  be processed before them), after which both the registration report (the direct route) and the
  initialization report (the wrapped route, a beat slower) of a newly registered actor reach the
  custom `Logger`.

## 7. Level choice - decided

The dead-behavior case is a `logWarn` (recoverable - the actor unwinds the behavior and continues),
while the lifecycle failures and the wrong-path/invalid-id errors are `logError`, as implemented
in section 4.

## 8. Overall recommendation - the plan is complete

Sections 4, 5, 6, and the fix of section 9 are implemented and tested. Every report routes
through the log actor with `tryFallback = true` where the log route can serve it, and stays a
direct `Logger` call where it cannot: `respondActorIsClosed` and the two `ActorImpl.tell`
wrong-path cases. Nothing of the plan remains open.

## 9. Resolved: an intermittent silent loss of wrapped messages told to the LogActor

The `LogActorSpec` debug tests used to fail intermittently (roughly 1 run in 10, both alone and in the
full suite): a wrapped `LogMsg` which the system routes to the log actor sometimes never entered its
intake. The evidence, collected with a diagnostic co-registered sink:

- the system's `unwrap` does route the message - an identical `Log`-tagged sink actor, told by
  the same `refs.foreach(_ ! w)`, receives and processes its copy;
- the LogActor's copy vanishes before its processing: no delivery, no "Unhandled msg" error
  (which its own `unwrap` would have reported), no dead-behavior warning;
- at failure time the LogActor is initialized, open, unpaused, and its debug flag is `true`;
  a regular message told directly after the loss and an `ask` into its system stream
  (`? Unpause`) are both handled - the intake works again;
- only wrapped messages told in a particular time window are lost; earlier ones (the log actor's
  own initialization report, submitted before the flag) arrive.

**The mechanism is now pinned down: not the queue swap, but the append racing the drain.** At the
time, `msgs` and `sysMsgs` were `AtomicReference[mutable.Queue]` with appends via
`updateAndGet(_ :+ msg)` and flushes via `getAndSet(emptyQueue)`. The swap itself is loss-free,
but `:+` on a `mutable.Queue` (backed by `ArrayDeque`)
is not a cheap tail insert - it **copies the whole queue** (`StrictOptimizedSeqOps.appended` iterates the
old queue into a new builder), and the beat does not merely take the flushed queue away - it drains it
**in place** (`entries.dequeue()` nulls the array slot and advances `start`, shrinking the live `length`).
The losing interleaving:

1. a per-event future (each stream publish spawns one - `StreamSubscription.onEvent`) reads the queue `Q`
   inside `updateAndGet` and starts its O(n) copy of `Q`;
2. the beat fires: `getAndSet` detaches `Q` and `processRegularMessages` starts dequeuing it - mutating
   the very queue being copied;
3. the copier's iteration hits `ArrayDeque.apply` -> `requireBounds` against the now-shrunk `length`
   and throws;
4. the exception escapes `updateAndGet` (its retry loop has no handler), propagates into
   `Future(Try(f(event)))` in the subscription, and is silently swallowed. The append never happens;
   the CAS retry never runs.

No delivery, no "Unhandled msg", no dead-behavior warning, intake healthy before and after - every
observed symptom.

A queue must be **hot** for the race to exist, which explains the pattern of the losses: the debug tests
flood the log actor's `msgs` with direct-routed traffic (`SetDebugLogging`, the 100 ms probe loop of
`awaitDebugFlag`, the registration report), and the wrapped payload made that queue hotter still through
a **second** unordered future - the `msgStream !` in `unwrap`. The sink's queue was cold (one message, no
flood), so its copy always survived; the log actor's own init report travels before the flood. A single
message loses only when its copy overlaps an active drain - a narrow window, hence roughly 1 run in 10.

**The fix, step 1**: `ActorImpl.unwrap` (and the non-tagged branch of `ActorSystem.unwrap`) no longer
republishes the payload to `msgStream` - it appends the unwrapped message directly to `msgs` via
`addToMsgs`, on the beat thread, sequenced between `processSystemMessages` and `processRegularMessages`.
There is no concurrent copy of a queue under drainage for that leg anymore; the unwrapped message is
also processed in the same beat instead of lagging one, and `sysMsgs` order is preserved into `msgs`
(the per-event futures could reorder them before).

**The fix, step 2 - the whole bug class**: `msgs` and `sysMsgs` are now `java.util.concurrent.ConcurrentLinkedQueue`s.
The append is a lock-free `add`, the drain an in-place `poll` loop - no `AtomicReference` swap, no
functional `:+` copy, no detached queue - so an append can never observe the queue mid-drain and cannot
throw, whatever the traffic. The beat drains until empty (entries arriving mid-drain, e.g. a requeue,
can be picked up by the same drain); a pause or a close mid-drain now leaves the remaining entries in the
queue instead of silently dropping the rest of the batch (a paused actor keeps its messages); `shutdown`
polls both queues to fail the pending reply promises. As a side effect the O(n) copy per append is gone
- the old intake was O(n^2) under load. `ActorIntakeStressSpec` pins the guarantee: two floods with a
`Reactive(0ms)` heartbeat (a beat on every append, so appends and drains overlap continuously - under
the old queue the loss is near-certain, 8 failed runs out of 8) assert exact-once delivery of direct
tells, wrapped log messages routed through the system, and direct probes; with the new queues the suite
passes in ~0.4s. `LogActorSpec` debug tests: 0 failures over repeated runs.

**Dispatch failure reporting**: the stream dispatch no longer swallows a throwing subscriber silently -
the reason this bug stayed invisible for so long. When the dispatch is asynchronous - `Future(Try(f(event)))`
in `StreamSubscription.onEvent` and its signal twin `SignalSubscription.changed` - the exception can
reach nobody: the publisher has already returned and no recovery guard can see it, so it is now
reported with `Logger.error`, in the same convention as `RepeatableFuture`. This does not override any
`recover`/`ignoreExceptions` opt-out: a guard placed upstream catches only exceptions which propagate
synchronously through its dispatch, which an async-hop exception never did - those were lost, now
they are reported. The synchronous dispatch is untouched and still propagates the exception to the
publisher and to the guards upstream, which is how the recovery machinery works; `RecoverStreamSpec`
and a boundary test in `StreamSpec` (an exception thrown in a same-context dispatch reaches the
publisher and produces no report) pin both sides, and dedicated tests in `StreamSpec` and `SignalSpec`
pin the reporting itself. The actor intake cannot throw anymore anyway (the concurrent queues above);
this is the belt to those braces - a failure in any per-event dispatch future is now visible to anyone
who opts into logging, and `Logger` stays silent by default.

## 10. Timestamps - captured at creation, rendered by the Logger

Every `LogMsg` case carries a `timestamp: Long`, defaulted to `System.currentTimeMillis()` at the
moment the case is constructed - i.e. when a `log*` helper runs, or when a user builds the message
by hand. The timestamp is part of the message, so it survives both routes - the actor-side wrapped
route and the system's direct route - and the fallback: the reported time is always the time of the
event, never the time the log actor got to it.

The `Logger` side of the pipeline:

- every method of the `Logger` trait takes the `source` (the identity of the emitter - for an
  actor, its id; see section 12) and the `timestamp` alongside the message; the `Logger` object's
  inline helpers (`Logger.trace/debug/info/warn/error`) default the timestamp to now, so ad-hoc direct
  calls (the sites of section 3) still work without passing one;
- the `default-logger` behavior passes the message's actor id as the source and its timestamp
  explicitly (`debug(id.str, msg, ts)` etc., through the `Logger.*` import in `LogActor`),
  including the `Error` case with its throwable (`Logger.error(id.str, msg, err, ts)`);
- `BaseLogger` renders the final line as `[<timestamp>] <LEVEL>: <source>: <msg>` - the timestamp
  as raw epoch millis by default, the source part omitted when the source is empty - and hands it
  to the abstract `print`;
- `logFallback` (ActorImpl.scala:269) mirrors the behavior: it passes the message's actor id as
  the source with the message's own timestamp, so a fallback report renders exactly like a routed
  one - one source, one timestamp, the event's.

`PrintlnLogger` can render the timestamp as a formatted date-time instead of raw millis: it takes
an optional `dateTimeFormat: DateTimeFormatter` (plus a `zoneId`, the system default when not
given), and when it is set, the timestamp is formatted with it in the same `[$ts]` prefix:

- `PrintlnLogger(PrintlnLogger.fullFormat)` - `yyyy-MM-dd HH:mm:ss.SSS [z]`, e.g.
  `[2025-06-15 13:45:21.123 [UTC]] INFO: my-actor: hello`;
- `PrintlnLogger(PrintlnLogger.shortFormat)` - `HH:mm:ss.SSS`, for shorter logs, e.g.
  `[13:45:21.123] INFO: my-actor: hello`;
- `PrintlnLogger("<pattern>")` - any custom date-time pattern, e.g.
  `PrintlnLogger("yyyy-MM-dd HH:mm:ss")`; the pattern is resolved eagerly, so an invalid one
  throws while the logger is constructed - never at a logging call;
- `PrintlnLogger()` - no format: raw epoch millis, exactly as before.

Covered by `PrintlnLoggerSpec`: the raw-millis default, the source rendering and its omission for
an empty source, both ready-made formats, a custom pattern in the default zone, the formatted
timestamp on error reports with stack traces, and the eager pattern validation.

## 11. Plugging in log4s - the signals3-log4s module (drafted)

[log4s](https://github.com/Log4s/log4s) is the main logging library for Scala: an SLF4J façade
whose `org.log4s.getLogger` derives a logger **category** (name) from the enclosing class at
compile time, whose macros wrap dynamic message expressions in `is<Level>Enabled` checks (so
interpolation is skipped when the level is off), which takes exceptions as
`logger.error(e)(msg)`, and which supports MDC. The decision: signals3 does **not** depend on
log4s, but plugging it into the `Logger` must be easy. The adapter is drafted as its own module -
`signals3-log4s/`, depending on the core project and on log4s 1.10.0, deliberately **not**
aggregated into root (the everyday root commands and the scripts keep their meaning; the module
is built with `sbt signals3Log4s/test`) - with the class
`io.github.makingthematrix.signals3.log4s.Log4sLogger`. Plugging in is one call:

```scala
Logger.set(Log4sLogger())   // io.github.makingthematrix.signals3.log4s.Log4sLogger
```

The module's mapping, and why:

- the **source** becomes the log4s logger category (`org.log4s.getLogger(source)`, cached per
  category; an empty source falls back to a configurable `defaultSource`), so an actor's reports
  land under its own id and can be filtered, routed or levelled per actor in the backend;
- the **timestamp** - which SLF4J cannot set on an event, it stamps the processing time - travels
  in the MDC under a configurable key (`timestampMdcKey`, default `"timestamp"`) for the duration
  of the call, via `MDC.withCtx`, which restores any previous value of the key afterwards; render
  it with the backend's MDC pattern (e.g. `%X{timestamp}` in logback) to keep the section-10
  event time, and pass `None` to disable the mapping;
- a **throwable** goes as `logger.error(t)(msg)`, the log4s idiom.

Covered by `Log4sLoggerSpec` against a real logback backend (test scope, logback 1.2.x because
log4s 1.10.0 targets slf4j-api 1.7.x): the category mapping, the levels, the throwable, the MDC
timestamp observed at append time and its cleanup, the empty-source default, the disabled
mapping, and the one-line plug-in through `Logger.set`.

The friction found while designing it, for the record:

- **The actor id used to be destroyed before it reached `Logger` - resolved** (section 12).
  SLF4J's central feature is named categories (per-logger levels, routing, filtering in the
  backend), but `LogMsg` carries `actorId` as a structured field and both the `default-logger`
  behavior and `logFallback` used to interpolate it into the string (`s"$id: $msg"`) before
  calling `Logger` - by the time an adapter ran, the source was unparseable text. The `source`
  parameter now carries it separately, so the module can do `getLogger(source).debug(msg)` and
  users get per-actor categories, per-actor level config, and MDC.
- **The timestamp has no SLF4J counterpart - resolved in the module** as the MDC mapping above;
  without it the section-10 guarantee (event time, not processing time) would be silently lost.
- **Double filtering, and log4s's laziness is defeated** - still open, documented in the
  module's Scaladoc. signals3 pre-builds every message string at the call site and filters debug
  later, in the LogActor's flag; log4s's macro magic cannot operate on a pre-built string. The
  user must keep `SetDebugLogging(true)` and the backend's debug level in sync, or messages are
  dropped at one of two layers. Optional: a cheap system-wide volatile flag would let `logDebug`
  call sites skip construction entirely when debug is off. The `trace` level, which log4s has
  and signals3 lacked, is implemented since - section 13.

**Open decisions for the module**: whether to aggregate it into root (so `sbt test` and
`scripts/check` cover it too, at the price of resolving log4s on every build), and when to
publish it alongside the core.

## 12. The `source` parameter - implemented

Every method of the `Logger` trait now takes a `source: String` first - the identity of whoever
emitted the message - alongside the message and the timestamp. The point (section 11): a backend
can map the source to a logging category (an SLF4J logger name) instead of parsing it out of the
message text.

- **Actors**: the source is `actorId.str`. The `LogMsg` cases already carried `actorId` as a
  structured field, so the routing needed no change - only the final hand-over to `Logger`
  changed: the `default-logger` behavior and `logFallback` (ActorImpl.scala:269) used to
  interpolate `s"$id: $msg"` into the message text; they now pass `id.str` as the source and the
  message text unchanged. The direct `Logger` call sites were cleaned of the now-redundant id
  interpolation: `respondActorIsClosed` (ActorImpl.scala:241) and the two wrong-path cases of
  `ActorImpl.tell` (ActorImpl.scala:183, 196) now pass `id.str` as the source, and the
  `ActorBuilder` reports pass the id of the actor being built.
- **Library-internal, non-actor sites** (no actor id exists there): the source is a stable
  category string - the site prefix that used to lead the message text moves into the source
  (`"Beh.register"`, `"PBeh.register"`, `"Behaviors.getPBeh"`, `"StreamSubscription.onEvent"`,
  `"SignalSubscription.changed"`, `"RepeatableFuture.onRepeat"`, `"GeneratorStream"`,
  `"GeneratorSignal"`), and `BehaviorRegistry` uses `"BehaviorRegistry"` - except its report from
  the actor-taking `run`, which uses the actor's id like any actor site.
- **Rendering**: `BaseLogger` renders `[<timestamp>] <LEVEL>: <source>: <msg>`, omitting the
  source part when the source is empty; `PrintlnLogger` formats the timestamp through a
  `tsString` hook instead of overriding the rendering. For actor logs the rendered line is
  byte-identical to the old format (`[ts] LEVEL: <actorId>: <msg>`), because the id simply moved
  from the message text into the source slot.
- **Tests**: `PrintlnLoggerSpec` pins the source rendering and its omission for an empty source;
  the `LogActorSpec` assertions are unchanged - the test `CapturingLogger` records
  `"LEVEL source: msg"`, which matches the old `"LEVEL id: msg"` text exactly.

## 13. The `trace` level - implemented

log4s (and SLF4J) has a `trace` level below `debug`; signals3 lacked it, so the level was added
across the whole logging API:

- `Logger` gains `trace(source, msg, timestamp)` - the trait, `BaseLogger` (rendering `TRACE`
  like the other levels), the `object Logger` inline helpers, and every implementor: the
  `signals3-log4s` module's `Log4sLogger` (mapping to `org.log4s.Logger.trace`) and the test
  loggers.
- `LogMsg` gains the `Trace(actorId, msg, timestamp)` case, and both pattern-matching sites
  handle it: the `default-logger` behavior in `LogActor` and `logFallback` in `ActorImpl`
  (ActorImpl.scala:269).
- `MutableActor` gains the `logTrace(str, tryFallback)` helper, completing the level-helper
  family (`logError/logWarn/logInfo/logDebug/logTrace`).
- **Filtering decision**: the LogActor's debug flag gates `Trace` exactly like `Debug` - trace
  is strictly more verbose than debug, so the same opt-in (`SetDebugLogging(true)`) controls
  both; the fallback bypasses the flag for trace exactly as it does for debug (section 2).
- Covered by `LogActorSpec` (a trace message is dropped while the flag is off and delivered
  exactly once after it is turned on, probe-synced like the debug test), `PrintlnLoggerSpec`
  (the `TRACE` rendering), and the module's `Log4sLoggerSpec` (trace maps through to the
  backend when its level enables it - logback's default root level is DEBUG, which filters
  trace out, so the test sets the level explicitly).
