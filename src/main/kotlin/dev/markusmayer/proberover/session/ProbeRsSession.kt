package dev.markusmayer.proberover.session

import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.util.messages.Topic
import com.intellij.xdebugger.XDebugSession
import dev.markusmayer.proberover.model.ProbeRsTarget
import dev.markusmayer.proberover.peripherals.MemoryAccess
import java.util.Base64
import java.util.concurrent.CompletableFuture

/** A debug session whose target memory the tool windows can read: probe-rs, or OpenOCD behind GDB. */
interface TargetSession : MemoryAccess {
    /** The firmware ELF being debugged, once known. */
    val programBinary: String?
    val isConnected: Boolean
}

/** One running probe-rs debug session, as seen from the IDE. */
class ProbeRsSession(
    val project: Project,
    val target: ProbeRsTarget,
    /** The Cargo run configuration being debugged, if known. */
    val configurationName: String?,
) : TargetSession {
    @Volatile var channel: LaunchChannel? = null
        internal set

    @Volatile var debugSession: XDebugSession? = null
        internal set

    /** The firmware ELF being debugged, once probe-rs has been asked to launch it. */
    @Volatile override var programBinary: String? = null
        internal set

    override val isConnected: Boolean get() = channel?.isConnected == true

    override fun read(address: Long, count: Int) = readMemory(address, count)
    override fun write(address: Long, data: ByteArray) = writeMemory(address, data)

    /** Reads target memory through probe-rs. Works while halted and, for most cores, while running. */
    fun readMemory(address: Long, count: Int): CompletableFuture<ByteArray> =
        request("readMemory") {
            addProperty("address", "0x" + address.toString(16))
            addProperty("count", count)
        }.thenApply { body -> body.get("data")?.asString?.let(Base64.getDecoder()::decode) ?: ByteArray(0) }

    fun writeMemory(address: Long, data: ByteArray): CompletableFuture<Unit> =
        request("writeMemory") {
            addProperty("address", "0x" + address.toString(16))
            addProperty("data", Base64.getEncoder().encodeToString(data))
        }.thenApply { }

    /** Sends a line of text to the target's RTT down channel. probe-rs appends the newline. */
    fun rttWrite(channel: Int, text: String): CompletableFuture<Unit> =
        request("rtt-write") {
            addProperty("channel", channel)
            addProperty("data", text)
        }.thenApply { }

    /** probe-rs's scopes of the stack frame RustRover shows (`{"scopes": […]}`). Fails while the target runs. */
    fun scopes(): CompletableFuture<com.google.gson.JsonObject> = request("scopes") {}

    /** The children of a scope or variable (`{"variables": […]}`), by DAP `variablesReference`. */
    fun variables(reference: Int): CompletableFuture<com.google.gson.JsonObject> =
        request("variables") { addProperty("reference", reference) }

    private fun request(op: String, fill: com.google.gson.JsonObject.() -> Unit) =
        channel?.request(op, fill) ?: CompletableFuture.failedFuture(ProbeRsCommandException("The probe-rs session isn't connected yet"))
}

/** Notifications about debug sessions on a target in a project. Delivered on the EDT. */
interface ProbeRsSessionListener {
    fun sessionStarted(session: TargetSession) {}
    fun sessionEnded(session: TargetSession) {}
    /** The target stopped at a breakpoint, after a step, or because the user paused it. */
    fun targetHalted(session: TargetSession) {}
    fun targetResumed(session: TargetSession) {}

    companion object {
        @Topic.ProjectLevel
        val TOPIC = Topic(ProbeRsSessionListener::class.java, Topic.BroadcastDirection.NONE)
    }
}

/** The project's sessions on a target. Usually zero or one. */
@Service(Service.Level.PROJECT)
class ProbeRsSessions(private val project: Project) {
    private val sessions = mutableListOf<TargetSession>()

    /** The most recently started session that is still connected, whatever its backend. */
    val current: TargetSession? get() = synchronized(sessions) { sessions.lastOrNull { it.isConnected } }

    /** The most recently started probe-rs session that is still connected. */
    val active: ProbeRsSession? get() = synchronized(sessions) { sessions.filterIsInstance<ProbeRsSession>().lastOrNull { it.isConnected } }

    internal fun started(session: TargetSession) {
        synchronized(sessions) { sessions += session }
        publisher().sessionStarted(session)
    }

    internal fun ended(session: TargetSession) {
        synchronized(sessions) { sessions -= session }
        publisher().sessionEnded(session)
    }

    internal fun publisher(): ProbeRsSessionListener = project.messageBus.syncPublisher(ProbeRsSessionListener.TOPIC)

    companion object {
        fun get(project: Project): ProbeRsSessions = project.service()
    }
}
