package ch.nokillswit

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A server on the loopback that takes every connection and closes it, and counts them: the proof that nothing connected, for a test
 * that says an app must not. A claim that nothing came is only as good as the moment it is made, so [connections] ends with a
 * connection of its own and waits until it has been taken: the listener takes them in the order they were made, and all that came
 * before the marker have been counted by then. No sleep, no time to guess.
 */
class AcceptCounter : AutoCloseable {
    private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val taken = LinkedBlockingQueue<Int>()
    private var counted = 0

    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val client = try {
                    listener.accept()
                } catch (_: IOException) {
                    break
                }
                taken += client.port
                client.close()
            }
        }
    }

    /** How many connections have come in all, but for this call's own: every one of them is counted before it answers. */
    fun connections(): Int {
        Socket(InetAddress.getLoopbackAddress(), port).use { marker ->
            while (true) {
                val next = checkNotNull(taken.poll(WAIT_SECONDS, TimeUnit.SECONDS)) { "The listener took no connection in time" }
                if (next == marker.localPort) break
                counted++
            }
        }
        return counted
    }

    override fun close() = listener.close()

    private companion object {
        const val BACKLOG = 50
        const val WAIT_SECONDS = 30L
    }
}
