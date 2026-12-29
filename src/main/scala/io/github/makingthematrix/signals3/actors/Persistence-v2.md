# Persistence v2

This is continuation of the task described in actors/Persistence.md and then amended in actors/Persistence-Vulnerabilities.md.
The first part was focused on persisting and recovering a single actor. The second part (v2) concerns persisting and recovering a whole network of actors - which can come in two versions:
1. An instance of `ActorSystem` with references to all the other actors in the system. In this case, persisting will first work on the main `ActorSystem` instance and then traverse the list of references in a loop. 
2. A hierarchy of parent and children actors without an actor system. In this case, persisting needs to work recursively from the top parent, through the children,  grandchildren, etc.
If the persisted data is stored in one file or many files, one per actor, is up to the user. If that information is needed for implementation performance (for example) we may assume the latter (one file per actor).
The recovery works in 3 phases:
1. All actors are recovered from the file(s) through `ActorData` instances. They don't have yet references to other actors (parent, system, children, actorRefs, systems - all are empty)
2. All the references are updated through sending, receiving, and processing system messages: `SystemMsg.Register`, `SystemMsg.RegisterAsChild`, `SystemMsg.RegisterSystem`. It is unclear yet if a special new system message for registering a parent is necessary.
3. For each sent system message, the recovery process expects confirmation (`SystemMsg.Done`). When all messages are confirmed, the process ends and returns a successful `CloseableFuture`.

## Complications

1. `ActorSystem` is a special subclass of `BaseActor`. For now, the recovery process can rebuild only `BaseActor` instances, through `ActorData` and `ActorBuilder. A special field (e.g. `val isSystem: Boolean`) is necessary that would lead to a special path for recovering an instance of `ActorSystem`.
2. A network of actors may consist of actors with different parametrized types for `Msg` and `State`. For now, recovering one actor requires the user to know the concrete types for both. This might not be possible in v2: for example, an actor system might contain a `LogActor`, and a parent might spawn a specialized child which uses different `Msg` and `State`. I imagine we might need to persist class tags in `ActorData` and, when recovering, implement logic similar to `ActorRef`/`AnyActorRef` and the methods `as[M]`, `toRef`, and `mismatch`. -- this point requires research and brainstorming.

## Additional tasks

1. `SystemMsg.Spawn` and its handling can be rewritten to use `ActorData`. This might become a path for recovering hierarchies of parent-children actors without an actor system: the recovery process may send ` Spawn` message to the parent, making it spawn a child with the given `ActorData` configuration, and then the `ActorRef` to the child might be used to further recover grandchildren, etc.
2. /brainstorming - Discuss if it makes sense to switch from `ActorBuilder` to `ActorFactory`: Every time we want to create/recover an actor with `ActorBuilder`, we create a new instance of `ActorBuilder`, feed it the configuration from scratch, and call `.build()`. The `ActorFactory` would be one Scala `object` that could be pre-configured, and then we would call `.build(actorData)`, fetching all the remaining configuration and getting a specific actor instance. 
3. Regarding point 10 in actors/Persistence-Vulnerabilities.md: If we don't switch to `ActorFactory`, maybe it at least makes sense to change the fields of `ActorBuilder` to `var`, so that it's not rebuilt with every method call. 
4. Write a serializer for `SystemMsg` and add a collection of unprocessed `SystemMsg`-s to `ActorData`. It will help recreate the system thruthfully, but also later serialization/deserialization of SystemMsg might be re-used for sending system messages over the internet. 
5. Same for `LogMsg`. In both cases it will be important to write a utility method for escaping special characters in serialized messages. 
6. Regarding point 9 in actors/Persistence-Vulnerabilities.md: For an actor with a large message backlog, every Persistence.persist(actor) call serializes the entire queue. On-demand persist called frequently (e.g., periodic checkpointing) would repeatedly serialize the same messages. No incremental or differential snapshot mechanism exists. Possible fix: track a "dirty" flag or message-queue high-water mark to avoid re-serializing unchanged messages.
7. Create a new `SystemMsg.Persist` message. When an actor receives such method, it proccesses it by triggering the persistence process on demand. As discussed above, the process works different for `BaseActor` (recurrent, working on a tree of parents-children) and for `ActorSystem` (linear, firs persisting the given instance of `ActorSystem` and then all its `actorRefs`).

## Architecture changes

* Persisting: A call to `Persistence.persist(this)` will now trigger the persisting process for the whole actor network, not only the actor at hand.
* Recovering: A call to `Persistence.recover(actorId)` first recovers its `ActorData`, checks if it's an `ActorSystem`, and proceeds to recover it and all the actors whose identifiers are stored in the given `ActorData`, and then tries to connect them. Since the connections are created through sending, receiving, and processing messages, and each connection is confirmed, the method will now return `CloseableFuture[ActorRef[?]]`. The future finishes with success when the whole operation ends and returns an `ActorRef` to the actor with the given `actorId`, or it fails with an error.

---

This part is left for the AI agent to add brainstarming notes, the to-do list, and then keep track of implementation.