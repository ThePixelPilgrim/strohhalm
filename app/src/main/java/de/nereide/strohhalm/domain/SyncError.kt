package de.nereide.strohhalm.domain

import org.eclipse.jgit.errors.NoRemoteRepositoryException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a sync could not complete. Stored on the repository row and rendered by
 * the UI, which maps each code to a string resource — the domain layer stays
 * free of Android resource ids.
 */
enum class SyncErrorCode {
    NO_NETWORK,
    LOW_STORAGE,
    PERMISSION_LOST,
    /**
     * The backup folder cannot be reached although access is granted: a card
     * that was removed, a folder that was deleted. Kept apart from
     * [PERMISSION_LOST] because the remedies differ, and telling the user to
     * grant a permission they already hold sends them looking for a switch
     * that is already on.
     */
    STORAGE_UNREACHABLE,
    AUTH_FAILED,
    HOST_KEY_MISMATCH,
    HOST_UNREACHABLE,
    REMOTE_ERROR,
    LOCAL_CORRUPT,
    /** The process died mid-sync; the row was left claiming to be running. */
    INTERRUPTED,
    /** The user stopped it. Not a fault, and never worth an alarming message. */
    CANCELLED,
    UNKNOWN,
}

/**
 * [detail] is the library's own message, shown under the friendly text.
 *
 * [diagnostic] is the exception class chain — e.g.
 * `TransportException <- SshException <- SocketTimeoutException`. It exists
 * because the app is being debugged from the device without adb, where the UI is
 * the only channel back. A message alone frequently cannot distinguish an SSH
 * negotiation failure from a plain network timeout; the type chain can.
 */
data class SyncError(
    val code: SyncErrorCode,
    val detail: String? = null,
    val diagnostic: String? = null,
)

/**
 * Raised by the server key database when a host presents a key other than the
 * pinned one. Distinct from every other failure because it may indicate an
 * interception rather than an outage.
 */
class HostKeyMismatchException(
    val stored: String,
    val presented: String,
) : Exception("host key mismatch: expected $stored, got $presented")

/**
 * The SSH key exchange succeeded — so the host has identified itself — but the
 * probe failed afterwards: the server refused the repository and explained
 * itself on stderr, or authentication failed and [serverMessage] is blank.
 * Either way the fingerprint is carried out, because pinning it is what lets a
 * repository be added now and made to sync later.
 */
class ProbeRejectedException(
    val fingerprint: String,
    val serverMessage: String,
    cause: Throwable,
) : Exception(
    if (serverMessage.isBlank()) cause.message ?: "the connection failed"
    else "the server said: $serverMessage",
    cause,
)

/**
 * Translates library exceptions into [SyncError]. This is the single boundary
 * where JGit and MINA SSHD exception types are allowed to be inspected; nothing
 * above the domain layer ever sees a `TransportException`.
 */
object SyncErrors {

    /**
     * A failure for which the server's own stderr explanation is available.
     *
     * The words are classified first — "Permission denied" from a forge's serv
     * command is still an auth failure, and downgrading it to REMOTE_ERROR
     * would hide the copy-public-key fix the UI offers for AUTH_FAILED. Only
     * an unrecognisable message falls back to REMOTE_ERROR. Either way the
     * server's words become the detail, because they name the thing the user
     * can act on — which the transport exception, a bare end-of-stream by the
     * time the failure is observed, never does.
     */
    fun fromServerMessage(serverMessage: String, cause: Throwable): SyncError {
        val code = classifyMessage(serverMessage)?.code ?: SyncErrorCode.REMOTE_ERROR
        return SyncError(code, "the server said: $serverMessage", describeChain(cause))
    }

    fun fromException(t: Throwable): SyncError {
        val diagnostic = describeChain(t)
        for (cause in causeChain(t)) {
            classify(cause)?.let { return it.copy(diagnostic = diagnostic) }
        }
        return SyncError(SyncErrorCode.UNKNOWN, t.message, diagnostic)
    }

    /**
     * The full cause chain — class, message, and the root cause's stack frames.
     *
     * The class names alone proved insufficient: a chain ending in
     * `NoClassDefFoundError <- ExceptionInInitializerError <- IllegalArgumentException`
     * says a static initialiser threw, but not *which class* failed to load —
     * and that name lives in the `NoClassDefFoundError`'s message, which an
     * earlier version discarded.
     *
     * Verbose by design. The device is the only place this app can be observed,
     * so the copy button has to carry everything a logcat line would.
     */
    private fun describeChain(t: Throwable): String = buildString {
        causeChain(t).forEachIndexed { index, cause ->
            appendLine("${index + 1}. ${cause::class.java.name}")
            cause.message?.takeIf { it.isNotBlank() }?.let { appendLine("   $it") }
        }
        val root = causeChain(t).last()
        appendLine()
        appendLine("root cause stack:")
        root.stackTrace.take(MAX_FRAMES).forEach { frame -> appendLine("   at $frame") }
        if (root.stackTrace.size > MAX_FRAMES) {
            appendLine("   … ${root.stackTrace.size - MAX_FRAMES} more frames")
        }
    }.trim()

    /** Enough to identify the failing initialiser without producing a wall of text. */
    private const val MAX_FRAMES = 25

    private fun classify(t: Throwable): SyncError? = when {
        // A blank message is a fingerprint carrier, not a server verdict:
        // fall through to the cause chain rather than masking, say, an auth
        // failure as an empty REMOTE_ERROR.
        t is ProbeRejectedException && t.serverMessage.isNotBlank() ->
            SyncError(SyncErrorCode.REMOTE_ERROR, "the server said: ${t.serverMessage}")

        t is HostKeyMismatchException ->
            SyncError(
                SyncErrorCode.HOST_KEY_MISMATCH,
                "expected ${t.stored}, got ${t.presented}"
            )

        t is UnknownHostException ->
            SyncError(SyncErrorCode.HOST_UNREACHABLE, t.message)

        t is SocketTimeoutException ->
            SyncError(SyncErrorCode.HOST_UNREACHABLE, t.message)

        t is de.nereide.strohhalm.domain.git.SidebandException ->
            SyncError(SyncErrorCode.REMOTE_ERROR, "the server said: ${t.serverMessage}")

        t is NoRemoteRepositoryException ->
            SyncError(SyncErrorCode.REMOTE_ERROR, t.message)

        else -> classifyByMessage(t)
    }

    private fun classifyByMessage(t: Throwable): SyncError? =
        t.message?.let { classifyMessage(it) }

    private fun classifyMessage(message: String): SyncError? {
        val lower = message.lowercase()
        return when {
            "auth fail" in lower ||
                "permission denied" in lower ||
                // How MINA reports a rejected public key.
                "no more authentication" in lower ||
                "publickey" in lower ->
                SyncError(SyncErrorCode.AUTH_FAILED, message)

            "connection refused" in lower ||
                "unreachable" in lower ||
                "connection reset" in lower ->
                SyncError(SyncErrorCode.HOST_UNREACHABLE, message)

            "not found" in lower ||
                "does not appear to be a git repository" in lower ->
                SyncError(SyncErrorCode.REMOTE_ERROR, message)

            "corrupt" in lower || "invalid object" in lower ->
                SyncError(SyncErrorCode.LOCAL_CORRUPT, message)

            "checksum mismatch" in lower ->
                SyncError(SyncErrorCode.LOCAL_CORRUPT, message)

            "protocol version" in lower ->
                SyncError(SyncErrorCode.REMOTE_ERROR, message)

            else -> null
        }
    }

    private fun causeChain(t: Throwable): Sequence<Throwable> =
        generateSequence(t) { current -> current.cause.takeIf { it !== current } }
}
