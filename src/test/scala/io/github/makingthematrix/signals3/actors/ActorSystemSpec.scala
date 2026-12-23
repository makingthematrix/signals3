package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.*
import Actor.{InvalidIdException, InvalidStateException, NoRefFound}
import SystemMsg.*
import actors.Utils.*
import munit.FunSuite
import io.github.makingthematrix.signals3.Behaviors.*
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.*
import scala.concurrent.{Await, Future}
import scala.reflect.classTag
import scala.util.{Failure, Success, Try}
import ActorId.*

/**
 * Unit tests for ActorSystem functionality: registration, lookup, deregistration,
 * spawn integration, cross-actor communication through the registry, and concurrency.
 */
class ActorSystemSpec extends FunSuite {

	import Utils.*

	private val eventContext = EventContext()
	import Threading.defaultContext

	given Timeout: FiniteDuration = 5.seconds

	override def beforeEach(context: BeforeEach): Unit = {
		eventContext.start()
		Behaviors.reset()
	}

	override def afterEach(context: AfterEach): Unit = {
		eventContext.stop()
		Behaviors.reset()
	}

	// ============================================================================
	// 1. Construction and initialization
	// ============================================================================

	test("ActorSystem.apply is initialized and has the given id") {
		val sys = newSystem[String]("sys".act)
		assert(sys.isInitialized)
		assertEquals(sys.id, "sys".act)
		assert(!sys.isClosed)
		close(sys)
	}

	// ============================================================================
	// 2. Register
	// ============================================================================

	test("Register via ? stores the actor and returns Ref") {
		val sys = newSystem[String]("sys".act)
		val a = create[String]("manual".act) { case (msg, _) => Some(s"M: $msg") }
		val ref = LocalActorRef(a)
		val registration = Register(ref)
		assertEquals(registration.msgTag, classTag[String])
		assertEquals(RegisterAsChild(ref).msgTag, classTag[String])
		resultCF(sys ? registration) match {
			case r: Ref[?] =>
				assert(r.as[String].contains(ref))
				assert(r.as[CharSequence].isEmpty)
			case other => fail(s"Expected Ref, got $other")
		}
		close(a, sys)
	}

	test("Requeue and WrappedMsg carry the declared type, not the payload's runtime class") {
		val msg: CharSequence = "text"
		assertEquals(Requeue("target".act, msg).msgTag, classTag[CharSequence])
		assertEquals(WrappedMsg(msg).msgTag, classTag[CharSequence])
	}

	test("Register with a duplicate id fails and does not overwrite the previous entry") {
		val sys = newSystem[String]("sys".act)
		val a = create[String]("dup".act) { case (msg, _) => Some(s"A: $msg") }
		val b = create[String]("dup".act) { case (msg, _) => Some(s"B: $msg") } // it's ok to have two unconnected actors with the same id

		tryResultCF(sys ? Register(LocalActorRef(a))) match {
			case Success(Ref(ref)) => assertEquals(ref.id, "dup".act)
			case Failure(ex) => fail(ex.getMessage)
			case _ => fail("registering the first actor failed")
		}

		// The second actor cannot claim the ID, even by asking to become a child.
		val bTags: Set[ActorTag] = Set(ActorTag.Stats)
		tryResultCF(sys ? Register(LocalActorRef(b), bTags)) match {
			case Failure(InvalidIdException(_)) =>
			case Success(Ref(ref)) => fail("registering the second actor succeeded - it should have failed")
			case res => fail(s"something went wrong: $res")
		}
		expectFailureCF(sys ? Register(LocalActorRef(b), bTags, asChild = true), InvalidIdException("dup".act))
		expectFailureCF(sys ? RegisterAsChild(LocalActorRef(b), bTags), InvalidIdException("dup".act))
		// A taken child ID would yield InvalidId instead of the system's ordinary refusal to spawn.
		tryResultCF(sys ? Spawn(actorId = "dup".act)) match {
			case Failure(InvalidStateException(ActorId("sys"), _)) =>
			case other => fail(s"Expected no child with ID dup, got $other")
		}
		// the failed registrations did not leak their tags into the registry
		expectFailureCF(sys ? AskForRef(tags = bTags), NoRefFound(bTags))

		val ref = awaitRef(sys, "dup".act)
		assertEquals(resultCF(ref ? "1"), "A: 1")
		close(a, b, sys)
	}

	// ============================================================================
	// 3. Spawn integration with the system registry
	// ============================================================================

	test("Spawned child auto-registers on the system") {
		val sys = newSystem[String]("sys".act)
		val child = newActor(sys, "c".act)
		val ref = awaitRef(sys, "c".act)
		assertEquals(ref.path.actorId, "c".act)
		close(child); close(sys)
	}

	test("Grandchild auto-registers on the same system") {
		val sys = newSystem[String]("sys".act)
		val child = newActor(sys, "a".act)
		val grandchild = spawn(child)(Spawn())
		awaitRef(sys, grandchild.id)
		close(sys)
	}

	test("a system refuses to spawn and answers with InvalidState") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(
			sys ? Spawn(actorId = "c".act),
			InvalidStateException("sys".act, Some("a system can't spawn children - create the child with an explicit state and register it with RegisterAsChild"))
		)
		// the refused spawn leaves the system fully functional
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		expectSuccessCF(a ? "ping", "A: ping")
		close(a, sys)
	}

	test("a system knows its children by id: Spawn with a child's id is InvalidId until the child closes") {
		// regression: the system looked its children up with `ConcurrentHashMap.contains`, which checks
		// the values, not the keys - so it never recognized the id of a child
		val sys = newSystem[String]("sys".act)
		val child = ActorBuilder[String, Int](0).withId("taken-child".act).withSystem(sys).build()
		resultCF(sys ? Register(LocalActorRef(child), asChild = true)) match {
			case Ref(ref) => assertEquals(ref.id, "taken-child".act)
			case other    => fail(s"Expected Ref, got $other")
		}

		// the id belongs to a child of the system
		expectFailureCF(sys ? Spawn(actorId = "taken-child".act), InvalidIdException("taken-child".act))

		// a closed child is removed from the children of the system: its id is not taken anymore,
		// so the same Spawn gets the regular refusal of a system
		close(child)
		awaitInvalid(sys, "taken-child".act)
		tryResultCF(sys ? Spawn(actorId = "taken-child".act)) match {
			case Failure(InvalidStateException(ActorId("sys"), _)) =>
			case other => fail(s"Expected InvalidState after the child closed, got $other")
		}
		close(sys)
	}

	test("Unregister removes a child from the children of the system at once") {
		// regression: `Unregister` removed a child from the registry of the system but not from its
		// children, and the later `ActorClosed` of that child was refused with InvalidId (the id was
		// not in the registry anymore) before it got to the children - the id stayed taken forever
		val sys = newSystem[String]("sys".act)
		val child = ActorBuilder[String, Int](0).withId("unregistered-child".act).withSystem(sys).build()
		// wait for the self-registration first, so it can't arrive after the Unregister and undo it
		awaitRef(sys, "unregistered-child".act)
		resultCF(sys ? Register(LocalActorRef(child), asChild = true)) match {
			case Ref(ref) => assertEquals(ref.id, "unregistered-child".act)
			case other    => fail(s"Expected Ref, got $other")
		}
		// a Spawn with the id of a child is refused with InvalidId, any other with InvalidState -
		// the regular refusal of a system - so the answer tells if the id is taken by a child
		def isFree(answer: Try[SystemMsg]) = answer match {
			case Failure(InvalidStateException(ActorId("sys"), _)) => true
			case _                                        => false
		}
		def spawnAnswer() = tryResultCF(sys ? Spawn(actorId = "unregistered-child".act))
		expectFailureCF(sys ? Spawn(actorId = "unregistered-child".act), InvalidIdException("unregistered-child".act))

		expectSuccessCF(sys ? Unregister("unregistered-child".act), Done)
		// the child is gone from the registry and from the children right after the Unregister...
		expectFailureCF(sys ? AskForRef("unregistered-child".act), InvalidIdException("unregistered-child".act))
		val afterUnregister = spawnAnswer()
		assert(isFree(afterUnregister), s"the unregistered child is still among the children of the system: $afterUnregister")

		// ... and its close does not bring it back
		close(child)
		val afterClose = spawnAnswer()
		assert(isFree(afterClose), s"the unregistered and closed child is among the children of the system: $afterClose")
		close(sys)
	}

	// ============================================================================
	// 4. AskForRef
	// ============================================================================

	test("AskForRef returns InvalidId for an unknown id") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys ? AskForRef("nonexistent".act), InvalidIdException("nonexistent".act))
		close(sys)
	}

	test("AskForRef with the system's own id behaves as a local lookup") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitRef(sys, "a".act)
		resultCF(sys ? AskForRef("a".act, sys.id)) match {
			case Ref(ref) => assert(ref.isLocal); assertEquals(ref.path, ActorPath.Local("a".act))
			case other => fail(s"Expected Ref, got $other")
		}
		expectFailureCF(sys ? AskForRef("nonexistent".act, sys.id), InvalidIdException("nonexistent".act))
		close(a, sys)
	}

	test("AskForRef returns InvalidId after the actor is closed") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitRef(sys, "a".act)
		close(a)
		awaitInvalid(sys, "a".act)
		close(sys)
	}

	// ============================================================================
	// 4b. Direct getRef lookup (synchronous, no message round-trip)
	// ============================================================================

	test("getRef(actorId) returns Some for a registered actor, usable for ? and !") {
		val sys = newSystem[String]("sys".act)
		val received = SourceSignal(0)
		val a = newActor(sys, "a".act, { case (msg, _) => received.mutate(_ + 1); Some(s"A: $msg") })
		awaitGetRef(sys, "a".act)

		sys.getRef[String]("a".act) match {
			case Some(ref) =>
				assert(ref.isLocal)
				assertEquals(ref.path, ActorPath.Local("a".act))
				assertEquals(ref.id, "a".act)
				expectSuccessCF(ref ? "42", "A: 42")
				ref ! "43"
				assert(waitFor(received, 2), "bang through getRef ref was not delivered")
			case None => fail("getRef returned None for a registered actor")
		}
		close(a, sys)
	}

	test("getRef(actorId) returns None for an unregistered id") {
		val sys = newSystem[String]("sys".act)
		assertEquals(sys.getRef[String]("nonexistent".act), None)
		close(sys)
	}

	test("getRef(actorId) returns None after the actor is closed and deregistered") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitGetRef(sys, "a".act)
		assert(sys.getRef[String]("a".act).nonEmpty)
		close(a)
		awaitInvalid(sys, "a".act)
		assertEquals(sys.getRef[String]("a".act), None)
		close(sys)
	}

	test("getRef(actorId) returns None when the requested protocol doesn't match the registered one") {
		val sys = newSystem[String]("sys".act)
		// Register an actor with a different protocol (Int) in a String system
		val intActor = create[Int]("int-actor".act) { case (n, _) => Some(n + 1) }
		awaitCF(sys ? Register(LocalActorRef(intActor)))

		// Correct protocol returns Some
		assert(sys.getRef[Int]("int-actor".act).nonEmpty)
		// Wrong protocol returns None (ClassTag equality, not assignability)
		assertEquals(sys.getRef[String]("int-actor".act), None)
		assertEquals(sys.getRef[Any]("int-actor".act), None)
		close(intActor, sys)
	}

	test("getRef(actorId) returns Some for the system's own id (self-registration)") {
		val sys = newSystem[String]("sys".act)
		sys.getRef[String](sys.id) match {
			case Some(ref) =>
				assert(ref.isLocal)
				assertEquals(ref.id, sys.id)
			case None => fail("getRef returned None for the system's own id")
		}
		close(sys)
	}

	test("getRef(actorId) called from inside a behavior obtains a sibling ref") {
		val sys = newSystem[String]("sys".act)
		val received = SourceSignal("")
		val target = newActor(sys, "target".act, { case (msg, _) => received ! msg; Some(s"T: $msg") })
		awaitGetRef(sys, "target".act)

		val sender = newActor(sys, "sender".act, { case (msg, actor) =>
			actor.getRef[String]("target".act) match {
				case Some(ref) => ref ! msg; Some("sent")
				case None      => Some("not-found")
			}
		})
		expectSuccessCF(sender ? "hello", "sent")
		assert(waitFor(received, "hello"), "message from behavior via getRef was not delivered")
		close(sender, target, sys)
	}

	test("getRef(actorId) from inside a behavior returns None for an unknown sibling") {
		val sys = newSystem[String]("sys".act)
		val sender = newActor(sys, "sender".act, { case (_, actor) =>
			if (actor.getRef[String]("ghost".act).isEmpty) Some("none") else Some("found")
		})
		expectSuccessCF(sender ? "go", "none")
		close(sender, sys)
	}

	test("concurrent getRef(actorId) calls during registration are thread-safe") {
		val sys = newSystem[String]("sys".act)
		val numThreads = 8
		val actorsPerThread = 5
		val actors = TrieMap.empty[ActorId, Actor[String, Int] & Closeable]

		val futures: Seq[Future[Unit]] = (0 until numThreads).map { t =>
			Future {
				(0 until actorsPerThread).foreach { i =>
					val id = s"gr-$t-$i".act
					val a = newActor(sys, id, { case (msg, _) => Some(s"$id: $msg") })
					actors.put(id, a)
				}
				// concurrent reads while other threads are still registering
				(0 until actorsPerThread).foreach { i =>
					val id = s"gr-$t-$i".act
					// spin until this thread's own actor is visible (it was created above)
					val start = System.currentTimeMillis()
					while (sys.getRef[String](id).isEmpty && System.currentTimeMillis() - start < 5000)
						Thread.sleep(10)
					assert(sys.getRef[String](id).nonEmpty, s"getRef never saw $id")
				}
			}
		}
		Await.result(Future.sequence(futures), 30.seconds)
		close(actors.values.toArray *)
		close(sys)
	}

	test("getRef(Local(id)) succeeds for a registered actor") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitGetRef(sys, "a".act)
		expectSuccessCF(sys.getRef[String](ActorPath.Local("a".act)), awaitGetRef(sys, "a".act))
		close(a, sys)
	}

	test("getRef(Local(missingId)) fails with InvalidIdException") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys.getRef[String](ActorPath.Local("missing".act)), InvalidIdException("missing".act))
		close(sys)
	}

	test("getRef with a remote path naming the own system resolves locally") {
		// the emptyOrSame guard must keep own-system remote paths on the local branch,
		// like tell/ask routing does: the system registers itself in its own systems map,
		// so without the guard such a path would be treated as a peer path and refused
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitGetRef(sys, "a".act)

		// Remote path naming the own system id must resolve locally
		val ref = resultCF(sys.getRef[String](ActorPath.Remote(sys.id, "a".act)))
		assert(ref.isLocal, "remote path naming own system should resolve to a local ref")
		assertEquals(ref.id, "a".act)
		expectSuccessCF(ref ? "1", "A: 1")

		// Remote path with empty system id must also resolve locally
		val ref2 = resultCF(sys.getRef[String](ActorPath.Remote(ActorId.Empty, "a".act)))
		assert(ref2.isLocal)
		assertEquals(ref2.id, "a".act)

		// Missing actor via own-system remote path fails with InvalidId, not WrongPath
		expectFailureCF(
			sys.getRef[String](ActorPath.Remote(sys.id, "missing".act)),
			InvalidIdException("missing".act)
		)
		close(a, sys)
	}

	// ============================================================================
	// 5. ActorClosed
	// ============================================================================

	test("ActorClosed via ? removes the actor from the registry") {
		val sys = newSystem[String]("sys".act)
		val a = create[String]("x".act) { case (msg, _) => Some(s"A: $msg") }
		awaitCF(sys ? Register(LocalActorRef(a)))
		expectSuccessCF(sys ? ActorClosed("x".act), Done)
		awaitInvalid(sys, "x".act)
		close(a, sys)
	}

	test("ActorClosed for a non-existent id is safe and returns InvalidId") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys ? ActorClosed("nope".act), InvalidIdException(ActorId("nope")))
		close(sys)
	}

	test("ActorClosed on system cascades to removeChild") {
		val sys = newSystem[String]("sys".act)
		val child = newActor(sys, "c".act)
		awaitRef(sys, "c".act)
		awaitCF(child ? Close)
		awaitInvalid(sys, "c".act)
		// Children map cleaned: can re-spawn with same id
		val child2 = newActor(sys, "c".act)
		assertEquals(child2.id, "c".act)
		close(sys)
	}

	test("closing a system cascades close to the actors registered as its children") {
		// guards the Register(asChild = true) upgrade: without the children link, the system's
		// shutdown would not close the actors created through it
		val sys = newSystem[String]("sys".act)
		val c1 = sysChild(sys, "c1".act, 0, { case (msg, _) => Some(msg) })
		val c2 = sysChild(sys, "c2".act, 0, { case (msg, _) => Some(msg) })

		val c1Closed = c1.isClosedSignal
		val c2Closed = c2.isClosedSignal
		close(sys)
		assert(waitFor(c1Closed, true), s"No close notification for c1 (isClosed=${c1.isClosed})")
		assert(waitFor(c2Closed, true), s"No close notification for c2 (isClosed=${c2.isClosed})")
	}

	test("Closing a spawned child does not deregister its siblings") {
		val sys = newSystem[String]("sys".act)
		val c1 = newActor(sys, "c1".act)
		val c2 = newActor(sys, "c2".act)
		awaitRef(sys, "c1".act)
		awaitRef(sys, "c2".act)
		awaitCF(c1 ? Close)
		awaitInvalid(sys, "c1".act)
		val ref = awaitRef(sys, "c2".act)
		assertEquals(ref.path.actorId, "c2".act)
		close(c2); close(sys)
	}

	// ============================================================================
	// 7. ActorRef / Ref
	// ============================================================================

	test("Ref from AskForRef is usable for ? (ask)") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		val ref = awaitRef(sys, "a".act)
		expectSuccessCF(ref ? "42", "A: 42")
		close(a, sys)
	}

	test("Ref from AskForRef is usable for ! (bang)") {
		val sys = newSystem[String]("sys".act)
		val received = SourceSignal(0)
		val a = ActorBuilder[String, Int](0)
			.withId("a".act)
			.setBehaviorPF { case (msg, _) => received.mutate(_ + 1); Some(s"A: $msg") }
			.withSystem(sys).build()
		val ref = awaitRef(sys, "a".act)
		ref ! "42"
		waitFor(received, 1)
		close(a, sys)
	}

	test("LocalActorRef.path is ActorPath.Local(actor.id)") {
		val sys = newSystem[String]("sys".act)
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		val ref = awaitRef(sys, "a".act)
		assert(ref.isLocal)
		assertEquals(ref.path.actorId, "a".act)
		assertEquals(ref.path, ActorPath.Local("a".act))
		close(a, sys)
	}

	// ============================================================================
	// 9. Concurrency
	// ============================================================================

	test("Concurrent registrations from multiple threads are thread-safe") {
		val sys = newSystem[String]("sys".act)
		val numThreads = 10
		val actorsPerThread = 5
		val actors = TrieMap.empty[ActorId, Actor[String, Int] & Closeable]

		val futures: Seq[Future[Unit]] = (0 until numThreads).map { t =>
			Future {
				(0 until actorsPerThread).foreach { i =>
					val id = s"actor-$t-$i".act
					val a = newActor(sys, id, { case (msg, _) => Some(s"$id: $msg") })
					actors.put(id, a)
				}
			}
		}
		Await.result(Future.sequence(futures), 10.seconds)

		actors.keys.foreach { id => awaitRef(sys, id) }
		assertEquals(actors.size, numThreads * actorsPerThread)
		close(actors.values.toArray *)
		close(sys)
	}

	test("Concurrent AskForRef queries during registration are safe") {
		val sys = newSystem[String]("sys".act)
		val numActors = 50
		val actors = (0 until numActors).map { i =>
			newActor(sys, s"a$i".act, { case (msg, _) => Some(s"a$i: $msg") })
		}

		val queryFutures: Seq[Future[Unit]] = actors.map { a =>
			Future {awaitRef(sys, a.id)}
		}
		Await.result(Future.sequence(queryFutures), 10.seconds)
		close(actors *)
		close(sys)
	}

	// ============================================================================
	// 10. Path-based sends to not-yet-registered actors (Issue #3)
	// ============================================================================

	test("Path-based bang to not-yet-registered actor should be queued and delivered") {
		val sys = newSystem[String]("sys".act)
		val received = SourceSignal(0)

		// Create a child with a behavior that updates received signal
		val child = newActor(sys, "test-child".act, { case (msg, _) =>
			received.mutate(_ + 1); Some(s"Child: $msg")
		})

		// The child is not yet registered in the system

		// Send a message via path to the child when it's NOT registered
		sys.tell("42", ActorPath.Remote(sys.id, "test-child".act))

		// Now register the child manually
		awaitCF(sys ? Register(LocalActorRef(child)))

		// Wait to see if the message is processed
		Thread.sleep(200)

		// After the fix: message should be queued and delivered (received count = 1)
		// Before the fix: message was silently dropped (received count = 0)
		assertEquals(received.currentValue, Some(1), "After fix: message to not-yet-registered actor should be queued and delivered")
		close(child, sys)
	}

	// ============================================================================
	// 11. Cross-system delivery of system messages
	// ============================================================================

	test("cross-system tell of Pause via a Remote path pauses the peer's actor") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val received = SourceSignal(0)
		val onB = newActor(b, "onB".act, { case (msg, _) => received.mutate(_ + 1); Some(s"B: $msg") })

		val ref = awaitRef(b, "onB".act)
		ref ! "1"
		assert(waitFor(received, 1), "warm-up message was not delivered")

		a.toRemote ! (Pause, ActorPath.Remote("b".act, "onB".act))
		assert(waitFor(onB.isPausedSignal, true), "the peer's actor was not paused by a cross-system Pause")
		ref ! "2"
		Thread.sleep(300)
		assertEquals(received.currentValue, Some(1), "the paused actor processed a message")

		a.toRemote ! (Unpause, ActorPath.Remote("b".act, "onB".act))
		assert(waitFor(onB.isPausedSignal, false), "the peer's actor was not unpaused by a cross-system Unpause")
		assert(waitFor(received, 2), "the message sent while paused was not processed after Unpause")

		close(onB, a, b)
	}

	test("cross-system ask of a SystemMsg via a Remote path returns Done") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onB = newActor(b, "onB".act, { case (msg, _) => Some(s"B: $msg") })
		awaitRef(b, "onB".act)
		expectSuccessCF(a.ask(Pause, ActorPath.Remote("b".act, "onB".act)), Done)
		assert(waitFor(onB.isPausedSignal, true), "the peer's actor was not paused by a cross-system ask")
		expectSuccessCF(a.ask(Unpause, ActorPath.Remote("b".act, "onB".act)), Done)
		assert(waitFor(onB.isPausedSignal, false), "the peer's actor was not unpaused by a cross-system ask")
		close(onB, a, b)
	}

	test("a RemoteActorRef forwards system messages") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onB = newActor(b, "onB".act, { case (msg, _) => Some(s"B: $msg") })

		awaitRef(b, "onB".act)
		val ref = remoteRef(a, "onB".act, "b".act)
		assert(!ref.isLocal)
		ref ! Pause
		assert(waitFor(onB.isPausedSignal, true), "the peer's actor was not paused through the RemoteActorRef")
		expectSuccessCF(ref ? Unpause, Done)
		assert(waitFor(onB.isPausedSignal, false), "the peer's actor was not unpaused through the RemoteActorRef")
		expectSuccessCF(ref ? "7", "B: 7")

		close(onB, a, b)
	}

	test("cross-system Close via a RemoteActorRef closes the peer's actor and deregisters it") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onB = newActor(b, "onB".act, { case (msg, _) => Some(s"B: $msg") })

		awaitRef(b, "onB".act)
		val ref = remoteRef(a, "onB".act, "b".act)
		expectSuccessCF(ref ? Close, Done)
		assert(waitFor(onB.isClosedSignal, true), "the peer's actor was not closed through the RemoteActorRef")
		awaitInvalid(b, "onB".act)

		close(onB, a, b)
	}

	test("cross-system AskForRefAsync for an actor missing on the peer fails with InvalidIdException") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val capturer = new CapturingBaseActor(a)
		capturer.initialize()
		expectFailureCF(a ? AskForRefAsync(capturer, "nonexistent".act, "b".act), InvalidIdException(ActorId("nonexistent")))
		Thread.sleep(100)
		assert(capturer.receivedRef.isEmpty, "the sender actor received a Ref for a nonexistent actor")
		close(capturer, a, b)
	}

	// ============================================================================
	// 12. System messages routed to the system itself
	// ============================================================================

	test("SystemMsg via self-addressed path forms reaches the system itself") {
		val sys = newSystem[String]("sys".act)

		List(ActorPath.Direct, ActorPath.Local("sys".act), ActorPath.Remote(ActorId.Empty, "sys".act), ActorPath.Remote("sys".act, "sys".act)).foreach { path =>
			expectSuccessCF(sys.ask(Pause, path), Done)
			assert(waitFor(sys.isPausedSignal, true), s"the system was not paused via $path")
			expectSuccessCF(sys.ask(Unpause, path), Done)
			assert(waitFor(sys.isPausedSignal, false), s"the system was not unpaused via $path")
		}

		sys.tell(Pause, ActorPath.Direct)
		assert(waitFor(sys.isPausedSignal, true), "the system was not paused by a bang via Direct")
		sys.tell(Unpause, ActorPath.Local("sys".act))
		assert(waitFor(sys.isPausedSignal, false), "the system was not unpaused by a bang via Local")

		close(sys)
	}

	test("SystemMsg ask via a Remote path naming the own system and a registered actor is delivered by the actor") {
		val sys = newSystem[String]("sys".act)
		val act = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })

		awaitRef(sys, "a".act)
		expectSuccessCF(sys.ask(Pause, ActorPath.Remote("sys".act, "a".act)), Done)
		assert(waitFor(act.isPausedSignal, true), "the actor was not paused by an ask through a Remote path")
		assert(!sys.isPaused, "the system itself was paused")
		expectSuccessCF(sys.ask(Unpause, ActorPath.Remote("sys".act, "a".act)), Done)
		assert(waitFor(act.isPausedSignal, false), "the actor was not unpaused by an ask through a Remote path")

		close(act, sys)
	}

	test("a SystemMsg bang to a not-yet-registered local actor is requeued and delivered") {
		val sys = newSystem[String]("sys".act)
		val received = SourceSignal(0)

		// the actor does not exist yet: the system message must be requeued (SysRequeue), not dropped
		sys.tell(Pause, ActorPath.Remote("sys".act, "late".act))
		val late = newActor(sys, "late".act, { case (msg, _) => received.mutate(_ + 1); Some(s"L: $msg") })
		assert(waitFor(late.isPausedSignal, true), "the requeued Pause was not delivered to the late actor")

		val ref = awaitRef(sys, "late".act)
		ref ! "1"
		Thread.sleep(300)
		assertEquals(received.currentValue, Some(0), "the paused actor processed a message")

		expectSuccessCF(sys.ask(Unpause, ActorPath.Remote("sys".act, "late".act)), Done)
		assert(waitFor(received, 1), "the message sent while paused was not processed after Unpause")
		close(late, sys)
	}

	test("a SystemMsg bang to a never-registered actor is dropped after retries without affecting the system") {
		val sys = newSystem[String]("sys".act)

		sys.tell(Pause, ActorPath.Remote("sys".act, "missing".act))
		Thread.sleep(500) // longer than the ~3-heartbeat requeue window (defBeat = 100 ms)
		assert(!sys.isPaused, "the requeued message affected the system itself")

		// the system remains fully functional
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		expectSuccessCF(awaitRef(sys, "a".act) ? "1", "A: 1")
		close(a, sys)
	}

	// ============================================================================
	// 13. Failure policy for the SystemMsg path-based API
	// ============================================================================

	test("SystemMsg tell to an unknown system id is silently dropped") {
		val sys = newSystem[String]("sys".act)

		sys.tell(Pause, ActorPath.Remote("UNKNOWN".act, "x".act))
		Thread.sleep(200)
		assert(!sys.isPaused, "the system itself was paused by a message to an unknown system")
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		expectSuccessCF(awaitRef(sys, "a".act) ? "1", "A: 1")
		close(a, sys)
	}

	test("SystemMsg ask to an unknown system id fails with InvalidSystemIdException") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys.ask(Pause, ActorPath.Remote("UNKNOWN".act, "x".act)), InvalidIdException("UNKNOWN".act))
		close(sys)
	}

	test("SystemMsg ask to a missing actor on a known peer falls through to the peer's own stream") {
		// documents the current policy: a missing actor id on the peer makes the ask land in the peer's
		// system stream, so the operation is applied to the peer's system actor itself
		val (a, b) = crossRegistered("a".act, "b".act)
		expectSuccessCF(a.ask(Pause, ActorPath.Remote("b".act, "missing".act)), Done)
		assert(waitFor(b.isPausedSignal, true), "the peer's system was not paused by the fall-through ask")
		expectSuccessCF(a.ask(Unpause, ActorPath.Remote("b".act, "missing".act)), Done)
		assert(waitFor(b.isPausedSignal, false), "the peer's system was not unpaused by the fall-through ask")

		close(a, b)
	}

	// ============================================================================
	// 14. Systems-map lifecycle
	// ============================================================================

	test("RegisterSystem with a duplicate id returns InvalidId and keeps the original mapping") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onA = newActor(a, "onA".act, { case (msg, _) => Some(s"A: $msg") })
		expectFailureCF(a ? RegisterSystem(b.toRemote), InvalidIdException(b.id))
		awaitRef(a, "onA".act)
		resultCF(b ? AskForRef("onA".act, "a".act)) match {
			case Ref(ref) => expectSuccessCF(ref.asInstanceOf[ActorRef[String]] ? "1", "A: 1")
			case other => fail(s"the original peer mapping was lost: $other")
		}
		close(onA, a, b)
	}

	test("SystemClosed via ask unregisters the peer; unknown ids complete with InvalidId") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onA = newActor(a, "onA".act, { case (msg, _) => Some(s"A: $msg") })

		awaitRef(a, "onA".act)
		resultCF(b ? AskForRef("onA".act, "a".act)) match {
			case Ref(_) =>
			case other => fail(s"Unexpected AskForRef response: $other")
		}

		expectSuccessCF(b ? SystemClosed("a".act), Done)
		expectFailureCF(b ? AskForRef("onA".act, "a".act), InvalidIdException("a".act))

		// unknown ids must not hang the ask - they complete with InvalidId
		expectFailureCF(b ? UnregisterSystem("ghost".act), InvalidIdException("ghost".act))
		expectFailureCF(b ? SystemClosed("ghost".act), InvalidIdException("ghost".act))

		close(onA, a, b)
	}

	test("Unregister removes a registered actor and returns InvalidId for unknown ids") {
		val sys = newSystem[String]("sys".act)
		val act = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitRef(sys, "a".act)
		expectSuccessCF(sys ? Unregister("a".act), Done)
		awaitInvalid(sys, "a".act)
		expectFailureCF(sys ? Unregister("nope".act), InvalidIdException("nope".act))
		close(act, sys)
	}

	test("tell is a no-op and ask fails on a closed system") {
		val sys = newSystem[String]("sys".act)
		close(sys)
		sys.tell(Pause, ActorPath.Direct) // must not throw
		sys.tell("42", ActorPath.Direct) // must not throw
		expectFailureCF(sys.ask(Pause, ActorPath.Direct), Actor.actorIsClosed)
		expectFailureCF(sys.ask("42", ActorPath.Remote("UNKNOWN".act, "x".act)), Actor.actorIsClosed)
	}

	// ============================================================================
	// 15. Concurrency: cross-system system messages
	// ============================================================================

	test("concurrent cross-system system messages are safe") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val numActors = 10
		val numThreads = 8
		val opsPerThread = 5
		val actors = (0 until numActors).map(i => newActor(b, s"m$i".act, { case (msg, _) => Some(s"m$i: $msg") }))

		actors.foreach(act => awaitRef(b, act.id))
		val futures = (0 until numThreads).map { t =>
			Future {
				(0 until opsPerThread).foreach { i =>
					val n = (t * opsPerThread + i) % numActors
					val id = s"m$n".act
					val ref = tryResultCF(a ? AskForRef(id, "b".act))(using 20.seconds) match {
						case Success(Ref(ref)) => ref.asInstanceOf[ActorRef[String]]
						case other => throw new AssertionError(s"Unexpected AskForRef response for $id: $other")
					}
					if ((t + i) % 2 == 0) {
						// an asked system message through the RemoteActorRef, synchronized by its response;
						// then a system message banged through the path - Unpause is idempotent, so a reordering
						// of the concurrent bangs can never leave the actor paused
						assertEquals(resultCF(ref ? Pause), Done)
						a.tell(Unpause, ActorPath.Remote("b".act, id))
					}
					else {
						// asked system messages through the path
						assertEquals(resultCF(a.ask(Pause, ActorPath.Remote("b".act, id))), Done)
						assertEquals(resultCF(a.ask(Unpause, ActorPath.Remote("b".act, id))), Done)
					}
					assertEquals(resultCF(ref ? "ping"), s"m$n: ping")
				}
			}
		}
		Await.result(Future.sequence(futures), 60.seconds)

		// after the storm all actors are alive, unpaused, and responsive
		actors.foreach { act =>
			val ref = awaitRef(b, act.id)
			assertEquals(resultCF(ref ? Unpause), Done)
			assert(!act.isPaused, s"actor ${act.id} is paused after the storm")
			assertEquals(resultCF(ref ? "ping"), s"${act.id}: ping")
		}

		close(actors *)
		close(a, b)
	}

	// ============================================================================
	// 16. Registering with tags
	// ============================================================================

	test("Register with tags makes the actor findable by a tag query") {
		val sys = newSystem[String]("sys".act)
		// Custom is a user-defined tag - this verifies that ActorTag is genuinely extensible
		val a = newTaggedActor(sys, "a".act, ActorTag.Log, ActorTag.Stats, Custom)
		val byLog = refByTags(sys, ActorTag.Log)
		assertEquals(byLog.id, "a".act)
		assertEquals(byLog.path, ActorPath.Local("a".act))
		assertEquals(refByTags(sys, ActorTag.Log, ActorTag.Stats).id, "a".act)
		assertEquals(refByTags(sys, Custom).id, "a".act)
		expectSuccessCF(byLog ? "ping", "a: ping")
		close(a, sys)
	}

	// ============================================================================
	// 17. AskForRef by tags
	// ============================================================================

	test("a tag query matches only if all tags in the query are registered") {
		val sys = newSystem[String]("sys".act)
		val a = newTaggedActor(sys, "a".act, ActorTag.Log, ActorTag.Stats)
		val b = newTaggedActor(sys, "b".act, ActorTag.Log)
		assertEquals(refByTags(sys, ActorTag.Log, ActorTag.Stats).id, "a".act)
		// a subset query matches both actors, and collectFirst over a HashMap has no defined order
		assert(Set("a".act, "b".act).contains(refByTags(sys, ActorTag.Log).id),
			"the subset tag query returned an unexpected actor")
		expectFailureCF(sys ? AskForRef(tags = Set(ActorTag.Log, ActorTag.Stats, Custom)),
			NoRefFound(Set(ActorTag.Log, ActorTag.Stats, Custom)))
		close(a, b, sys)
	}

	test("a tag query matching several actors returns one of them") {
		val sys = newSystem[String]("sys".act)
		val a1 = newTaggedActor(sys, "a1".act, ActorTag.Log)
		val a2 = newTaggedActor(sys, "a2".act, ActorTag.Log)
		val id = refByTags(sys, ActorTag.Log).id
		assert(Set("a1", "a2").contains(id), s"the tag query returned an unexpected actor: $id")
		close(a1, a2, sys)
	}

	test("a tag query with no matching actor fails with NoRefFound") {
		val sys = newSystem[String]("sys".act)
		// auto-registration on the system uses an empty tag set
		val a = newActor(sys, "a".act, { case (msg, _) => Some(s"A: $msg") })
		awaitRef(sys, "a".act)
		expectFailureCF(sys ? AskForRef(tags = Set(ActorTag.Log)), NoRefFound(Set(ActorTag.Log)))
		close(a, sys)
	}

	test("a tag query with the System tag finds the system itself registered as an actor") {
		val sys = newSystem[String]("sys".act)
		val ref = refByTags(sys, ActorTag.System)
		assertEquals(ref.id, "sys".act)
		assert(ref.isLocal)
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(sys.isPausedSignal, true), "the system was not paused through the ref found by tags")
		expectSuccessCF(ref ? Unpause, Done)
		close(sys)
	}

	test("a tag query with the system's own id behaves as a local query") {
		val sys = newSystem[String]("sys".act)
		val a = newTaggedActor(sys, "a".act, ActorTag.Log)
		resultCF(sys ? AskForRef(ActorId.Empty, "sys".act, Set(ActorTag.Log))) match {
			case Ref(ref) => assertEquals(ref.id, "a".act)
			case other => fail(s"Expected Ref, got $other")
		}
		close(a, sys)
	}

	// ============================================================================
	// 18. AskForRefAsync with tags
	// ============================================================================

	test("AskForRefAsync with tags delivers the Ref to the sender and returns Done") {
		val sys = newSystem[String]("sys".act)
		val a = newTaggedActor(sys, "a".act, ActorTag.Log)
		val capturer = new CapturingBaseActor(sys)
		capturer.initialize()
		expectSuccessCF(sys ? AskForRefAsync(capturer, tags = Set(ActorTag.Log)), Done)
		val ref = awaitCaptured(capturer)
		assertEquals(ref.id, "a".act)
		expectSuccessCF(ref ? "ping", "a: ping")
		close(capturer, a, sys)
	}

	test("AskForRefAsync with tags and no match fails with NoRefFound and sends nothing to the sender") {
		val sys = newSystem[String]("sys".act)
		val capturer = new CapturingBaseActor(sys)
		capturer.initialize()
		expectFailureCF(sys ? AskForRefAsync(capturer, tags = Set(ActorTag.Log)), NoRefFound(Set(ActorTag.Log)))
		Thread.sleep(200)
		assert(capturer.receivedCount == 0, "the sender actor received a Ref for a query with no match")
		close(capturer, sys)
	}

	test("AskForRefAsync for a remote actor delivers a RemoteActorRef to the sender") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val onB = newActor(b, "onB".act, { case (msg, _) => Some(s"B: $msg") })
		val capturer = new CapturingBaseActor(a)
		capturer.initialize()
		awaitRef(b, "onB".act)
		expectSuccessCF(a ? AskForRefAsync(capturer, "onB".act, "b".act), Done)
		val ref = awaitCaptured(capturer)
		assert(!ref.isLocal, "the sender received a local ref to a remote actor")
		assertEquals(ref.path, ActorPath.Remote("b".act, "onB".act))
		expectSuccessCF(ref ? "7", "B: 7")
		close(capturer, onB, a, b)
	}

	// ============================================================================
	// 19. AskForSystem / AskForSystemAsync
	// ============================================================================

	test("AskForSystem with an empty id or the system's own id returns the system itself as a usable ref") {
		val sys = newSystem[String]("sys".act)
		List(AskForSystem(), AskForSystem("sys".act)).foreach { q =>
			val ref = systemRef(sys, q)
			assert(ref.isLocal)
			assertEquals(ref.id, "sys".act)
			expectSuccessCF(ref ? Pause, Done)
			assert(waitFor(sys.isPausedSignal, true), s"the system was not paused through the ref from $q")
			expectSuccessCF(ref ? Unpause, Done)
			assert(waitFor(sys.isPausedSignal, false), s"the system was not unpaused through the ref from $q")
		}
		close(sys)
	}

	test("AskForSystem for a registered remote system returns a usable RemoteActorRef") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val ref = systemRef(a, AskForSystem("b".act))
		assert(!ref.isLocal)
		assertEquals(ref.path, ActorPath.Remote("b".act, "b".act))
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(b.isPausedSignal, true), "the peer's system was not paused through the ref")
		assert(!a.isPaused, "the asking system was paused instead of the peer")
		expectSuccessCF(ref ? Unpause, Done)
		assert(waitFor(b.isPausedSignal, false), "the peer's system was not unpaused through the ref")
		close(a, b)
	}

	test("AskForSystem for an unknown system id fails with InvalidSystemIdException") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys ? AskForSystem("UNKNOWN".act), InvalidIdException("UNKNOWN".act))
		close(sys)
	}

	test("AskForSystem by tags returns the tagged system") {
		val a = newSystem[String]("a".act)
		val b = newSystem[String]("b".act)
		awaitCF(a ? RegisterSystem(b.toRemote, Set(ActorTag.Stats)))
		val ref = systemRef(a, AskForSystem(tags = Set(ActorTag.Stats)))
		assert(!ref.isLocal)
		assertEquals(ref.id, "b".act)
		assertEquals(ref.path, ActorPath.Remote("b".act, "b".act))
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(b.isPausedSignal, true), "the tagged system was not paused through the ref")
		expectSuccessCF(ref ? Unpause, Done)
		assert(waitFor(b.isPausedSignal, false), "the tagged system was not unpaused through the ref")
		// the system registers itself in the systems map with the System tag
		assertEquals(systemRef(a, AskForSystem(tags = Set(ActorTag.System))).id, "a".act)
		close(a, b)
	}

	test("AskForSystem by tags with no match fails with NoRefFound") {
		val sys = newSystem[String]("sys".act)
		expectFailureCF(sys ? AskForSystem(tags = Set(ActorTag.Log)), NoRefFound(Set(ActorTag.Log)))
		close(sys)
	}

	test("AskForSystemAsync with an empty id delivers a ref to the system itself to the sender") {
		val sys = newSystem[String]("sys".act)
		val capturer = new CapturingBaseActor(sys)
		capturer.initialize()
		expectSuccessCF(sys ? AskForSystemAsync(capturer), Done)
		val ref = awaitCaptured(capturer)
		assert(ref.isLocal)
		assertEquals(ref.id, "sys".act)
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(sys.isPausedSignal, true), "the system was not paused through the delivered ref")
		expectSuccessCF(ref ? Unpause, Done)
		close(capturer, sys)
	}

	test("AskForSystemAsync for a registered remote system delivers a RemoteActorRef to the sender") {
		val (a, b) = crossRegistered("a".act, "b".act)
		val capturer = new CapturingBaseActor(a)
		capturer.initialize()
		expectSuccessCF(a ? AskForSystemAsync(capturer, "b".act), Done)
		val ref = awaitCaptured(capturer)
		assert(!ref.isLocal)
		assertEquals(ref.path, ActorPath.Remote("b".act, "b".act))
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(b.isPausedSignal, true), "the peer's system was not paused through the delivered ref")
		expectSuccessCF(ref ? Unpause, Done)
		close(capturer, a, b)
	}

	test("AskForSystemAsync for an unknown system id fails with InvalidSystemIdException and sends nothing to the sender") {
		val sys = newSystem[String]("sys".act)
		val capturer = new CapturingBaseActor(sys)
		capturer.initialize()
		expectFailureCF(sys ? AskForSystemAsync(capturer, "UNKNOWN".act), InvalidIdException("UNKNOWN".act))
		Thread.sleep(100)
		assert(capturer.receivedCount == 0, "the sender actor received a Ref for an unknown system")
		close(capturer, sys)
	}

	test("AskForSystemAsync by tags delivers the tagged system's ref to the sender") {
		val a = newSystem[String]("a".act)
		val b = newSystem[String]("b".act)
		val capturer = new CapturingBaseActor[String](a)
		capturer.initialize()

		awaitCF(a ? RegisterSystem(b.toRemote, Set(ActorTag.Stats)))
		expectSuccessCF(a ? AskForSystemAsync(capturer, tags = Set(ActorTag.Stats)), Done)
		val ref = awaitCaptured(capturer)
		assert(!ref.isLocal)
		assertEquals(ref.id, "b".act)
		assertEquals(ref.path, ActorPath.Remote("b".act, "b".act))
		expectSuccessCF(ref ? Pause, Done)
		assert(waitFor(b.isPausedSignal, true), "the tagged system was not paused through the delivered ref")
		expectSuccessCF(ref ? Unpause, Done)

		close(capturer, a, b)
	}

	test("AskForSystemAsync by tags with no match fails with NoRefFound and sends nothing to the sender") {
		val sys = newSystem[String]("sys".act)
		val capturer = new CapturingBaseActor(sys)
		capturer.initialize()
		expectFailureCF(sys ? AskForSystemAsync(capturer, tags = Set(ActorTag.Log)), NoRefFound(Set(ActorTag.Log)))
		Thread.sleep(100)
		assert(capturer.receivedCount == 0, "the sender actor received a Ref for a tag query with no match")
		close(capturer, sys)
	}

	// ============================================================================
	// 20. Tag registry lifecycle and concurrency
	// ============================================================================

	test("a tag query returns NoRefFound after the tagged actor is unregistered") {
		val sys = newSystem[String]("sys".act)
		val a = newTaggedActor(sys, "a".act, ActorTag.Log)
		assertEquals(refByTags(sys, ActorTag.Log).id, "a".act)
		expectSuccessCF(sys ? Unregister("a".act), Done)
		expectFailureCF(sys ? AskForRef(tags = Set(ActorTag.Log)), NoRefFound(Set(ActorTag.Log)))
		close(a, sys)
	}

	test("a tag query over systems returns NoRefFound after the peer is unregistered") {
		val a = newSystem[String]("a".act)
		val b = newSystem[String]("b".act)
		val tags: Set[ActorTag] = Set(ActorTag.Stats)
		awaitCF(a ? RegisterSystem(b.toRemote, tags))
		assertEquals(systemRef(a, AskForSystem(tags = tags)).id, "b".act)
		expectSuccessCF(a ? UnregisterSystem("b".act), Done)
		expectFailureCF(a ? AskForSystem(tags = tags), NoRefFound(tags))
		close(a, b)
	}

	test("concurrent tagged registrations and tag queries are safe") {
		val sys = newSystem[String]("sys".act)
		val numThreads = 8
		val perThread = 5
		val queriesPerThread = 10
		val actors = TrieMap.empty[ActorId, Actor[String, Int] & Closeable]

		val futures: Seq[Future[Unit]] = (0 until numThreads).map { t =>
			Future {
				val tag = if (t % 2 == 0) ActorTag.Log
				else ActorTag.Stats
				(0 until perThread).foreach { i =>
					val id = s"${tag.name}$t-$i".act
					val a = create[String, Int](id, 0, { case (msg, _) => Some(s"$id: $msg") })
					actors.put(id, a)
					awaitCF(sys ? Register(LocalActorRef(a), Set(tag)))
				}
				(0 until queriesPerThread).foreach { _ =>
					// the own tag always matches - this thread's own registrations are already done
					resultCF(sys ? AskForRef(tags = Set(tag))) match {
						case Ref(ref) => assert(ref.id.startsWith(tag.name), s"the tag query returned an unexpected actor: ${ref.id}")
						case other => throw new AssertionError(s"the tag query failed: $other")
					}
					// no actor is ever registered with both tags
					tryResultCF(sys ? AskForRef(tags = Set(ActorTag.Log, ActorTag.Stats))) match {
						case Failure(NoRefFound(_)) =>
						case other => throw new AssertionError(s"no actor has both tags, but the query returned: $other")
					}
				}
			}
		}

		Await.result(Future.sequence(futures), 30.seconds)
		close(actors.values.toArray *)
		close(sys)
	}

	// ============================================================================
	// 21. Tags on actors created with ActorBuilder
	// ============================================================================

	test("withTags on the builder is used when the actor auto-registers on its system") {
		val sys = newSystem[String]("sys".act)
		val a = ActorBuilder[String, Int](0)
			.withId("built".act)
			.setBehaviorPF { case (msg, _) => Some(s"built: $msg") }
			.withTags(Set(ActorTag.Log))
			.withSystem(sys)
			.build()

		val ref = awaitRefByTags(sys, ActorTag.Log)
		assertEquals(ref.id, "built".act)
		assertEquals(resultCF(ref ? "1"), "built: 1")

		close(a, sys)
	}

	test("Register with asChild for a self-registered actor adds the tags of the message to its own tags") {
		// regression: the explicit `Register(asChild = true)` of an actor which had already registered itself
		// (the "upgrade") only added the children link - the tags of the message were dropped
		val sys = newSystem[String]("sys".act)
		val a = ActorBuilder[String, Int](0)
			.withId("upgraded".act)
			.setBehaviorPF { case (msg, _) => Some(s"upgraded: $msg") }
			.withTags(Set(ActorTag.Log))
			.withSystem(sys)
			.build()
		// the self-registration is in, with the tags of the builder only
		assertEquals(awaitRefByTags(sys, ActorTag.Log).id, "upgraded".act)
		expectFailureCF(sys ? AskForRef(tags = Set(ActorTag.Stats)), NoRefFound(Set(ActorTag.Stats)))

		resultCF(sys ? Register(LocalActorRef(a), Set(ActorTag.Stats), asChild = true)) match {
			case Ref(ref) => assertEquals(ref.id, "upgraded".act)
			case other    => fail(s"Expected Ref, got $other")
		}

		// the tags are the union: the actor is found by the tags of the upgrade...
		val ref = refByTags(sys, ActorTag.Stats)
		assertEquals(ref.id, "upgraded".act)
		assertEquals(resultCF(ref ? "1"), "upgraded: 1")
		// ... it keeps its own tags, and it is found by both together
		assertEquals(refByTags(sys, ActorTag.Log).id, "upgraded".act)
		assertEquals(refByTags(sys, ActorTag.Log, ActorTag.Stats).id, "upgraded".act)
		// and the upgrade still made it a child of the system: its id is taken
		expectFailureCF(sys ? Spawn(actorId = "upgraded".act), InvalidIdException("upgraded".act))
		expectFailureCF(sys ? RegisterAsChild(LocalActorRef(a)), InvalidIdException("upgraded".act))

		close(a, sys)
	}

	// ============================================================================
	// 22. Tags of actor systems
	// ============================================================================

	test("a system with custom tags is discoverable by them and still by the System tag") {
		val sys = ActorSystem[String]("custom".act, Actor.defBeat, Set(ActorTag.Log, ActorTag.Stats))
		// the system registers itself in its own actorRefs with its custom tags
		assertEquals(refByTags(sys, ActorTag.Log, ActorTag.Stats).id, "custom".act)
		// the constructor always unions the System tag with the user-provided tags
		assertEquals(refByTags(sys, ActorTag.System).id, "custom".act)
		assertEquals(refByTags(sys, ActorTag.System, ActorTag.Log).id, "custom".act)
		// and in its own systems map
		assertEquals(systemRef(sys, AskForSystem(tags = Set(ActorTag.Stats))).id, "custom".act)
		assertEquals(systemRef(sys, AskForSystem(tags = Set(ActorTag.System, ActorTag.Log))).id, "custom".act)
		close(sys)
	}

	// ============================================================================
	// 23. Tags inherited by spawned actors
	// ============================================================================

	test("children spawned by a tagged actor inherit its tags plus the Child tag") {
		val sys = newSystem[String]("sys".act)
		val parent = ActorBuilder[String, Int](0)
			.withId("parent".act)
			.setBehaviorPF { case (msg, _) => Some(s"parent: $msg") }
			.withTags(Set(ActorTag.Log))
			.withSystem(sys)
			.build()

		val child = spawn(parent)(SystemMsg.Spawn())
		// the parent has Log but not Child, so {Log, Child} uniquely identifies the child
		assertEquals(awaitRefByTags(sys, ActorTag.Log, ActorTag.Child).id, child.id)
		assertEquals(awaitRefByTags(sys, ActorTag.Child).id, child.id)
		// a plain Log query matches both the parent and the child
		val logId = awaitRefByTags(sys, ActorTag.Log).id
		assert(Set("parent", child.id).contains(logId), s"the Log query returned an unexpected actor: $logId")

		// the grandchild inherits the same set - Child is not duplicated
		val grandchild = spawn(child)(SystemMsg.Spawn())
		val gcId = awaitRefByTags(sys, ActorTag.Log, ActorTag.Child).id
		assert(Set(child.id, grandchild.id).contains(gcId), s"the {Log, Child} query returned an unexpected actor: $gcId")

		close(parent); close(sys)
	}
}

