# Different Message Types - Plan

Written on branch `actors`; the code baseline is `e23654a` ("tests + light refactoring"). TODO item:
"Make it easier to create children who use different type of messages".

**Status: P1–P6 complete; P7 refactored at `1a3280ea`, with review items below; P8 remains planned.** An ordinary actor can register a child of a
different message type with `RegisterAsChild`. A caller can ask the parent for the reference with
`AskForChild[M](id)`; a behavior can look it up directly with `MutableActor.getChild[M](id)`.
`Spawn` stays same-type. The system registry now preserves each actor's declared protocol and discovery
tags. Regular local path sends and `Requeue` require equal protocol tags; system messages do not.
Explicit `WrappedMsg` sends now work by path, including across registered systems. The receiver checks
its protocol tag and queues the payload as a regular message. An actor can have a parent and system
of another protocol. It automatically wraps path sends through a differently typed system and checks
the tag before unwrapping a reply; through its own protocol it uses the existing typed route.
Remote routing and conversion are unchanged. Bugs 1–7 have fixes in the sources (see the remaining
gap in bug 4). The whole plan was prototyped in a throwaway copy of the
repository under `/tmp`, so it is known to compile and pass as a whole - see the verification record
at the end for what was run at which stage. The prototype diff is saved (git-ignored) in
`.thinkrail/context/different-message-types-prototype.patch`; it was prepared against `e366b27` and
can serve as a reference while implementing. It is a feasibility prototype, not the
final code: its tests are drafts and it has no Scaladoc.

Revision 2: the type check is tag equality (E1) and the preferred message types are defined (E2).
Revision 3: a regular message travels by path as a `WrappedMsg` (E3), which replaces the generic
routing in `ActorSystem` of revision 2; a wrong-typed message is an unhandled message (E4).

## Goal

1. `Register` and `RegisterAsChild` register a child whose message type differs from the parent's.
2. An `ActorSystem[Msg]` registers actors of any message type; they are discoverable by id and by tags,
   and other actors can send them messages of *their* type (the `LogActor` with `LogMsg` in a system
   of, say, `String` actors).
3. `ActorImpl.children` and `ActorSystem.actorRefs` store `(ActorRef[?], ClassTag[?])` tuples, in the
   fashion of `Behaviors.AnyPF`/`AnyTF`, and the `ClassTag` is used to get the typed reference back
   and to verify that a message sent to an actor is of the actor's type.

4. A regular message can be sent by path to an actor of any message type - in the same system or in
   another one - wrapped in the system message `WrappedMsg`, and is checked against the actor's
   message type when it arrives.

`Spawn` stays the regular path for families sharing one message type and is not changed.

## Decisions

### Decided

| # | Decision |
|---|----------|
| E1 | **The equality rule.** A typed reference is given out, and a message is delivered, only when the `ClassTag` of the requested / sender's message type is *equal* to the stored one - exactly as `Behaviors.getPBeh` does. No subtype relation is honoured and no message value is inspected. |
| E2 | **Preferred message types.** Scaladoc and the specifications recommend, as `Msg`: an enum, a sealed trait hierarchy, or a case class - plus `String` and the primitive types in a few well-defined cases. See D7 for the text. |
| E3 | **`WrappedMsg`.** A regular message sent by path to an actor whose type is not the system's travels as a system message, `WrappedMsg`, and is unwrapped and checked by the receiving actor. `ActorSystem` keeps its typed routing of regular messages; there is no generic routing. See D5. |
| E4 | **A wrong-typed message is an unhandled message.** It is answered with the existing `unhandledMsg` failure (`UnhandledMsgException`); no new failure type. See D4. |

### To confirm

P1 implements C1 and C5, P3 implements C3, P4 implements C4, and P7 implements C2 (widen ownership).

| # | Decision | Recommended | Alternative |
|---|----------|-------------|-------------|
| C1 | Where the `ClassTag` comes from | `Register`, `RegisterAsChild`, `Ref`, and `Requeue` carry it as `(using val msgTag: ClassTag[Msg])` - summoned at the call site, like `Behaviors.registerPBeh` | A `msgTag` member of `ActorRef` itself. Simpler messages, but then the tuples in the maps are redundant, which is not what you asked for |
| C2 | Scope of the child side (P7) | Relax `parent`/`system` to `ActorRef[?]`/`ActorSystem[?]` in `Actor`, `ActorImpl`, `ActorBuilder`. Needed for a differently-typed actor to auto-register, to notify its parent/system when it closes, and to send by path. The `LogActor` skeleton already passes both to `ActorImpl` | Stop at the checkpoint (P6): such actors are built with no parent/system and registered by hand; a closed one stays in the registries until someone sends `Unregister`/`ActorClosed` for it; path sends to them are written by hand as `sys.tell(WrappedMsg(msg), path)` |
| C3 | `MutableActor.getChild[M : ClassTag](id)` (P3) | Add it. Without it the tag stored in `children` is only ever used for the `Ref` response - a behavior has no way to reach a child | Skip it; the registrant keeps the typed ref it registered |
| C4 | A delivered `Requeue` answers `Done` (P4) | Yes. `Done` acknowledges forwarding, not processing by the destination. A retry retains the original reply promise | Keep the silence on success |
| C5 | The tag of `WrappedMsg` | `case WrappedMsg[M](msg: M)(using val msgTag: ClassTag[M])` - summoned where the message is built, like the other tagged cases (C1). The tag is then the type of the value by construction | The pre-P1 form, `WrappedMsg[M](msg: M, mTag: ClassTag[?])`: the tag is a separate argument, and nothing ties it to the value - `WrappedMsg("text", classTag[LogMsg])` passes the check of a `LogMsg` actor and fails later, inside its behavior. Everything else in the plan works with either form |

## Current state (verified)

Baseline at `e23654a`: `scripts/check --clean` - 0 errors, 0 warnings; the seven actor suites - 203
tests pass. The full suite has 673 tests (counted in the prototype runs; I did not run the full suite
at the baseline separately).

### How `Behaviors` does it (the pattern to mirror)

- One registry for all types: `pbehs: ConcurrentHashMap[String, AnyPF]`, where
  `AnyPF = (pf: PartialFunction[(?, MutableActor[?, ?]), Option[Any]], msgTag: ClassTag[?], stateTag: ClassTag[?])`.
- `AnyPF.apply[Msg, State](pf, msgTag, stateTag)` is the single place which erases the types.
- `registerPBeh[Msg, State](pbeh)(using msgTag, stateTag)` takes the tags from the call site.
- `getPBeh[Msg, State](id)(using msgTag, stateTag)` gives the behavior back only when both tags are
  *equal* to the stored ones, and only then casts.

### Where the message type is baked in today

| Site | Today | Consequence |
|------|-------|-------------|
| `ActorImpl.children` (l.42) | `ConcurrentHashMap[String, ActorRef[Msg]]` | children must share the parent's type |
| `ActorImpl.registerAsChild` (l.218) + `RegisterAsChildT` (l.232) | trusted `TypeTest[SystemMsg, RegisterAsChild[Msg]]` | a `RegisterAsChild` of another type is cast blindly to `ActorRef[Msg]` |
| `ActorSystem.actorRefs` (l.26) | `(ActorRef[Msg], Set[ActorTag])` | all registered actors must share the system's type |
| `ActorSystem` `RegisterT`, `RequeueT` (l.80-81) | trusted `TypeTest`s | same blind cast for `Register` and `Requeue` |
| `ActorSystem.tell/ask(msg: into[Msg], path)` (l.214, l.266), `Requeue` (l.169) | `ref.tell(msg)` on `ActorRef[Msg]` | routing assumes the destination takes `Msg` |
| `SystemMsg.Ref[Msg](ref)` | no type information at runtime | every receiver casts: 20 `asInstanceOf[ActorRef[...]]` in the tests |
| `Actor.parent`, `Actor.system`, `ActorImpl` ctor (l.33-34), `ActorBuilder` (l.54-55, l.463-485) | `ActorRef[Msg]`, `ActorSystem[Msg]` | a child cannot have a parent or a system of another type |
| `ActorImpl.ask/tell(msg, path)` (l.146, l.160) | `system.get.ask/tell(msg, path)` | path sends go through the typed system API |
| `LogActor` | `parent: ActorRef[LogMsg], system: ActorSystem[LogMsg]` | can only live among `LogMsg` actors |

What does *not* depend on the message type: everything a parent or a system does to a child
(`Close` on shutdown) and everything a child does to them (`Register` at init, `ActorClosed` at close)
are system messages. That is why the refactoring is mostly mechanical.

### Bugs found during analysis

1. **FIXED.** **`ActorSystem` uses `children.contains(id)`** (l.73 in `removeChild`, l.185 in `spawn`).
   `children` is a `ConcurrentHashMap`, whose `contains(x)` is the legacy `containsValue` - with an id
   it is always `false`. Two consequences:
   - `sys ? Spawn(actorId = <id of an existing child>)` answers `InvalidState` instead of the intended
     `InvalidId` - reproduced against the compiled baseline;
   - a system never removes a closed child from `children`: `super.removeChild` is unreachable, so the
     entry leaks and gets a redundant `Close` when the system shuts down - observed while fixing:
     with only the `spawn` site fixed, the id of a closed child stayed taken.

   `ActorImpl` uses `containsKey` correctly; these two were missed when `children` became a
   `ConcurrentHashMap` in `e23654a`. Both sites now use `containsKey`; the test "a system knows its
   children by id: Spawn with a child's id is InvalidId until the child closes" in `ActorSystemSpec`
   covers both.
2. **FIXED.** Stale docs in `SystemMsg.scala`: the scaladoc listed `NewChild(child)`, and the `trusted`
   scaladoc explained itself with `Spawn[State]`, which has no type parameter any more. The `NewChild`
   entry is gone and the examples use `Register[Msg]`. Two leftovers of the same kind remain, for P8.3:
   the `trusted` scaladoc still speaks of actors "parameterized with the same `Msg` and `State`
   types" (no remaining case has a `State`), and the `Spawn(...)` entry still lists an "initial state".

3. **FIXED.** **`Unregister` of a child left it in the system's `children`.** `ActorSystem` handled
   `Unregister(id)` in a case of its own (`unregisterActor`), removing the actor from `actorRefs` only.
   If the actor was also a child, it stayed in `children`; its later `ActorClosed` was answered with
   `InvalidId` (the id was gone from `actorRefs`) and the `children` entry was never removed. The same
   family as bug 1; it became visible only after bug 1 was fixed.

   The fix (by the maintainer): the special case and `unregisterActor` are removed, so `Unregister`
   falls through to `ActorImpl.processSysEntry`, which treats it as `ActorClosed` - both end in the
   system's `removeChild`, which removes the id from `actorRefs` and from `children`. Consequences:
   - `Unregister` severs the child link at once: the system does not close an unregistered child
     when it shuts down;
   - when an unregistered actor closes later, its `ActorClosed` finds nothing and is logged as
     an invalid id - harmless, and it was the same before for unregistered actors which were not children.

   Covered by the test "Unregister removes a child from the children of the system at once" in
   `ActorSystemSpec`. Its first version - asserting only that the id is free after the child closes -
   failed before the fix; the assertion right after the `Unregister` was added after it.
4. **FIXED, with one gap left.** **The tags of a `Register(asChild = true)` upgrade were dropped.**
   For an already self-registered actor the upgrade branch only added the `children` link - the
   `tags` of the explicit message were ignored and the tags of the self-registration stayed.

   The fix (by the maintainer): the upgrade branch replaces the registry entry with
   `(ref, oldTags ++ tags)` - the **union** of both tag sets, so the actor keeps its own tags and
   gains the tags of the message. Covered by the test "Register with asChild for a self-registered
   actor adds the tags of the message to its own tags" in `ActorSystemSpec` (it fails on the commit
   before the fix).

   The alternative - the tags of the message *replacing* the old ones - was considered and dropped:
   it does not depend on the order of the two registrations, but every upgrade without tags
   (`Register(ref, asChild = true)`, as in `Utils.sysChild`) would wipe the actor's own tags.

   The upgrade also checks that the registered owner and the incoming reference identify the same
   actor. Local references compare the underlying actor by identity, so a new wrapper from an explicit
   registration works. For opaque references, only the same reference instance can upgrade. A
   different actor gets `InvalidId` without changing the stored reference, tags, or child link.

   **Remaining gap: the opposite order still loses tags.** If the explicit `Register(asChild = true)` is processed
     *before* the self-registration, the self-registration is a plain `Register` for a taken id and is
     refused with `InvalidId` - the actor's own tags (`ActorBuilder.withTags`) never arrive. Reproduced
     by sending the two messages by hand in that order: the actor is found by the tags of the explicit
     message and not by its own. The self-registration is sent first, so this needs the two messages
     to be reordered (`Issues.md` #1); I have not seen it happen on its own.

   P4.2 rewrites this branch for the tagged entries; preserve the owner check and the tag union.
5. **FIXED.** **`SysRequeueT` was an unnecessary trusted `TypeTest`.** `SysRequeue` has no type
   parameters, so a plain `case (rq: SysRequeue, p)` is fully checked. The given is removed and the
   case is matched with the plain type pattern (by the maintainer).
6. **FIXED (tests). Un-asserted `waitFor`s in `ConversionActorSpec` hid timeouts.** Asserting the
   original waits exposed four failures in one run: the expected values arrived, but in a different
   order (`Issues.md` #1). The suite now asserts every wait and checks converted values and their
   counts without requiring independent sends to arrive in order. The piped ask reply is awaited
   separately; observing the request does not mean its reply callback has run.
7. **FIXED (tests). Two lifecycle tests depended on timing.** `ActorSpec` now awaits `Done` from
   both `AddOnUnpause` and `RemoveOnUnpause` before asking the actor to unpause. `ActorSystemSpec`
   obtains both children's close signals before closing the system so it cannot miss a notification
   during signal creation. `sysChild` now requires a successful registration reply for the expected
   actor ID. The production race in `isClosedSignal` when observed concurrently with close is unchanged.
8. **EXPLAINED - not a bug.** **One test took 593 s once.** In one baseline run `ActorSystemSpec` took
   638 s because "a tag query returns NoRefFound after the tagged actor is unregistered" took 593 s.
   The machine was asleep: the power log (`pmset -g log`) has "Entering Sleep state due to 'Idle
   Sleep'" at 09:35:58 of that day, lasting 595 seconds - in the middle of that run. The same thing
   stalled later runs until they were started under `caffeinate`. Nothing to fix in the library or
   in the test; a long unattended run on a laptop should be started with `caffeinate -is`.

---

## Design

### D1. The registry entry

In `ActorRef.scala`, next to the reference types:

```scala
private[actors] type AnyActorRef = (ref: ActorRef[?], msgTag: ClassTag[?])

private[actors] object AnyActorRef {
	inline def apply[Msg](ref: ActorRef[Msg])(using msgTag: ClassTag[Msg]): AnyActorRef = (ref, msgTag)

	extension (entry: AnyActorRef) {
		inline def id: String = entry.ref.id

		// typed retrieval, like getPBeh: only for an equal tag
		def as[M](using ct: ClassTag[M]): Option[ActorRef[M]] =
			if (entry.msgTag == ct) Some(entry.ref.asInstanceOf[ActorRef[M]]) else None

		// the Ref message, carrying the tag
		def toRef: SystemMsg.Ref[?] =
			SystemMsg.Ref[Any](entry.ref.asInstanceOf[ActorRef[Any]])(using entry.msgTag.asInstanceOf[ClassTag[Any]])
	}
}
```

- `children: ConcurrentHashMap[String, AnyActorRef]`.
- `actorRefs: ConcurrentHashMap[String, (entry: AnyActorRef, tags: Set[ActorTag])]` - nested, so the
  same entry value goes into both maps of a system and the extensions work on both. (A flat triple
  `(ref, msgTag, tags)` is the alternative; it needs the helpers twice.)
- The two `?` of the tuple are not connected for the compiler, exactly as in `AnyPF`. These two
  methods hold the only casts on references; everything else goes through `as`.

### D2. Two rules for the tag (E1)

1. **Registration accepts any type.** The tag is stored, nothing is compared.
2. **Everything else needs equal tags.**
   - *Typed retrieval*: `entry.as[M]` and `Ref.as[M]` give the reference only for `M` equal to the
     stored tag.
   - *Delivery*: a message routed to an actor reaches it only when the sender's declared message
     type is equal to the actor's. It is checked in one of two places, by the way it travels:
     - a typed send - `sys.tell(msg: Msg, path)`, a `Requeue` - is checked by the system, against
       the registry entry: the same `as[M]`, with the sender's tag;
     - a wrapped send - a `WrappedMsg` (D5) - is checked by the receiving actor, against its own tag.

What follows from the rule:

- The check compares *declared* types; the message value is never inspected. No special case for
  primitive types. A wrapped request and its reply are checked separately.
- Related types are different types. An actor of `Any`, or an actor whose `Msg` is one case of
  a hierarchy (`ActorBuilder[Circle]` under `sealed trait Shape`), is not reachable by path from
  a `Shape` sender. Actors which talk to each other declare the same `Msg` - the root of the hierarchy.
- The tag is taken where the message container is built. `tell`/`ask` have the expected type `Msg`,
  so any argument works. Only a site *without* an expected type infers the tag from the argument:
  a `Requeue(actorId, msg)`, `SystemMsg.wrap(msg)`, `inform(msg, path)` or `inquire(msg, path)`, for example.
  - an enum case is typed as its enum: `WrappedMsg(Note.Text("x"))` carries the tag of `Note`;
  - a case class of a sealed trait is typed as itself: `WrappedMsg(Circle(1))` carries the tag of
    `Circle` and is rejected by a `Shape` actor; with the root type - `WrappedMsg[Shape](Circle(1))` -
    it is delivered.

  Declare a child that handles shapes as `ActorBuilder[Shape]`, not `ActorBuilder[Circle]`.
  `actor.inquire[Shape](Circle(1), path)` sends a valid case under the root tag and returns a
  `CloseableFuture[Shape]`. For a wrong-protocol test use an unrelated type, e.g. `String`.
  A deliberately malformed wire tag tests a different property from an invalid payload.

### D3. `SystemMsg`

```scala
case Register[Msg](actor: ActorRef[Msg], tags: Set[ActorTag] = Set.empty, asChild: Boolean = false)(using val msgTag: ClassTag[Msg])
case RegisterAsChild[Msg](actor: ActorRef[Msg], tags: Set[ActorTag] = Set.empty)(using val msgTag: ClassTag[Msg])
case Ref[Msg](ref: ActorRef[Msg])(using val msgTag: ClassTag[Msg])
case Requeue[Msg](actorId: String, msg: Msg, tryNumber: Int = 0)(using val msgTag: ClassTag[Msg])
case WrappedMsg[M](msg: M)(using val msgTag: ClassTag[M])      // C5; see D5
```

Verified on Scala 3.9.0: the `using val` clause is legal on an enum case, the default arguments keep
working, `case Ref(ref)` patterns keep compiling (the pattern covers the first parameter list only),
and equality ignores the tag.

- `Register`/`RegisterAsChild` are matched with `case (reg: Register[?], p)` - a wildcard type pattern
  is fully checked at runtime. `Requeue` is matched with a type variable pattern,
  `case (rq: Requeue[m], p) => requeue[m](rq, p)`, which gives the handler a typed `Requeue[M]` with
  its `ClassTag[M]` and no cast (verified, no warning). The trusted `RegisterT`, `RegisterAsChildT`,
  and `RequeueT` are deleted - three blind casts go away.
- `Ref` gets a typed accessor in `object SystemMsg`, found without an import:
  `extension (r: Ref[?]) def as[M](using ClassTag[M]): Option[ActorRef[M]]`.
  This is what the next task needs: an actor receiving a `Ref` asks `r.as[LogMsg]`.

### D4. The failure for a wrong-typed message (E4)

No new failure type: a message of the wrong type is an unhandled message, reported through the
existing `UnhandledMsgException` / `unhandledMsg` / `respondUnhandledMsg`. One function gives the
text, so the two places which check (D2) report alike:

```scala
// in object AnyActorRef
def mismatch(actorId: String, expected: ClassTag[?], msg: Any): String =
	s"actor $actorId works with messages of the type $expected and can't take: $msg"
```

`tell` logs through `Logger.error` (no promise); `ask` returns the failed future; an asked `Requeue`
fails its promise. Nothing reaches the behavior of the destination. Note where a wrapped `tell` of
the wrong type is reported: in the log of the *receiving* side - the sender does not learn of it.

### D5. `WrappedMsg` and the child side (E3; P5, P7)

`WrappedMsg` is a regular message carried as a system message. System messages are routed by
`ActorSystem.tell/ask(msg: SystemMsg, path)` and across `RemoteSystem` whatever the message types of
the systems and actors on the way, so a wrapped message reaches every actor a path can name - also
an actor in another system (which revision 2 could not do). The regular-message routing of
`ActorSystem` stays typed, exactly as today.

The rules:

1. **The receiving actor checks.** It compares the envelope's `msgTag` with its own tag: equal - the message joins
   its regular messages; not equal - the failure of D4. The systems on the way do not look inside.
2. **Unwrapping submits a regular message; it does not run the behavior.** The receiver publishes the
   payload to `msgStream`. The behavior may process it in the same beat or a later one. A paused actor
   can unwrap the envelope, but does not process the payload until it resumes.
3. **An asked wrapped message is answered with a wrapped answer.** The receiver uses `SystemMsg.wrap`
   with its declared protocol. `Actor.inquire[M]` checks the reply tag before returning the payload.
   A bare or differently tagged reply returns a failed `CloseableFuture` via `unhandledMsg`; this
   branch neither throws explicitly nor logs. A fire-and-forget rejection logs instead (D4).
4. **A wrapped message is for its addressee only.** `ActorSystem.ask(msg: SystemMsg, path)` hands
   a system message for a local actor it does not know to the system itself. For a `WrappedMsg` that
   is wrong - the system would answer a message meant for somebody else (reproduced in the
   prototype) - so it fails with `InvalidId`. (`tell` needs nothing: it retries with `SysRequeue`
   and then gives up.)
5. **Ordinary `tell`/`ask` wrap only when they have to.** A path send through a system of the actor's own message
   type stays a typed send, so nothing changes for the existing code - in particular the conversion
   at a `ConversionRemoteSystem` bridge keeps applying. A wrapped message is never converted.
6. **Completion after shutdown is not guaranteed.** If a wrapped ask is still pending when the receiver
   shuts down, its future may succeed, fail, or remain pending indefinitely. Callers must not rely on
   shutdown to produce either a reply or a failure.

The child side: `parent: Option[ActorRef[?]]` and `system: Option[ActorSystem[?]]`. Everything
a parent or a system does with a child, and a child with them, is a system message - except one
thing, the path forwarding in `ActorImpl.tell/ask(msg, path)`, and that is rule 5.

How a message gets wrapped:

- Inside a behavior nothing changes: `a.tell(msg, path)` / `a.ask(msg, path)` wrap on their own when
  the system is of another type.
- To select a protocol explicitly, use `actor.inform[M](msg, path)` or `actor.inquire[M](msg, path)`
  on an `Actor` (including an `ActorSystem`). Both **always** wrap, even for matching protocols;
  omitting the path addresses the actor itself. Prefer ordinary typed sends for conversion bridges.
- `Actor` now routes system messages by path too. An `ActorRef` still addresses just one actor:
  use its typed `!`/`?` or send an explicit `WrappedMsg`.

When to use which: a typed reference (`Ref.as[M]`, `getChild[M]`) for an actor one talks to regularly -
it is checked once, at retrieval, and by the compiler from then on; a wrapped message for a send by
path. `ref ! WrappedMsg(msg)` on an untyped reference compiles for any message and is checked per
message, at the far end.

### D6. Not changed

- The `systems` map, `RemoteSystem[Msg]`, `RegisterSystem`, `ConversionRemoteSystem`, and the typed
  regular-message routing of `ActorSystem`.
- A `Ref` for an actor of another system is still a `RemoteActorRef` typed and tagged with the
  *local* system's `Msg` (`Ref(RemoteActorRef(..., toRemote))`). So there is no typed reference to
  a remote actor of another type: it is reached by path, with a `WrappedMsg`. A typed remote
  reference which wraps is a follow-up, with the TODO item "The ability to register actors from
  another actor system".
- `Spawn`, `AskForRef`, `AskForRefAsync`, `AskForSystem*` signatures.

### D7. The preferred message types (E2)

The type checks see only what a `ClassTag` sees - the erased class of the declared `Msg` - and compare
it for equality. That is exact for a closed, non-generic type, so this is what the documentation
recommends. The statement below is the source for the Scaladoc (P7) and for the specifications when
they are written (the repository has no spec files yet; TODO item "Write specs and Scaladoc").

> **Message types.** Declare the message type of an actor as one of:
> - an **enum** - the default choice;
> - a **sealed trait hierarchy** of case classes and case objects - `Msg` is the sealed root;
> - a single **case class**, when the actor takes one kind of message.
>
> The type must not be generic. Actors which exchange messages declare the same `Msg`: for a hierarchy
> that is always its root, never one of its cases.
>
> `String` and the primitive types are fine where the value is the whole message:
> - `Unit` - a trigger: the actor is only told to act, everything else is in its state;
> - `Int`, `Long`, `Double` - a stream of plain numbers: a counter, an accumulator, measurement samples;
> - `Boolean` - a switch;
> - `String` - lines of text, and prototypes and tests.
>
> As soon as an actor needs two kinds of messages, or the meaning of the value is not obvious from
> its type, make it an enum.
>
> Not recommended: generic types (`List[X]`, `Option[X]`, `Either[A, B]`, tuples, generic case
> classes) - their type arguments are erased, so `List[Int]` and `List[String]` count as one message
> type; `Any`/`AnyRef` and open (non-sealed) hierarchies.

Notes for the wording:

- The list of the primitive cases is my proposal - adjust it to taste.
- An enum has one advantage over a sealed trait worth a sentence: its cases are typed as the enum
  wherever they are built (D2).
- The existing tests fit: `String`, `Int`, `Unit` in most of them, `enum MyMsg`, `sealed trait Proto`
  and the case classes `MsgA`/`MsgB` in `ConversionActorSpec`.
- Nothing enforces the recommendation; a discouraged type keeps working within the limits above.

---

## The plan

Every phase ends with `scripts/check --clean` at 0 errors and no new warnings, and the listed suites green.
The old `ActorSpec.scala:280` warning in the prototype record is historical, not a warning allowance.
Follow the production rule in `AGENTS.md`: never throw exceptions, including in callbacks. Return
request failures through the future/promise; log errors for sends that have no reply channel.
Suites below are in `io.github.makingthematrix.signals3.actors`; the unrelated-flaky rule of AGENTS.md
applies (one rerun). Write tests without `try`, `catch`, or `finally`: let unexpected exceptions
fail the test directly. Assert expected protocol failures explicitly.

### P0. Baseline

`scripts/check --clean`, then `scripts/spec 'io.github.makingthematrix.signals3.actors.*'`: 206 tests
(the 203 of `e23654a` and the three regression tests of the bugs 1, 3, and 4), about 2 minutes.

### P1. `SystemMsg`: the tagged cases

1. `SystemMsg.scala`: add `(using val msgTag: ClassTag[Msg])` to `Register`, `RegisterAsChild`, `Ref`,
   and `Requeue` (D3).
2. `WrappedMsg`: change the case in the sources to `WrappedMsg[M](msg: M)(using val msgTag: ClassTag[M])`
   (C5). Nothing uses it until P5.
3. `object SystemMsg`: add the `as[M]` extension on `Ref[?]`.
4. `src/test/.../actors/Utils.scala`: `sysChild[Msg, State]` -> `sysChild[Msg : ClassTag, State]`. It is
   the only compile error in the whole code base: every other call site is concrete or already has a
   `ClassTag[Msg]` in scope (`ActorImpl`, `ActorSystem`, including the two `Requeue`s the system builds).

Nothing else changes yet - the old trusted `TypeTest`s still compile.
Verify: `scripts/check --clean`; `ActorSpec`, `ActorSystemSpec`.

### P2. `AnyActorRef` (additive)

1. `ActorRef.scala`: the `AnyActorRef` type and object, as in D1, with the `mismatch` text of D4.
2. Scaladoc for it, in the style of the `AnyPF` comments in `Behaviors`, stating the two rules of D2.

Verify: `scripts/check --clean` (nothing uses the new code yet; `private[actors]` members do not trip
`-Wunused`).

### P3. `ActorImpl.children`

1. `children: ConcurrentHashMap[String, AnyActorRef]`; `import AnyActorRef.*` in the class.
2. `registerAsChild` stores the reference and its declared tag with `putIfAbsent`, returning the tagged
   `Ref` on success or `InvalidId` if the id is taken.
3. `processSysEntry` matches `RegisterAsChild[?]` and passes `reg.ref` and `reg.msgTag` together.
   **Keep the `RegisterAsChildT` given for now** - `ActorSystem` still uses it until P4.
4. `spawn`: `children.put(child.id, AnyActorRef(child))` (the child has the parent's type).
5. `shutdown`: `children.values.asScala.foreach(child => child.ref ! SystemMsg.Close)`.
6. `ActorSystem`, the minimum to keep it compiling: the two `children.put(ref.id, ref)` in `register`
   become `children.put(ref.id, AnyActorRef(ref))`.
7. (C3) `MutableActor.getChild[M](id)` looks up a direct child and returns `Some(ref)` only when
   its declared message tag equals the requested tag. `SystemMsg.AskForChild[M](id)` exposes the
   lookup through the parent's mailbox.

**Which lookup to use depends on where the caller runs:**

- **On the test thread, prefer messages.** Use `Utils.getChild[ParentMsg, ChildMsg](parent, id)`
  to send `AskForChild[ChildMsg](id)` and wait for the reply, rather than calling the parent's
  method directly. To assert a specific protocol failure, ask the parent and check the reply directly.
- **Inside a PF/PBeh, never block waiting for an ask**, including in behaviors defined by tests.
  Use the supplied `MutableActor`'s `getChild[ChildMsg](id)` directly. It reads the local registry
  without sending a message; the parent cannot process a queued lookup while its current behavior
  is waiting for that lookup to finish.

Tests - a new suite `DifferentMessageTypesSpec` with message types of its own (an enum and a small
sealed trait hierarchy; not `LogMsg`, so it does not depend on the next task). Per AGENTS.md: ids
unique to the suite (`dmt-...`), no `Behaviors.reset()`, results of `Register*` asserted, `waitFor`
wrapped in `assert`.
- `RegisterAsChild` with a child of another type answers a `Ref` whose `msgTag` is the child's;
  `r.as[Child]` is defined and delivers, `r.as[Parent]` is empty.
- A second `RegisterAsChild` with the same id fails with `InvalidIdException`.
- Closing the parent closes the child of another type.
- `getChild[M]`: defined for the right type, empty for the wrong type and for an unknown id; a behavior
  sends to the child through it; a spawned child is found under the parent's type.

Verify: `scripts/check --clean`; `DifferentMessageTypesSpec`, `ActorSpec`, `ActorIntegrationSpec`,
`ActorSystemSpec`. Until P4 a system still takes the type of a `Register`/`RegisterAsChild` on trust.

### P4. `ActorSystem.actorRefs`, the checked routing, the `contains` fix

1. `actorRefs: ConcurrentHashMap[String, (entry: AnyActorRef, tags: Set[ActorTag])]`; the lookup helper
   returns `Option[AnyActorRef]`.
2. `register(entry: AnyActorRef, tags, asChild, p)`: preserve the existing actor-identity guard for
   child upgrades and additionally require `existing.entry.msgTag == entry.msgTag`. A matching tag
   alone does not prove identity. Retain the existing entry, merge its discovery tags with `tags`,
   and answer with the registered entry's `toRef`.
3. `processSysEntry`: `case (reg: Register[?], p)` and `case (reg: RegisterAsChild[?], p)`; delete
   `RegisterT` and `RequeueT` here and `RegisterAsChildT` (plus the `TypeTest` import) in `ActorImpl`.
4. `AskForRef` / `AskForRefAsync`, by id and by tags: `respond(p, entry.toRef)`, `sender ! entry.toRef`.
   The remote branches and `AskForSystem*` compile unchanged and pick up the system's own tag.
5. The typed routing, local branches - the equality rule through `as`:
   ```scala
   private def tellLocal(actorId: String, msg: Msg): Unit = actorRef(actorId) match {
   	case Some(entry) => entry.as[Msg] match {
   		case Some(ref) => ref.tell(msg)
   		case None      => respondUnhandledMsg(None, mismatch(entry.id, entry.msgTag, msg))
   	}
   	case None => this ! Requeue(actorId, msg)
   }

   private def askLocal(actorId: String, msg: Msg): CloseableFuture[Msg] = actorRef(actorId) match {
   	case Some(entry) => entry.as[Msg] match {
   		case Some(ref) => ref.ask(msg)
   		case None      => unhandledMsg(mismatch(actorId, entry.msgTag, msg))
   	}
   	case None => invalidId(actorId)
   }
   ```
   They replace the three `tell` and the two `ask` local branches of `tell/ask(msg: into[Msg], path)`.
6. `Requeue`: `case (rq: Requeue[m], p) => requeue[m](rq, p)` with
   ```scala
   private def requeue[M](rq: Requeue[M], p: Option[Promise[SystemMsg]]): Unit = {
   	given ClassTag[M] = rq.msgTag
   	actorRef(rq.actorId) match {
   		case Some(entry) => entry.as[M] match {
   			case Some(ref) => ref.tell(rq.msg); respondDone(p)          // C4
   			case None      => respondUnhandledMsg(p, mismatch(entry.id, entry.msgTag, rq.msg))
   		}
           case None if rq.tryNumber < 2 => systemStream ! (Requeue[M](rq.actorId, rq.msg, rq.tryNumber + 1), p)
   		case None                     => respondInvalidId(p, rq.actorId)
   	}
   }
   ```
   `SysRequeue` and the `SystemMsg` overloads of `tell`/`ask`: `entry.ref.tell(msg)` / `entry.ref.ask(msg)`,
   no check - every actor takes system messages.
7. The system's self-registration: `actorRefs.put(id, (AnyActorRef(LocalActorRef(this)), tags))`.
8. ~~Bug 1: `children.contains` -> `children.containsKey` in `removeChild` and `spawn`.~~ Done ahead
   of the plan.
9. Update the comment above the remaining trusted `TypeTest`s (after this phase only `RegisterSystemT`
   is left - `SysRequeueT` is already gone, bug 5).

Tests, added to `DifferentMessageTypesSpec`:
- An actor of another type registered with `Register(ref, Set(ActorTag.Log))` is found by id and by
  tags; the `Ref` carries its tag; `as` of the right type delivers with `!` and `?`, `as[String]` is empty.
- The system's own `Ref` carries the system's tag.
- `Register(asChild = true)` of another type: closing the system closes the actor.
- `sys.tell(<Msg>, Local(id))` to an actor of another type: nothing is delivered, an error is logged
  (`CapturingLogger`), the actor stays usable. `sys.ask(...)` fails with `UnhandledMsgException`.
- `Requeue` of the wrong type fails with `UnhandledMsgException`; of the right type it is delivered to
  the differently-typed actor and answers `Done`.
- The declared type decides (D2): an enum case in a `Requeue` is delivered; a case class of a sealed
  trait is rejected unless ascribed to the root; the typed reference takes both.
- Equal, not related: an actor of `Any` is not reachable by path from the system's type, and still
  works through its typed reference.
- A system of a primitive type (`Int`) routes `ask(41, Local(id))` - primitives are among the
  preferred types (D7).
- The upgrade guard: `Register(asChild = true)` with a taken id and another type fails with `InvalidId`.
- ~~Bug 1: `sys ? Spawn(actorId = <existing child>)` fails with `InvalidIdException`.~~ Already in
  `ActorSystemSpec`.
- `AskForRefAsync` delivers a `Ref` with the right tag (extend `CapturingActor`, see P8).

Verify: `scripts/check --clean`; all actor suites.

**After P4 the goals 1-3 are met** for actors registered by message.

### P5. `WrappedMsg`: the receiving side

Independent of C2: after this phase a regular message reaches a registered actor of any type by
path - `sys.tell(WrappedMsg(msg), path)` - in the same system or in a registered one.

1. `ActorImpl.processSysEntry` delegates to `unwrap`. When the tags match, it publishes the payload
   to `msgStream`. For asks, a successful regular reply is wrapped and a failure is propagated;
   completion after shutdown is subject to rule 6 of D5.
2. `ActorSystem.ask(msg: SystemMsg, path)` rejects a wrapped ask to a missing local actor with
   `InvalidIdException`. Other system messages retain their existing fallback, and paths explicitly
   addressed to the system still reach it.

Tests, added to `DifferentMessageTypesSpec`:
- A wrapped `tell` and `ask` by path to an actor of another type than the system's: delivered; the
  answer of the `ask` is a `WrappedMsg` with the actor's tag.
- A wrapped message of the wrong type: `ask` fails with `UnhandledMsgException`, nothing is delivered.
- A paused actor holds a wrapped message and processes it after `Unpause`.
- For a hierarchy-based protocol, test delivery of a case under the root tag; use an unrelated
  protocol for a rejected request. See the P7 review items for the current test fixture.
- An asked `WrappedMsg` for an unknown actor fails with `InvalidIdException` - on a system which has
  a behavior and the same message type, so that a system taking the message itself would answer it.
- A wrapped `tell` to an actor which registers a moment later is delivered (`SysRequeue`).

Verify: `scripts/check --clean`; all actor suites.

### P6. Checkpoint

`scripts/spec 'io.github.makingthematrix.signals3.actors.*'`, then `sbt test`. A good point to commit,
and to stop if C2 is answered with "not now".

### P7. The child side: a parent and a system of another type (C2)

1. `Actor.parent` and `Actor.system` expose `Option[ActorRef[?]]` and `Option[ActorSystem[?]]`.
2. `ActorImpl` applies rule 5 of D5 only when forwarding through its system. A wrapped ask must
   return a `WrappedMsg` with the actor's declared tag; a bare or differently tagged reply fails with
   `UnhandledMsgException`. Self-addressed messages keep using the actor's own mailbox.
   The init `Register`, the two `ActorClosed`, and `spawn` are unchanged.
3. `ActorBuilder`: the `parent`/`system` fields and the `copy` parameters; `withParent[P](parent: Actor[P, ?])`,
   `withParent(parent: ActorRef[?])`, both `withParentIf`, `withSystem(system: ActorSystem[?])`, both `withSystemIf`.
4. `Actor` exposes path-taking `tell`/`ask` for `SystemMsg`. Ordinary actors handle self paths locally
   and delegate other paths to their system; without one, tell logs and ask returns `wrongPath`.
   `ActorSystem` resolves registry entries and registered peers. Its missing-local-actor fallback for
   ordinary system asks is unchanged; wrapped asks must not fall back to the system (D5.4).
   `ActorPath.Direct` is now `Local("")`, not a third path variant. `parse("")` still returns `Direct`.
5. `LogActor` accepts `parent: ActorRef[?]` and `system: ActorSystem[?]` while retaining `LogMsg` as its own protocol.

Tests, added to `DifferentMessageTypesSpec`:
- An actor of another type built with `.withSystem(sys)` and tags registers itself (found by tags, typed
  `as`), and after it closes `AskForRef` fails with `InvalidIdException`.
- A child of another type built with `.withParent(parent)` and registered with `RegisterAsChild`: after
  the child closes, the same id can be registered again (before P7 it stays taken).
- Path sends from the behavior of an actor of another type: `tell` and `ask` to an actor of its own
  type are delivered and answered; `ask` to an actor of the system's type fails with
  `UnhandledMsgException`.
- The same across two systems: two actors of another type, one in each system, `tell` and `ask`.
- A child spawned by an actor of another type registers in the system under its parent's type.

Verify: `scripts/check --clean`; all actor suites. `ConversionActorSpec` and `ActorSystemRemoteSpec`
must pass unchanged: actors of the system's own type keep the typed path, the conversion bridges
included.

**P7 review items (`1a3280ea`):**
- Keep the typed-system cast on `ActorSystem`, not `ActorImpl`. Equal tags prove the protocol, not
  that an ordinary actor is a system. Current routing only calls `typed` on `system.get`.
- Exercise public `inform[ChildMsg]`/`inquire[ChildMsg]` with a `ChildMsg` receiver and a `Note`
  payload; retain `String` for the wrong-protocol case. The refactored test uses a `Note` receiver.
  Keep malformed-reply tests separate. Cover `Local("")` as direct, and the new ordinary-actor
  system-message path overloads (self, forwarded, no system).
- Clean compile: 0 errors, 1 warning (unused `awaitCF` import in `DifferentMessageTypesSpec`).
  The five focused suites passed 125/125 on this revision; rerun all actor suites after changes.

### P8. Test helpers, docs, TODO, full run

1. `actors/Utils.scala` in the tests: replace the blind casts with the checked accessor in `awaitRef`,
   `remoteRef`, both `spawn`, `refByTags`, `awaitRefByTags`, `systemRef`, and `CapturingActor`
   (`case (r: Ref[?], p) => receivedRef = r.as[Msg]...`). `awaitRef` and `spawn` get `Msg : ClassTag`.
   All 206 existing tests then verify the tag of every `Ref` the system hands out. (The 12 casts inside
   the spec files can stay or follow.)
2. **The preferred message types (E2, D7).** Put the statement of D7:
   - in full into the class scaladoc of `Actor` (a "Message types" section), with `@tparam Msg`
     pointing to it;
   - as a short form with a link to `Actor` in `@tparam Msg` of `MutableActor`, `ActorImpl`,
     `ActorBuilder` (class and `apply`), in the scaladoc of `ActorRef` and `ActorSystem` (both have
     none today), and in the `Register`/`RegisterAsChild`/`Ref` entries of the `SystemMsg` scaladoc;
   - the "same `Msg`, the root of the hierarchy" sentence where the equality rule is visible to the
     user: `Ref.as`, `MutableActor.getChild`, `WrappedMsg`;
   - the declared-type note of D2 in `Requeue`, `WrappedMsg`, `Actor.inform` and `Actor.inquire`;
     document the direct default, the reply type, and the failed-future versus log distinction.
   For the specifications: there are none in the repository yet, so add a sub-item to the TODO entry
   "Write specs and Scaladoc" - "message types: the statement of D7 in DifferentMessageTypes.md" - so
   it is carried over when they are written.
3. Other docs: `SystemMsg` scaladoc (the two leftovers of bug 2, the `Requeue` answer of C4, and an
   entry for `WrappedMsg` with the rules of D5 a user sees: who checks, the wrapped answer, no
   conversion, when to prefer a typed reference), `Actor.parent`/`system`,
   `ActorBuilder` class scaladoc, `ActorSystem` comments. Optionally a line in AGENTS.md "Testing Notes":
   generic test helpers building `Register`/`Ref` need `Msg : ClassTag`, and two tags are compared with
   `assert(a == b)` - munit's `assertEquals` refuses `ClassTag[?]` against `ClassTag[X]`.
4. `TODO.md`: move "Simplify ActorSystem and maybe unite it with ActorRef" and "Make it easier to create
   children who use different type of messages" to Done.
5. `scripts/check --clean`, then `sbt test` (676 existing + the new suite).

---

## API changes in one place

| Change | Kind |
|--------|------|
| `Register`, `RegisterAsChild`, `Ref`, `Requeue` need a `ClassTag[Msg]` where they are built | source-compatible at concrete call sites; generic code needs `Msg : ClassTag` |
| `WrappedMsg[M](msg)` - a regular message as a system message, for sends by path (E3) | new |
| `Ref.as[M]`, `MutableActor.getChild[M]`, `AskForChild[M]` (C3) | new |
| `Actor.inform[M]` / `inquire[M]` | new explicit wrapped tell / checked wrapped ask |
| `Actor.tell` / `ask` for `SystemMsg` take a path; one-argument calls use `Direct` | custom `Actor` implementations must implement the path overloads |
| `ActorPath.Direct` is `Local("")` | `case Local(id)` now also matches `Direct`; match the stable value first when distinguishing it |
| A path send or a `Requeue` to an actor of another declared message type is rejected with `UnhandledMsgException` instead of delivered blindly (E4) | behaviour |
| An asked `Requeue` answers `Done` when delivered (C4) | behaviour |
| `sys ? Spawn(<existing child id>)` answers `InvalidId`; a system drops its closed children | bug fix - already in the sources |
| `Actor.parent`/`system`, `ActorBuilder.withParent`/`withSystem` take any message type (P7) | source-breaking only for code which sends *regular* messages through `actor.parent`/`actor.system`; nothing in the repository does |
| The preferred message types are documented (E2) | docs |

## Risks and traps

- **Equal means equal.** Related message types - a hierarchy root and one of its cases, `Any` and
  anything - do not reach each other by path, and a hand-made `WrappedMsg` or `Requeue` of a sealed
  trait's case class needs the root type (D2). This is by design (E1); the documentation of D7 is what keeps users out of it.
- **`ClassTag` sees erased classes only**, as in `Behaviors`: `ActorRef[List[Int]]` and
  `ActorRef[List[String]]` have equal tags; `Int` and `java.lang.Integer` have different ones. Covered
  by the "not generic" recommendation of D7, not by code.
- **The tag is as good as the declared type at the call site**, and with the equality rule nothing
  looks at the message value: a reference obtained by a blind `asInstanceOf[ActorRef[X]]` and then
  registered carries the tag of `X`, and messages of `X` will be delivered to it. The same trust model
  as `Behaviors`. Using `Ref.as` instead of the cast closes the loop.
- **A wrapped message is not converted.** System messages pass a `ConversionRemoteSystem` as they
  are, so a `WrappedMsg` of the sender's type arrives unconverted and is rejected by an actor of the
  other type. Rule 5 of D5 keeps the existing typed sends on the converting path; a hand-made
  `WrappedMsg` across a bridge must carry the destination's type.
- **A wrong-typed wrapped `tell` is silent for the sender** - it is logged where it arrives (D4).
  Use `ask`, or a typed reference, where that matters.
- **The fallback of `ask` for an unknown actor**: see rule 4 of D5 and P5.2.
- **Wrapped and direct messages have no guaranteed relative order.** A direct regular message can
  reach the behavior before a wrapped one sent earlier (rule 2 of D5).
- **Tag queries are not type-aware.** `AskForRef(tags = Set(ActorTag.Log))` returns the first match; if
  a `String` actor carries the `Log` tag too (the existing tests do that), the asker may get a `Ref` for
  which `as[LogMsg]` is empty. See the follow-ups.
- **Message reordering** (`Issues.md` #1) is unchanged; new tests must not rely on the order of two `!`.
- Between P3 and P4 the system still casts `Register`/`RegisterAsChild` blindly - do not stop there.

## Possible follow-ups (not in this plan)

- A type filter on the lookups, e.g. `AskForRef(..., msgTag: Option[ClassTag[?]])`, so "the actor tagged
  `Log` which takes `LogMsg`" is one query.
- A warning at registration for a discouraged message type: `Any`/`AnyRef`, or a generic class
  (`msgTag.runtimeClass.getTypeParameters.nonEmpty`) - the part of D7 a `ClassTag` can detect.
- A typed view of the parent (`parentAs[M]`), which needs the parent's tag in the child - the same
  tuple once more.
- A typed reference to a remote actor of another type: a `RemoteActorRef[M]` which wraps what it
  sends, built from the tag the peer's `Ref` carries (D6).
- `Requeue` as `SysRequeue(actorId, WrappedMsg(msg))`: the not-yet-registered case would use the one
  mechanism, and `Requeue`, its tag, and its handler could go. Not prototyped.
- A send of a message of *another* type from inside a behavior - `a.tellTo[M](msg, path)`, sugar for
  `a.system.foreach(_.tell(WrappedMsg[M](msg), path))`.
- The gap left in bug 4 and the production `isClosedSignal` race identified while investigating bug 7.

## Verification record of the prototype

Throwaway copy under `/tmp`, Scala 3.9.0, sbt 1.13.0.

Revision 3 (this plan: the equality rule, `WrappedMsg` in the C5 form, `unhandledMsg`), on top of
the sources with the bugs 1-5 fixed:

- Everything (P1-P7 + P8.1): a clean compile with 0 errors and the one known warning
  (`ActorSpec.scala:280`); full `sbt test` 693 tests - 692 passed, and the one which failed was the
  flaky `ActorSpec` "AddOnUnpause and RemoveOnUnpause via system messages" (bug 7), which passed when
  `ActorSpec` was run again. 676 of the tests are the existing ones, 17 are new.
- With `WrappedMsg` in the form the sources have today (the alternative of C5), before the switch to
  the C5 form: actor suites 222 tests, same result (the same flaky test, passing on rerun).
- Rule 4 of D5 was reproduced first: without the guard, a wrapped `"x"` asked of a nonexistent
  actor was answered by the behavior of the system (`WrappedMsg("sys: x")`).
- The intermediate states of this revision were **not** built one by one. For revision 2 they were
  (P1 alone; P1-P3 compiled; P1-P4 with the actor suites), and P1-P4 differ from it only in the
  failure type (D4) and the extra `WrappedMsg` case. P5 on its own (before P7) was not run.

Earlier revisions, superseded, diffs not kept: revision 1 (a per-message instance check) passed
684/684; revision 2 (the equality rule with a generic `route`/`routeAsk` in `ActorSystem`) passed
685/685, and its P1-P4 state 212/212 in the actor suites.

Other facts checked:

- Language-level, on 3.9.0: the `using val` enum cases, the wildcard and the type variable patterns,
  the named-tuple entry with its extensions, the typing of enum cases against case classes of
  a sealed trait.
- Bug 1 reproduced against the compiled classes of `e23654a`.

Not covered by the prototype: the Scaladoc (including D7), the final wording of the log messages, and
six of the tests listed above (the upgrade guard, `AskForRefAsync` with the tag of another type,
a spawned child found through typed lookup, a child spawned by a differently-typed actor, a wrapped
`tell` to an actor which registers a moment later, the `LogActor` signature in use). The prototype's
own tests are drafts - some of them wait for registrations by polling or with a `Thread.sleep`.
