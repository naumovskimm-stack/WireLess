package wireless.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** The paired PC and one switch per device, or the pairing screen. */
class MainActivity : ComponentActivity() {
    private var status by mutableStateOf<Status?>(null)
    private var opened by mutableStateOf(0)
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ShareService.start(this)
        setContent {
            val running = ShareService.running
            WireLessScreen(status, running ?: return@setContent, opened, ::refresh)
        }
    }

    override fun onStart() {
        super.onStart()
        opened++
        ShareService.onChange = ::refresh
        waitForService()
    }

    override fun onStop() {
        ShareService.onChange = null
        main.removeCallbacksAndMessages(null)
        super.onStop()
    }

    private fun waitForService() {
        if (ShareService.running == null) main.postDelayed(::waitForService, 100) else refresh()
    }

    private fun refresh() {
        status = ShareService.running?.status()
    }
}
