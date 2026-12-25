package io.github.makingthematrix.signals3.actors

// this is on purpose not a sealed trait to enable the user to define their own tags
trait ActorTag (val name: String)

object ActorTag {
  case object Log    extends ActorTag("log")
	case object Stats  extends ActorTag("stats")
	case object System extends ActorTag("system")
	case object Child  extends ActorTag("child")

	/** Maps a tag name back to a well-known [[ActorTag]]. Returns `None` for unknown
	  * names — user-defined tags cannot be recovered from their name alone.
	  * Used during persistence recovery (Phase 4). */
	private[actors] def tagFromName(name: String): Option[ActorTag] = name match {
		case "log"    => Some(Log)
		case "stats"  => Some(Stats)
		case "system" => Some(System)
		case "child"  => Some(Child)
		case _        => None
	}
}
