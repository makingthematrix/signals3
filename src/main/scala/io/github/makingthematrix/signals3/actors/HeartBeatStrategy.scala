package io.github.makingthematrix.signals3.actors

import scala.concurrent.duration.{DurationLong, FiniteDuration, MILLISECONDS}
import HeartBeatStrategy.*
import HeartBeatId.*
import io.github.makingthematrix.signals3.Logger

import java.util.concurrent.ConcurrentHashMap
import scala.jdk.CollectionConverters.*

/**
	* Represents a strategy for configuring the heartbeat of an actor.
	*
	* This enum defines various approaches to managing heartbeat intervals, suitable for
	* different scenarios based on the requirements of responsiveness.
	*/
enum HeartBeatStrategy(val timeout: FiniteDuration) {
	case Linear(ms: FiniteDuration, tm: FiniteDuration = 5.second)                                    extends HeartBeatStrategy(tm)
	case Reactive(shortMs: FiniteDuration, longMs: FiniteDuration, tm: FiniteDuration = 5.second)     extends HeartBeatStrategy(tm)
	case CustomLinear(interval: () => FiniteDuration, tm: FiniteDuration = 5.second)                  extends HeartBeatStrategy(tm)
	case CustomReactive(interval: (hasMsg: Boolean) => FiniteDuration, tm: FiniteDuration = 5.second) extends HeartBeatStrategy(tm)
	
	/** The persistence id of this strategy — the serialized form for `Linear`/`Reactive`,
	  * the registry id for custom strategies. See [[HeartBeatStrategy.idOf]]. */
	def toId: HeartBeatId = HeartBeatStrategy.idOf(this)

	/** Whether this is a custom strategy (`CustomLinear`/`CustomReactive`) — one that holds a
	  * function and must be registered in the [[HeartBeatStrategy]] registry to survive
	  * persistence; `Linear`/`Reactive` serialize directly and bypass the registry. */
	def isCustom: Boolean = this match {
		case _: Linear         => false
		case _: Reactive       => false
		case _: CustomLinear   => true
		case _: CustomReactive => true
	}
}

/**
	* A registry of custom heartbeat strategies, paired with serialization helpers for the
	* simple strategies.
	*/
object HeartBeatStrategy {
	// The registry of custom heartbeat strategies, keyed by id. A ConcurrentHashMap with all
	// writes under `lock`, like the Behaviors registries: the reads are lock-free, and the
	// check-and-insert of `register` is one atomic step under `lock`.
	private val strategies = new ConcurrentHashMap[HeartBeatId, HeartBeatStrategy]()
	private val lock = new AnyRef

	// The serialized-form prefixes. A string starting with one of these is parsed as a simple
	// strategy by `strategyOf`; anything else is looked up in the registry. They are defined
	// before `register` because `register` refuses ids that collide with them.
	private val LinearPrefix = "linear:"
	private val ReactivePrefix = "reactive:"

	/**
		* Registers a custom heartbeat strategy under the given id.
		*
		* @param id the unique id for the strategy; must not start with `"linear:"` or
		*           `"reactive:"` — those prefixes are reserved for the serialized forms of the
		*           simple strategies, and `strategyOf` always parses them instead of looking up
		*           the registry (see the object scaladoc)
		* @param strategy the strategy to register — typically a `CustomLinear` or `CustomReactive`
		* @return `true` if registered; `false` if the id is already taken (the existing entry
		*         is kept) or collides with a serialized-form prefix (a warning is logged)
		*/
	def register(id: HeartBeatId, strategy: CustomLinear | CustomReactive): Boolean = lock.synchronized {
		if (id.startsWith(LinearPrefix) || id.startsWith(ReactivePrefix)) {
			Logger.warn("HeartBeatStrategy.register",
				s"Id '$id' collides with a serialized-form prefix; registration refused")
			false
		}
		else if (strategies.containsKey(id)) false
		else {
			strategies.put(id, strategy)
			true
		}
	}

	/** Registers a strategy and returns its persistence id.
	  *
	  * For `Linear`/`Reactive`, the serialized form is returned and the registry is not
	  * touched. For custom strategies, a new registry id is generated and the strategy
	  * is stored under it.
	  *
	  * @param strategy the strategy to register
	  * @return the persistence id — serialized form or generated registry id
	  */
	def register(strategy: HeartBeatStrategy): HeartBeatId = lock.synchronized {
		val id = idOf(strategy)
		if (id.nonEmpty) id else {
			val id2 = generateId(strategy)
			strategies.put(id2, strategy)
			id2
		}
	}

	/**
		* Removes the strategy registered under the given id.
		*
		* @return `true` if a strategy was removed; `false` if nothing was registered under this id
		*/ 
	def unregister(id: HeartBeatId): Boolean = lock.synchronized { strategies.remove(id) != null }

	/**
		* Returns whether a strategy is registered under the given id.
		*/
	def isRegistered(id: HeartBeatId): Boolean = strategies.containsKey(id)

	private def serializeDuration(d: FiniteDuration): String = d.toMillis.toString

	private def parseDuration(s: String): Option[FiniteDuration] =
		s.toLongOption.map(FiniteDuration(_, MILLISECONDS))

	/**
		* Returns the persistence id of a heartbeat strategy.
		*
		* For `Linear` and `Reactive`, this is the serialized form (e.g. `"linear:100:5000"`)
		* and the registry is not involved. For `CustomLinear` and `CustomReactive`, this is the
		* registry id under which an equal strategy (same function reference) is registered.
		*
		* @param strategy the strategy to identify
		* @return the serialized form or registry id; empty string if a custom strategy is not found in the registry
		*/
	def idOf(strategy: HeartBeatStrategy): HeartBeatId = strategy match {
		case _: Linear => generateId(strategy)
		case _: Reactive => generateId(strategy)
		case custom @ (CustomLinear(_, _) | CustomReactive(_, _)) =>
			lock.synchronized {
				strategies.asScala.find { case (_, v) => v == custom }.map(_._1).getOrElse(HeartBeatId.Empty)
			}
	}

	private def generateId(strategy: HeartBeatStrategy): HeartBeatId = strategy match {
		case Linear(ms, tm)                => s"$LinearPrefix${serializeDuration(ms)}:${serializeDuration(tm)}".hb
		case Reactive(shortMs, longMs, tm) => s"$ReactivePrefix${serializeDuration(shortMs)}:${serializeDuration(longMs)}:${serializeDuration(tm)}".hb
		case _: CustomLinear               => HeartBeatId.prefix("custom-linear-")
		case _: CustomReactive             => HeartBeatId.prefix("custom-reactive-")
	}

	/**
		* Resolves a persistence id back to a heartbeat strategy — the reverse of [[idOf]].
		*
		* A string starting with `"linear:"` or `"reactive:"` is parsed as the corresponding
		* simple strategy; any other string is looked up in the registry. A string that neither
		* parses nor is registered gives `None`.
		*
		* @param id the persistence id (serialized form or registry id); empty string gives `None`
		* @return the resolved strategy, or `None` if the id cannot be resolved
		*/
	def get(id: HeartBeatId): Option[HeartBeatStrategy] =
		if (id.startsWith(LinearPrefix)) parseLinear(id.str)
		else if (id.startsWith(ReactivePrefix)) parseReactive(id.str)
		else Option(strategies.get(id))

	// Parses "linear:<ms_millis>:<tm_millis>" back into a Linear strategy.
	private def parseLinear(s: String): Option[HeartBeatStrategy] = {
		val parts = s.stripPrefix(LinearPrefix).split(":")
		if (parts.length == 2)
			for {
				ms <- parseDuration(parts(0))
				tm <- parseDuration(parts(1))
			} yield Linear(ms, tm)
		else None
	}

	// Parses "reactive:<short_millis>:<long_millis>:<tm_millis>" back into a Reactive strategy.
	private def parseReactive(s: String): Option[HeartBeatStrategy] = {
		val parts = s.stripPrefix(ReactivePrefix).split(":")
		if (parts.length == 3)
			for {
				shortMs <- parseDuration(parts(0))
				longMs  <- parseDuration(parts(1))
				tm      <- parseDuration(parts(2))
			} yield Reactive(shortMs, longMs, tm)
		else None
	}
}
