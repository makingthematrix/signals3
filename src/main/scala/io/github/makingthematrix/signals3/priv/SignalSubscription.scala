package io.github.makingthematrix.signals3.priv

import io.github.makingthematrix.signals3.{EventContext, Logger, Signal}

import scala.concurrent.{ExecutionContext, Future}
import scala.ref.WeakReference
import scala.util.{Failure, Try}

final private[signals3] class SignalSubscription[V](source: Signal[V],
                                                    f: V => Unit,
                                                    executionContext: Option[ExecutionContext] = None
                                                 )(using context: WeakReference[EventContext])
  extends BaseSubscription(context) with SignalSubscriber {

  /** Dispatches the current value to the subscriber. An exception thrown by a subscriber working in
    * another execution context than the signal's updater cannot propagate to anyone - it is reported
    * to the Logger instead of being swallowed; see [[StreamSubscription.onEvent]]. The synchronous
    * dispatch still propagates the exception to the updater and to the recovery guards upstream.
    */
  override def changed(currentContext: Option[ExecutionContext]): Unit = synchronized {
    source.value.foreach { event =>
      if (subscribed) executionContext match {
        case Some(ec) if !currentContext.contains(ec) =>
          Future {
            if (subscribed) Try(f(event)) match {
              case Failure(t) =>
                Logger.error("SignalSubscription.changed", "Exception thrown inside a signal subscriber", t)
              case _ =>
            }
          }(using ec)
        case _ => f(event)
      }
    }
  }

  override protected[signals3] def onSubscribe(): Unit = monitor.synchronized {
    source.subscribe(this)
    changed(None) // refresh the subscriber with current value
  }

  override protected[signals3] def onUnsubscribe(): Unit = monitor.synchronized {
    source.unsubscribe(this)
  }
}
