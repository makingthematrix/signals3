# Persistence

Persistence is a crucial feature of the Actor architecture, needed for the ability to shutdown and restart the system - or a single actor - with the exactly same state. It is also important for the ability of shutting down a malfunctioning actor and restarting it, although in this case we mostly likely want it to start with a default state and empty message queues. In short, the whole concept of "let it crash" relies on persistence.

## Architecture

The architecture of persistence mirrors the architecture of the logging feature:

* A singleton implemented as a Scala `object Persistence`.
  * It exposes a way to inject logic that persists a piece of data that describes an actor.
  * Unlike the logging architecture, in persistence we also need the opposite way: to inject logic that turns persisted data into a piece of data that describes an actor.
* The required logic needs to be delivered by the user. We can assume this will be a simple JSON library + Java NIO or another file management library. We can aid the user in this by providing a few utility structures:
  * `trait Persist` with abstract methods `persist` and `recover`. These methods can be mocked in tests and implemented in production with the library of the user's choice.
  * `case class ActorData` that holds all information needed to recreate an actor instance with the same internal state as in the moment of persisting. Ideally, an instance of `ActorData` will consist only of primitive types + strings and collections of them. This connects Persistence to Behaviors that hold identifiers for all functions used by actors.
  * A method for creating `ActorData` out of a working actor. Such a method will necessarily need logic to know how to turn a message (the `Msg` type) and the state (`State`) into strings. 
  * A method for recreating an actor from `ActorData`, given the opposite versions of methods from the bullet point above, that turn the serialized messages and state into their original types.
  * For simplicity, we assume `Msg` and `State` are always either enums, case classes, or sealed trait hierarchies. Ideally, they should be simple data structures, holding no references to other instances, no functions (this is what Behaviors are for), and no complicated collections that require their own initialization.
  * We can also foresee a need for logic that will be used to create an actor of a specific type, in a later stage: at first, we assume all persisted actors are of the default `BaseActor` type, but later we may try to extend the functionality to handle `BaseActor`'s subtypes.
* Similar to the logging functionality (`object Logger` + `class LogActor`), `object Persistence` is associated with `class PersistenceActor`. All the other actors should NOT call `object Persistence`  directly, but only through `PersistenceActor`, via sending and receiving system messages to it and from it.
  * We can foresee a need for new system messages (`SystemMsg`). Especially, `ActorData` might be such a new system message - or it can be a separate case class, and an instance of it might be wrapped in a system message.
  * There is already a system message `Spawn` which serves a similar purpose: It describes an actor that is to be created as a new child of an actor that receives `Spawn`. We may use `Spawn` and the logic that handles it as a template for the new logic of sending and receiving `ActorData` and creating actors with it. Then, it is possible that we can replace `Spawn` with the new logic altogether.
* For tests, we will add upickle (https://github.com/com-lihaoyi/upickle) as a dependency (following the rule that there should be no dependencies in the core project, but it's allowed for tests and other modules). Having a popular Scala JSON library to test the feature should help us implement it in a way that will make it easy for the users to provide the required logic.

---

The remaining part pf the document is intentionally left to be created and modified by the AI agent. It should contain the TODO list, implementation notes, found vulnerabilities and bugs, as well as the history of the work on the feature. 
