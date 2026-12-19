package io.github.makingthematrix.signals3

import io.github.makingthematrix.signals3.actors.MutableActor

import java.util.concurrent.ConcurrentHashMap
import scala.reflect.ClassTag
import scala.util.chaining.scalaUtilChainingOps

/**
	* A singleton storage of behaviors - the ''behavior library''.
	*
	* A behavior is a function (total or partial) paired with a unique id. Behaviors are used mainly by actors
	* (see [[io.github.makingthematrix.signals3.actors.MutableActor]]) - but not only by them. Any code can register
	* a reusable behavior here and then ask for it by id, which makes it possible to e.g. add a behavior to an actor
	* without passing the function around, only its id.
	*
	* The library keeps four kinds of behaviors:
	* - '''Beh''' - a tuple of an id and a total function, meant for the four of five lifecycle events: 
	*   `onInit`, `onPause`, `onUnpause`, `onClose`.
	* - '''Fail''' - a tuple of an id and function that takes a Throwable: meant for when one of the lifecycle
	* events fail
	*  - '''PBeh''' - a ''partial'' behavior: a partial function which tries to process an incoming message
	*    and may decide that it doesn't handle it (the former `Actor.Beh`);
	*  - '''TBeh''' - a ''total'' behavior: a total function which always runs, no matter what message came in.
	*    Total behaviors are meant for the fifth lifecycle event of an actor: `onBeat`
	*
	* Registration is dynamic: new behaviors can be registered (and unregistered) at runtime through the methods
	* of this object.
	*
	* All behaviors share one global id space: an id is unique across all four kinds - no two behaviors
	* anywhere in the system share an id. This is on purpose: ids double as debugging handles (they show up
	* in logs, crash traces, and serialized state), so they must never be ambiguous. Every registration
	* method checks all the registries and refuses an id that is already taken; every kind is however kept
	* in its own registry, so retrieval is by kind (e.g. [[getBeh]] only sees [[Beh]]).
	*/
object Behaviors {
	type Beh = (id: BehId, f: () => Any)
	type Fail = (id: FailId, f: Throwable => Any)

	// The registries of behaviors, keyed by id. They are ConcurrentHashMaps: the library is a global
	// singleton - behaviors are registered, unregistered, and looked up from many threads at once
	// (builders, stream lifecycle events, system messages, every actor dispatch). The reads are lock-free;
	// every write is taken under `lock`, which makes the cross-registry uniqueness check atomic.
	private val behs = new ConcurrentHashMap[BehId, () => Any]()
	private val fails = new ConcurrentHashMap[FailId, Throwable => Any]()

	private val lock = new AnyRef

	def registerBeh(beh: Beh): Boolean = lock.synchronized {
		if (isRegistered(beh.id)) false
		else {
			behs.put(beh.id, beh.f)
			true
		}
	}

	/**
		* Registers a [[Beh]] function under a newly generated id and returns that id. The id prefix
		* defaults to `"beh"` but can be customized to make the ids easier to tell apart in logs
		* (e.g. `"onInit"` for the `onInit` lifecycle event).
		*/
	inline def registerF(f: () => Any, prefix: String = "beh"): BehId =
		BehId.prefix(prefix).tap { id => registerBeh(id -> f) }
	
	def registerFail(fail: Fail): Boolean = lock.synchronized {
		if (isRegistered(fail.id)) false
		else {
			fails.put(fail.id, fail.f)
			true
		}
	}

	/**
		* Registers a [[Fail]] function under a newly generated id and returns that id. The id prefix
		* defaults to `"fail"` but can be customized (e.g. `"onCloseFailed"` for the failure handlers
		* of the `onClose` lifecycle event).
		*/
	def registerFailCase(f: Throwable => Any, prefix: String = "fail"): FailId =
		FailId.prefix(prefix).tap { id => registerFail(id -> f) }
	
	def getBeh(id: BehId): Option[Beh] = Option(behs.get(id)).map(f => id -> f)
	def getFail(id: FailId): Option[Fail] = Option(fails.get(id)).map(f => id -> f)

	object Beh {
		inline def unapply(id: BehId): Option[Beh] = getBeh(id)

		def register(behId: BehId, f: () => Any): Option[Beh] =
			if (!behId.isEmpty) {
				if (registerBeh(behId -> f)) Some(behId -> f)
				else {
					Logger.warn("Beh.register", s"Behavior with id $behId is already registered")
					None
				}
			} else Some(registerF(f) -> f)

		inline def register(f: () => Any): Beh = register(BehId.Empty, f).get

		inline def unregister(id: BehId): Boolean = behs.remove(id) != null
	}

	object Fail {
		inline def unapply(id: FailId): Option[Fail] = getFail(id)

		def register(failId: FailId, t: Throwable => Any): Option[Fail] =
			if (!failId.isEmpty) {
				if (registerFail(failId -> t)) Some(failId -> t)
				else {
					Logger.warn("Fail.register", s"Fail with id $failId is already registered")
					None
				}
			} else Some(registerFailCase(t) -> t)

		inline def register(t: Throwable => Any): Fail = register(FailId.Empty, t).get

		inline def unregister(id: FailId): Boolean = fails.remove(id) != null
	}
	/**
		* The type of a custom behavior: a partial function that takes a message and an actor and returns an optional response.
		*/
	type PF[Msg, State] = PartialFunction[(Msg, MutableActor[Msg, State]), Option[Msg]]

	/**
		* A ''partial'' behavior: a partial function (`PF`) paired with a unique id.
		*
		* A partial behavior tries to process an incoming message. If not successful, the message is either ignored
		* or an `unhandledMsg` error is being returned to the sender.
		*/
	private type PBeh[Msg, State] = (id: PBehId, pf: PF[Msg, State])

	/**
		* The type of a total behavior function: it takes the actor and always runs, no matter what message came in.
		*
		* Total behaviors are meant for the fifth lifecycle event of an actor: `onBeat` - functions which should
		* be executed at every heartbeat of the actor rather than in response to a particular message.
		* The other four lifecycle events - `onInit`, `onPause`, `onUnpause`, `onClose` - use the simpler [[Beh]]
		* functions instead (with failures handled by [[Fail]]).
		*/
	type TF[Msg, State] = MutableActor[Msg, State] => Any

	/**
		* A ''total'' behavior: a total function (`TF`) paired with a unique id.
		*/
	private type TBeh[Msg, State] = (id: TBehId, tf: TF[Msg, State])

	// Behaviors of all message and state types share one registry, so the stored functions are untyped.
	// Both partial and total behaviors store the ClassTags of their message and state types alongside
	// the erased function, so a retrieval can verify them instead of trusting the caller to ask
	// for the same types.
	// A partial function as stored in the registry: the erased function plus the ClassTags of the message
	// and state types it was registered with.
	private type AnyPF = (pf: PartialFunction[(?, MutableActor[?, ?]), Option[Any]], msgTag: ClassTag[?], stateTag: ClassTag[?])
	object AnyPF {
		inline def apply[Msg, State](pf: PartialFunction[(Msg, MutableActor[Msg, State]), Option[Any]], msgTag: ClassTag[Msg], stateTag: ClassTag[State]): AnyPF =
			(pf.asInstanceOf[PartialFunction[(?, MutableActor[?, ?]), Option[Any]]], msgTag, stateTag)
	}
	// A total function as stored in the registry: the erased function plus the ClassTags of the message
	// and state types it was registered with.
	private type AnyTF = (tf: MutableActor[?, ?] => Any, msgTag: ClassTag[?], stateTag: ClassTag[?])
	object AnyTF {
		inline def apply[Msg, State](tf: MutableActor[Msg, State] => Any, msgTag: ClassTag[Msg], stateTag: ClassTag[State]): AnyTF =
			(tf.asInstanceOf[MutableActor[?, ?] => Any], msgTag, stateTag)
	}

	// The registry of partial behaviors, keyed by id. A ConcurrentHashMap with all writes under `lock`,
	// like the other registries.
	private val pbehs = new ConcurrentHashMap[PBehId, AnyPF]()
	// The registry of total behaviors, keyed by id.
	private val tbehs = new ConcurrentHashMap[TBehId, AnyTF]()

	// Ids are globally unique across all four registries - see the object scaladoc. Every `register*`
	// method checks all of them before accepting an id - the check and the insert are one atomic step
	// under `lock`.
	def isRegistered(id: BehId | FailId | PBehId | TBehId): Boolean =
		behs.containsKey(id) || fails.containsKey(id) || pbehs.containsKey(id) || tbehs.containsKey(id)

	/**
		* Registers a new partial behavior in the library. The `ClassTag`s of the message and state types
		* are stored together with the behavior and verified at retrieval.
		*
		* @param pbeh The partial behavior to register: a tuple of a unique id and a partial function.
		* @return `true` if the behavior was registered, `false` if this id is already taken by any behavior
		*         of any kind (the existing one is kept).
		*/
	def registerPBeh[Msg, State](pbeh: PBeh[Msg, State])(using msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Boolean = lock.synchronized {
		if (isRegistered(pbeh.id)) false
		else {
			pbehs.put(pbeh.id, AnyPF(pbeh.pf, msgTag, stateTag))
			true
		}
	}

	inline def registerPF[Msg : ClassTag, State : ClassTag](pf: PF[Msg, State], prefix: String = "pbeh"): PBehId =
		PBehId.prefix(prefix).tap { id => registerPBeh(id -> pf) }

	/**
		* Returns the partial behavior registered under the given id, if any.
		*
		* The library stores behaviors of all message and state types in one registry. The message and state
		* `ClassTag`s of a partial behavior are stored at registration; a retrieval is successful only when
		* the given `ClassTag`s are equal to the stored ones - a behavior registered with different types
		* is not returned, instead of being cast blindly and crashing later.
		*
		* @param id The id of the partial behavior.
		* @return The partial behavior, or `None` if there is no partial behavior with this id or it was
		*         registered with different message or state types.
		*/
	def getPBeh[Msg, State](id: PBehId)(using msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Option[PBeh[Msg, State]] =
		Option(pbehs.get(id)).flatMap { entry =>
			if (entry.msgTag == msgTag && entry.stateTag == stateTag)
				Some(id -> entry.pf.asInstanceOf[PF[Msg, State]])
			else {
				Logger.debug("Behaviors.getPBeh", s"Wrong-typed retrieval tried for id $id")
				None
			}
		}

	object PBeh {
		inline def unapply[Msg : ClassTag, State : ClassTag](id: PBehId): Option[PBeh[Msg, State]] = getPBeh(id)

		extension [Msg, State] (pbeh: PBeh[Msg, State]) {
			inline def pf(msg: Msg, actor: MutableActor[Msg, State]): Any = pbeh.pf(msg, actor)
			inline infix def orElse(otherPBeh: PBeh[Msg, State])(using ClassTag[Msg], ClassTag[State]): PBeh[Msg, State] = PBeh.or(pbeh, otherPBeh)
			inline infix def andThen(otherPBeh: PBeh[Msg, State])(using ClassTag[Msg], ClassTag[State]): PBeh[Msg, State] = PBeh.and(pbeh, otherPBeh)
			inline def isDefinedAt(msg: Msg, actor: MutableActor[Msg, State]): Boolean = pbeh.pf.isDefinedAt(msg, actor)
		}

		inline def or[Msg : ClassTag, State : ClassTag](newPBehId: PBehId, pbeh1: PBeh[Msg, State], pbehs: PBeh[Msg, State]*): Option[PBeh[Msg, State]] =
			register(newPBehId, (pbeh1 :: pbehs.toList).map(_.pf).reduce(_ orElse _))

		inline def or[Msg : ClassTag, State : ClassTag](pbeh1: PBeh[Msg, State], pbehs: PBeh[Msg, State]*): PBeh[Msg, State] = or(PBehId.Empty, pbeh1, pbehs*).get

		def orElseId[Msg : ClassTag, State : ClassTag](newPBehId: PBehId, pbehId1: PBehId, pbehIds: PBehId*): Option[PBeh[Msg, State]] = {
			val validPBehs = getValidPBehs[Msg, State](pbehId1, pbehIds*)
			if (validPBehs.nonEmpty) or(newPBehId, validPBehs.head, validPBehs.tail*) else None
		}

		def and[Msg : ClassTag, State : ClassTag](newPBehId: PBehId, pbeh1: PBeh[Msg, State], pbehs: PBeh[Msg, State]*): Option[PBeh[Msg, State]] =  {
			val newPf: PF[Msg, State] = (pbeh1 :: pbehs.toList).map(_.pf).reduce { case (pf1, pf2) =>
				val pf: PF[Msg, State] = { case (msg, actor) if pf1.isDefinedAt(msg, actor) || pf2.isDefinedAt(msg, actor) =>
					val rsp1 = if (pf1.isDefinedAt(msg, actor)) pf1(msg, actor) else None
					val rsp2 = if (pf2.isDefinedAt(msg, actor)) pf2(msg, actor) else None
					rsp2.orElse(rsp1)
				}
				pf
			}
			register(newPBehId, newPf)
		}

		inline def and[Msg : ClassTag, State : ClassTag](pbeh1: PBeh[Msg, State], pbehs: PBeh[Msg, State]*): PBeh[Msg, State] = 
			and(PBehId.Empty, pbeh1, pbehs*).get

		def andThenId[Msg : ClassTag, State : ClassTag](newPBehId: PBehId, pbehId1: PBehId, pbehIds: PBehId*): Option[PBeh[Msg, State]] = {
			val validPBehs = getValidPBehs[Msg, State](pbehId1, pbehIds*)
			if (validPBehs.nonEmpty) and(newPBehId, validPBehs.head, validPBehs.tail *) else None
		}

		private def getValidPBehs[Msg : ClassTag, State : ClassTag](pbehId1: PBehId, pbehIds: PBehId*): List[PBeh[Msg, State]] = {
			val (validIds, invalidIds) = (pbehId1 :: pbehIds.toList).partition(pbehs.containsKey)
			if (invalidIds.nonEmpty) {
				Logger.error("PBeh.getValidPBeh", s"Invalid partial behaviors: ${invalidIds.mkString(", ")}")
				Nil
			} else validIds.flatMap(getPBeh[Msg, State])
		}

		def register[Msg : ClassTag, State : ClassTag](pbehId: PBehId, pf: PF[Msg, State]): Option[PBeh[Msg, State]] =
			if (!pbehId.isEmpty) {
				if (registerPBeh(pbehId -> pf)) Some(pbehId -> pf)
				else {
					Logger.warn("PBeh.register", s"PBeh with id $pbehId is already registered")
					None
				}
			} else Some(registerPF(pf) -> pf)

		inline def register[Msg : ClassTag, State : ClassTag](pf: PF[Msg, State]): PBeh[Msg, State] = register(PBehId.Empty, pf).get

		inline def unregister(id: BehId): Boolean = pbehs.remove(id) != null
	}
	
	/**
		* Returns the total behavior registered under the given id, if any.
		*
		* The library stores behaviors of all message and state types in one registry. The message and state
		* `ClassTag`s of a total behavior are stored at registration; a retrieval is successful only when
		* the given `ClassTag`s are equal to the stored ones - a behavior registered with different types
		* is not returned, instead of being cast blindly and crashing later.
		*
		* @param id The id of the total behavior.
		* @return The total behavior, or `None` if there is no total behavior with this id or it was
		*         registered with different message or state types.
		*/
	def getTBeh[Msg, State](id: TBehId)(using msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Option[TBeh[Msg, State]] =
		Option(tbehs.get(id)).flatMap { entry =>
			if (entry.msgTag == msgTag && entry.stateTag == stateTag)
				Some(id -> entry.tf.asInstanceOf[TF[Msg, State]])
			else {
				Logger.debug("Behaviors.getTBeh", s"Wrong-typed retrieval tried for id $id")
				None
			}
		}

	/**
		* Registers a new total behavior in the library. The `ClassTag`s of the message and state types
		* are stored together with the behavior and verified at retrieval.
		*
		* @param tbeh The total behavior to register: a tuple of a unique id and a total function.
		* @return `true` if the behavior was registered, `false` if this id is already taken by any behavior
		*         of any kind (the existing one is kept).
		*/
	def registerTBeh[Msg, State](tbeh: TBeh[Msg, State])(using msgTag: ClassTag[Msg], stateTag: ClassTag[State]): Boolean = lock.synchronized {
		if (isRegistered(tbeh.id)) false
		else {
			tbehs.put(tbeh.id, AnyTF(tbeh.tf, msgTag, stateTag))
			true
		}
	}

	inline def registerTF[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State], prefix: String = "tbeh"): TBehId =
		TBehId.prefix(prefix).tap { id => registerTBeh(id -> tf) }

	object TBeh {
		inline def unapply[Msg : ClassTag, State : ClassTag](id: TBehId): Option[TBeh[Msg, State]] = getTBeh(id)

		def register[Msg : ClassTag, State : ClassTag](tbehId: TBehId, tf: TF[Msg, State]): Option[TBeh[Msg, State]] =
			if (!tbehId.isEmpty) {
				if (registerTBeh(tbehId -> tf)) Some(tbehId -> tf)
				else {
					Logger.warn("TBeh.register", s"Total behavior with id $tbehId is already registered")
					None
				}
			} else Some(registerTF(tf) -> tf)

		inline def register[Msg : ClassTag, State : ClassTag](tf: TF[Msg, State]): TBeh[Msg, State] = register(TBehId.Empty, tf).get

		inline def unregister(id: BehId): Boolean = tbehs.remove(id) != null
	}

	/**
		* Unregisters the behavior with the given id - whatever kind it is: a [[Beh]], a [[Fail]], a partial,
		* or a total behavior. Under the global id-uniqueness rule at most one behavior holds the id,
		* but all four registries are checked, which is a harmless safety net.
		*
		* @param id The id of the behavior to remove.
		* @return `true` if any behavior was removed, `false` if nothing was registered under this id.
		*/
	def unregister(id: BehId | FailId | TBehId | PBehId): Boolean = lock.synchronized {
		behs.remove(id) != null || fails.remove(id) != null || pbehs.remove(id) != null || tbehs.remove(id) != null
	}

	// for tests
	private[signals3] def reset(): Unit = lock.synchronized {
		behs.clear()
		fails.clear()
		tbehs.clear()
		pbehs.clear()
	}
}
