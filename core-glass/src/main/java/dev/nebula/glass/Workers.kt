package dev.nebula.glass

import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Background threads the module adds to host processes. Each is serial (tasks run in order) and its one daemon
 * thread exits after [IDLE_SECONDS] without work, so an idle launcher or SystemUI carries none of them.
 */
object Workers {
    private const val IDLE_SECONDS = 20L

    /** A serial executor whose thread starts on demand and stops when idle. */
    fun serial(name: String, priority: Int = Thread.NORM_PRIORITY): ExecutorService =
        ThreadPoolExecutor(1, 1, IDLE_SECONDS, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
            Thread(r, name).apply { isDaemon = true; this.priority = priority }
        }.apply { allowCoreThreadTimeOut(true) }

    /** Small disk / provider work (editor saves, settings reads): one shared queue for every hook. */
    val io: ExecutorService by lazy { serial("NebulaIo", Thread.NORM_PRIORITY - 1) }
}
