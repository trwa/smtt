package smtt.offchain

import java.util.concurrent.{Executors, ScheduledExecutorService, TimeUnit}

import scala.concurrent.{Future, Promise}

/** The pause between two reads of [[ProviderView]], on a timer of its own, so the wait depends on
  * no provider: one daemon thread, which only completes the futures it scheduled.
  */
private[offchain] object Pause:
  private lazy val timer: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { task =>
      val thread = Thread(task, "smtt-pause")
      thread.setDaemon(true)
      thread
    }

  /** A future that completes after `ms` milliseconds, without blocking a thread meanwhile. */
  def of(ms: Long): Future[Unit] =
    val done = Promise[Unit]()
    val _ = timer.schedule((() => done.success(())): Runnable, ms, TimeUnit.MILLISECONDS)
    done.future
