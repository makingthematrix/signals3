package io.github.makingthematrix.signals3.priv

import scala.concurrent.{ExecutionContext, Future}
import io.github.makingthematrix.signals3.{EventContext, Logger, Stream}

import scala.ref.WeakReference
import scala.util.{Failure, Try}

final private[signals3] class StreamSubscription[E](source: Stream[E],
                                                  f: E => Unit,
                                                  executionContext: Option[ExecutionContext] = None
                                                 )(using context: WeakReference[EventContext])
  extends BaseSubscription(context) with StreamSubscriber[E]{

  /** Dispatches the event to the subscriber. When the subscriber works in another execution context
    * than the publisher, the dispatch happens in a future and an exception thrown by the subscriber
    * cannot propagate to anyone: the publisher has already returned and no upstream recovery guard
    * can see it. It used to be swallowed here silently - which kept failing intakes invisible - so
    * it is reported to the Logger instead. In the synchronous dispatch the exception still propagates
    * to the publisher and to the `recover`/`ignoreExceptions` guards upstream, which is how the
    * recovery machinery works, so it must not be caught here.
    */
  override def onEvent(event: E, currentContext: Option[ExecutionContext]): Unit =
    if (subscribed)
      executionContext match {
        case Some(ec) if !currentContext.contains(ec) =>
          Future {
            if (subscribed) Try(f(event)) match {
              case Failure(t) =>
                Logger.error("StreamSubscription.onEvent", "Exception thrown inside a stream subscriber", t)
              case _ =>
            }
          }(using ec)
        case _ => f(event)
      }

  override protected[signals3] def onSubscribe(): Unit = monitor.synchronized {
    source.subscribe(this)
  }

  override protected[signals3] def onUnsubscribe(): Unit = monitor.synchronized {
    source.unsubscribe(this)
  }
}
