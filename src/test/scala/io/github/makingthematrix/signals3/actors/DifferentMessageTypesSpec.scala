package io.github.makingthematrix.signals3.actors

import io.github.makingthematrix.signals3.Threading.defaultContext
import munit.FunSuite

class DifferentMessageTypesSpec extends FunSuite {
	import AnyActorRef.*

	test("an erased registry entry preserves the reference and its declared tag in a Ref reply") {
		val actor = Utils.create[CharSequence]("dmt-entry") { case (msg, _) => Some(msg) }
		try {
			val ref = LocalActorRef(actor)
			val entry = AnyActorRef(ref)
			assertEquals(entry.id, actor.id)
			assert(entry.as[CharSequence].contains(ref))
			assert(entry.as[String].isEmpty)
			val reply = entry.toRef
			assert(reply.as[CharSequence].contains(ref))
			assert(reply.as[Any].isEmpty)
		} finally actor.close()
	}
}
