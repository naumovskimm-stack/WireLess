package wireless.tv

import wireless.control.ControlListener

/**
 * What the control channel tells the service. A class of its own, so that `refresh` can never mean
 * this object's own [changed], which would then post itself for ever.
 */
internal class ControlEvents(
    /** Runs a task later on the screen's thread. */
    private val post: (Runnable) -> Unit,
    private val refresh: () -> Unit,
    private val drop: () -> Unit,
) : ControlListener {
    override fun changed() = post(Runnable { refresh() })
    override fun dropSessions() = drop()
}
