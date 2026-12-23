package wireless.tv

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.layout.Box
import wireless.control.PairingView

/**
 * The screen with example data, for looking at it on a TV: no service, USB or network.
 * The channel up and down keys (or Page up and down) step through the pictures.
 */
class PreviewActivity : ComponentActivity() {
    private var index = 0
    private var sharing by mutableStateOf(scene(0))
    private var status by mutableStateOf(sharing.status())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            Box(
                Modifier.onPreviewKeyEvent {
                    val step = when (it.key) {
                        Key.ChannelDown, Key.PageDown, Key.MediaFastForward -> 1
                        Key.ChannelUp, Key.PageUp, Key.MediaRewind -> -1
                        else -> return@onPreviewKeyEvent false
                    }
                    if (it.type == KeyEventType.KeyDown) {
                        index = (index + step).mod(SCENES)
                        sharing = scene(index)
                        status = sharing.status()
                    }
                    true
                },
            ) {
                WireLessScreen(status, sharing) { status = sharing.status() }
            }
        }
    }

    private fun scene(n: Int) = when (n) {
        1 -> FakeSharing(FakeSharing.states)
        2 -> FakeSharing(FakeSharing.reasons)
        3 -> FakeSharing(emptyList(), pcName = null, pcConnected = false)
        4 -> FakeSharing(pairing = PairingView.Waiting)
        5 -> FakeSharing(pairing = PairingView.Code("123456", "Gaming PC"))
        6 -> FakeSharing(pairing = PairingView.Confirm("123456", "Gaming PC", "Old PC"))
        7 -> FakeSharing(FakeSharing.picture, pcName = "Living room PC")
        else -> FakeSharing()
    }

    private companion object {
        const val SCENES = 8
    }
}
