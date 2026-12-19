package com.rcc.canlink

import android.content.Context
import java.io.File

/**
 * Giving the CAN adapter a new program over its own serial line. The tools themselves live in `src/adapterTools`,
 * which only the owner's own build has: they are not published. Without them CAN Link reads the adapter as it is and
 * offers no update (the Adapter page shows its state only).
 */
interface AdapterTools {
    /** What the tools need of the service that holds the adapter's line. */
    interface Host {
        val context: Context
        /** The adapter's line is open, and it is the real one (not a recording played back). */
        fun lineOpen(): Boolean
        fun writeLine(b: ByteArray): Boolean
        /** A program was given (or the try ended): the adapter has restarted, so its added program is asked afresh. */
        fun updateEnded()
    }

    /** A program is being given: nothing else goes to the adapter, and the line's bytes go to [bytes]. */
    val busy: Boolean
    val progress: String?
    val said: String
    fun programFile(): File
    fun bytes(b: ByteArray, n: Int)
    /** A "knock" (write = false: the adapter is greeted, nothing is written) or the writing of [programFile]. */
    fun start(write: Boolean, resumeAt: Int = -1): String
    /** At the start of reading: an update that was broken off is carried on. */
    fun carryOn()
    /** Why this program cannot be written, or null. */
    fun checkProgram(image: ByteArray): String?
    fun describeProgram(image: ByteArray): String

    companion object {
        private const val IMPL = "com.rcc.canlink.AdapterToolsImpl"
        val available: Boolean by lazy { try { Class.forName(IMPL); true } catch (_: Throwable) { false } }
        fun find(host: Host): AdapterTools? = try {
            Class.forName(IMPL).getConstructor(Host::class.java).newInstance(host) as AdapterTools
        } catch (_: Throwable) { null }
    }
}
