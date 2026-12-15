package com.topjohnwu.magisk.core.tasks

/**
 * One recovery output operation. Keep this in memory, never in a saved route.
 * The caller owns the connection and must cancel I/O on invalidation.
 */
class RecoveryUsbSession(private val isGooglebook: Boolean) {

    // Allocate once per attachment. A device path and VID/PID can all be reused.
    class Attachment(val deviceName: String, val vendorId: Int, val productId: Int)

    /** Probe after Android grants permission. Count only supported bulk-only interfaces. */
    data class Target(
        val attachment: Attachment,
        val hasPermission: Boolean,
        val storageInterfaces: Int,
        val logicalUnits: Int,
        val writable: Boolean,
        val readable: Boolean,
        val blockSize: Int,
        val blockCount: Long,
    )

    /** Exact byte count and lowercase SHA-256 of the fully validated, staged output. */
    data class Image(val size: Long, val sha256: String)

    // Bind each dialog to a distinct choice, including reselection of the same drive.
    class Review internal constructor(val target: Target, val image: Image)

    enum class State {
        IDLE, UNSUPPORTED, INVALID_IMAGE, TOO_SMALL, TARGET_CHANGED, AWAITING_CONFIRMATION,
        WRITING, VERIFYING, VERIFIED, CANCELLED, INTERRUPTED, WRITE_FAILED, VERIFY_FAILED
    }

    @Volatile
    var state = State.IDLE
        private set
    private var current: Review? = null

    private fun Target.present(devices: List<Target>) =
        devices.singleOrNull { it.attachment.deviceName == attachment.deviceName } == this

    @Synchronized
    fun select(
        target: Target?,
        devices: List<Target>,
        type: PatchFileClassifier.Type,
        image: Image
    ): Review? {
        if (state == State.WRITING || state == State.VERIFYING) return null
        current = null
        state = when {
            target == null -> State.IDLE
            !isGooglebook || !target.hasPermission || target.attachment.deviceName.isBlank() ||
                target.storageInterfaces != 1 || target.logicalUnits != 1 ||
                !target.writable || !target.readable -> State.UNSUPPORTED
            !target.present(devices) -> State.TARGET_CHANGED
            // RecoveryGptProcessor locates the primary header at byte 512.
            target.blockSize != 512 || target.blockCount !in 1L..Long.MAX_VALUE / 512 -> State.UNSUPPORTED
            type != PatchFileClassifier.Type.RecoveryGpt || image.size < 68L * 512 ||
                image.size % 512 != 0L || !image.sha256.matches(Regex("[0-9a-f]{64}")) -> State.INVALID_IMAGE
            image.size > target.blockCount * 512 -> State.TOO_SMALL
            else -> {
                current = Review(target, image)
                State.AWAITING_CONFIRMATION
            }
        }
        return current
    }

    /** Recheck on attachment changes and before each transfer on the same open connection. */
    @Synchronized
    fun checkTarget(review: Review, devices: List<Target>): State {
        if (current !== review) return State.TARGET_CHANGED
        if (!review.target.present(devices)) {
            // A disconnected drive may already be partially overwritten.
            finish(if (state == State.AWAITING_CONFIRMATION) State.TARGET_CHANGED else State.INTERRUPTED)
        }
        return state
    }

    @Synchronized
    internal fun rejectImage(review: Review) {
        if (current === review && state == State.AWAITING_CONFIRMATION) finish(State.INVALID_IMAGE)
    }

    /** Only the explicit erase confirmation may call this. Permission alone is insufficient. */
    @Synchronized
    fun confirm(review: Review, devices: List<Target>, staged: Image): Boolean {
        if (checkTarget(review, devices) != State.AWAITING_CONFIRMATION) return false
        if (staged != review.image) {
            finish(State.INVALID_IMAGE)
            return false
        }
        state = State.WRITING
        return true
    }

    /** Pass null on sync failure. A successful write still needs independent readback. */
    @Synchronized
    fun onWriteComplete(review: Review, devices: List<Target>, flushed: Image?) {
        if (checkTarget(review, devices) != State.WRITING) return
        if (flushed == review.image) state = State.VERIFYING else finish(State.WRITE_FAILED)
    }

    @Synchronized
    fun onReadbackComplete(review: Review, devices: List<Target>, readback: Image?) {
        if (checkTarget(review, devices) != State.VERIFYING) return
        finish(if (readback == review.image) State.VERIFIED else State.VERIFY_FAILED)
    }

    @Synchronized
    fun cancel(review: Review) {
        if (current !== review) return
        finish(if (state == State.AWAITING_CONFIRMATION) State.CANCELLED else State.INTERRUPTED)
    }

    private fun finish(result: State) {
        current = null
        state = result
    }
}
