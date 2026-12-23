package wireless.tv

import org.junit.Test
import kotlin.test.assertEquals

class ControlEventsTest {
    private val queue = ArrayDeque<Runnable>()
    private var refreshes = 0
    private var drops = 0
    private val events = ControlEvents({ queue.add(it) }, { refreshes++ }, { drops++ })

    @Test
    fun `one event gives exactly one refresh and posts nothing further`() {
        events.changed()
        var ran = 0
        while (queue.isNotEmpty() && ran < 10) {
            queue.removeFirst().run()
            ran++
        }
        assertEquals(1, ran)
        assertEquals(1, refreshes)
        assertEquals(0, drops)
    }

    @Test
    fun `dropping sessions is passed on`() {
        events.dropSessions()
        assertEquals(1, drops)
    }
}
