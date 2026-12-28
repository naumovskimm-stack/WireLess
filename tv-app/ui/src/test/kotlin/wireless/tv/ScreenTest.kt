package wireless.tv

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import wireless.control.PairingView
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The TV screen on the PC, driven like a remote, at the size of a 1080p TV. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w960dp-h540dp-xhdpi")
class ScreenTest {
    private val compose = createAndroidComposeRule<ComponentActivity>()

    /** The empty test activity is registered here, so that no build ships it. */
    private val activity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<android.app.Application>()
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    name = ComponentActivity::class.java.name
                    packageName = app.packageName
                    // As in the app's manifest.
                    theme = android.R.style.Theme_DeviceDefault_NoActionBar
                },
            )
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(activity).around(compose)

    private lateinit var fake: FakeSharing
    private var status by mutableStateOf<Status?>(null)

    private var opened by mutableStateOf(0)

    private fun show(sharing: FakeSharing) {
        fake = sharing
        status = sharing.status()
        compose.setContent { WireLessScreen(status, fake, opened) { status = fake.status() } }
        compose.waitForIdle()
    }

    private fun change(edit: FakeSharing.() -> Unit) {
        compose.runOnUiThread {
            fake.edit()
            status = fake.status()
        }
        compose.waitForIdle()
    }

    private fun press(key: Key) {
        compose.onRoot().performKeyInput { pressKey(key) }
        compose.waitForIdle()
    }

    private fun back() {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
    }

    private fun focusedRow(id: String) {
        compose.onNodeWithTag("row:$id").assertIsFocused()
    }

    private fun focused(label: String) {
        compose.onNode(hasClickAction() and hasText(label, substring = true) and isFocused()).assertIsDisplayed()
    }

    private fun focusedLine(text: String) {
        compose.onNode(hasText(text, substring = true) and isFocused()).assertIsDisplayed()
    }

    private fun picture(name: String) {
        compose.waitForIdle()
        val folder = File("build/screens").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun row(
        id: String,
        title: String,
        code: String,
        on: Boolean = code in setOf("needs_permission", "enabled", "attached", "error", "away"),
        reason: String? = null,
        switchable: Boolean = code !in setOf("unsupported", "releasing"),
    ) = FakeSharing.row(id, title, code, on, reason, switchable)

    @Test
    fun picturesOfEveryStateAndStep() {
        show(FakeSharing(FakeSharing.picture, pcName = "Living room PC"))
        picture("picture")
        change { pcName = "Gaming PC"; rows = FakeSharing.typical }
        picture("devices")
        change { rows = FakeSharing.states }
        picture("states_start")
        repeat(4) { press(Key.DirectionRight) }
        picture("states_middle")
        repeat(3) { press(Key.DirectionRight) }
        picture("states_end")
        change { pcConnected = false; rows = listOf(row("a", "On its way", "enabled", true, null, true)) + FakeSharing.typical.drop(1) }
        picture("pc_not_connected")
        change { pcConnected = true; rows = FakeSharing.reasons }
        repeat(FakeSharing.reasons.size) { press(Key.DirectionLeft) }
        picture("reasons_1")
        repeat(4) { press(Key.DirectionRight) }
        picture("reasons_2")
        repeat(FakeSharing.reasons.size) { press(Key.DirectionRight) }
        picture("reasons_3")
        change { rows = emptyList() }
        picture("no_devices")
        change { pcName = null; pcConnected = false; rows = FakeSharing.typical.take(2) }
        picture("not_paired")
        change { problem = "Port 3240 is busy. Stop the other USB/IP app, then open WireLess again." }
        picture("problem")
        change {
            problem = null
            pcName = "A PC with a very long name that does not fit on one line"
            pcConnected = true
            rows = listOf(
                row("a", "A controller with a very long name that goes on and on and on", "attached", true, null, true),
                row("b", "Another controller with a very long name", "needs_permission"),
                row("c", "Second blue controller on the sofa table", "enabled"),
            )
        }
        picture("long_names")
        change { pcName = "Gaming PC"; pairing = PairingView.Waiting }
        picture("pair_waiting")
        change { pairing = PairingView.Code("123456", "Gaming PC") }
        picture("pair_code")
        change { pairing = PairingView.Confirm("123456", "Gaming PC", null) }
        picture("pair_confirm")
        change { pairing = PairingView.Confirm("654321", "New PC", "Gaming PC") }
        picture("pair_replace")
        change { pairing = PairingView.Closed; pcConnected = true; rows = FakeSharing.typical }
        press(Key.DirectionUp)
        picture("pill_focused")
        press(Key.DirectionCenter)
        picture("pc_options")
        press(Key.DirectionDown)
        focused("Forget this PC")
        press(Key.DirectionCenter)
        picture("forget_question")
    }

    /** At 2560 x 1440 and more, to be laid beside the design picture. */
    @Test
    @Config(qualifiers = "w960dp-h540dp-xxxhdpi")
    fun pictureToCompare() {
        show(FakeSharing(FakeSharing.picture, pcName = "Living room PC"))
        picture("compare")
    }

    @Test
    fun aLongNameAndReasonStayOnTheCard() {
        show(FakeSharing(listOf(row("a", "A controller with a very long name that goes on", "needs_permission"))))
        compose.onNodeWithText("Needs your OK", substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    /** The text area has room for a two-line name and two lines of status. */
    @Test
    fun everyStatusFitsInTwoLines() {
        show(FakeSharing(emptyList(), pcName = "Gaming PC"))
        val codes = listOf(
            "available", "needs_permission", "enabled", "attached", "unsupported",
            "releasing", "controller_off", "away", "anything_else",
        ).map { it to null }
        val reasons = listOf(
            "permission_denied", "claim_failed", "storage_mounted", "duplicate_key", "device_gone",
            "timeout", "driver_missing", "driver_error", "usb_stuck", "anything_else",
        ).map { "error" to it }
        for (connected in listOf(true, false)) {
            for ((code, reason) in codes + reasons) {
                val device = row("a", "A controller with a very long name that goes on", code, reason = reason)
                change { pcConnected = connected; rows = listOf(device) }
                val words = line(device, "Gaming PC", connected, stalled = false).text
                val layout = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(words, useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layout)
                assertFalse(layout.single().hasVisualOverflow, words)
            }
        }
    }

    @Test
    fun upReachesThePillAndDownReturnsToTheSameCard() {
        show(FakeSharing())
        press(Key.DirectionRight)
        press(Key.DirectionUp)
        focused("Connected to Gaming PC")
        compose.onNodeWithText("PC options", useUnmergedTree = true).assertIsDisplayed()
        press(Key.DirectionDown)
        focusedRow("b")
        compose.onNodeWithText("Toggle sharing", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun backClosesTheSheetFirst() {
        show(FakeSharing())
        press(Key.DirectionUp)
        press(Key.DirectionCenter)
        focused("Pair a different PC")
        back()
        focused("Connected to Gaming PC")
        assertEquals(emptyList(), fake.calls)
    }

    @Test
    fun okTogglesOnlyTheFocusedDevice() {
        show(FakeSharing())
        focusedRow("a")
        press(Key.DirectionRight)
        focusedRow("b")
        press(Key.DirectionCenter)
        assertEquals(listOf("set b true"), fake.calls)
        focusedRow("b")
        press(Key.DirectionCenter)
        assertEquals(listOf("set b true", "set b false"), fake.calls)
    }

    @Test
    fun okDoesNothingOnADeviceThatCannotBeSwitched() {
        show(FakeSharing(listOf(row("w", "Webcam", "unsupported", false, "audio or video streaming", false))))
        focusedRow("w")
        press(Key.DirectionCenter)
        assertEquals(emptyList(), fake.calls)
    }

    @Test
    fun focusFollowsADeviceThatChangesItsId() {
        show(FakeSharing())
        press(Key.DirectionRight)
        change { rows = listOf(rows[0], rows[2], row("new", "Racing wheel", "available", false, null, true)) }
        focusedRow("new")
    }

    @Test
    fun focusMovesToTheNeighbourWhenADeviceGoesAway() {
        show(FakeSharing())
        press(Key.DirectionRight)
        press(Key.DirectionRight)
        change { rows = rows.dropLast(1) }
        focusedRow("b")
        change { rows = emptyList() }
        focused("Connected to Gaming PC")
        change { rows = FakeSharing.typical }
        focused("Connected to Gaming PC")
    }

    @Test
    fun openingTheAppAgainSelectsTheFirstDevice() {
        show(FakeSharing(FakeSharing.typical, pcName = "Gaming PC"))
        press(Key.DirectionRight)
        focusedRow("b")
        compose.runOnUiThread { opened++ }
        compose.waitForIdle()
        focusedRow("a")
    }

    @Test
    fun aDeviceThatShowsUpJustAfterOpeningIsSelected() {
        show(FakeSharing(emptyList(), pcName = "Gaming PC"))
        focused("Connected to Gaming PC")
        change { rows = FakeSharing.typical }
        focusedRow("a")
    }

    @Test
    fun focusStaysPutWhenADeviceAppears() {
        show(FakeSharing())
        press(Key.DirectionRight)
        change { rows = listOf(row("n", "New pad", "available", false, null, true)) + rows }
        focusedRow("b")
    }

    @Test
    fun aLongListScrolls() {
        show(FakeSharing(FakeSharing.reasons))
        repeat(FakeSharing.reasons.size - 1) { press(Key.DirectionRight) }
        focusedRow("r9")
        compose.onNodeWithTag("row:r9").assertIsDisplayed()
    }

    @Test
    fun aDeviceStillOnItsWayAfterTenSecondsIsReady() {
        show(FakeSharing(listOf(row("a", "Pad", "enabled", true, null, true))))
        compose.onNodeWithText("Connecting to Gaming PC", useUnmergedTree = true).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(10_100)
        compose.onNodeWithText("Ready", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun backLeavesPairing() {
        show(FakeSharing(pcName = null, pcConnected = false))
        focused("Pair a PC")
        press(Key.DirectionCenter)
        focused("Cancel")
        back()
        assertEquals(listOf("openPairing", "closePairing"), fake.calls)
        focused("Pair a PC")
    }

    @Test
    fun denyHasTheFirstFocusAndAllowNeedsAMove() {
        show(FakeSharing(pairing = PairingView.Code("123456", "Gaming PC")))
        focused("Cancel")
        change { pairing = PairingView.Confirm("123456", "Gaming PC", null) }
        focused("Deny")
        press(Key.DirectionCenter)
        assertEquals(listOf("deny"), fake.calls)

        change { pairing = PairingView.Confirm("222222", "Gaming PC", null) }
        focused("Deny")
        press(Key.DirectionDown)
        focused("Allow")
        press(Key.DirectionCenter)
        assertEquals(listOf("deny", "allow"), fake.calls)
    }

    @Test
    fun forgettingAsksAndKeepsByDefault() {
        show(FakeSharing())
        press(Key.DirectionUp)
        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        focused("Forget this PC")
        press(Key.DirectionCenter)
        focused("Keep it")
        press(Key.DirectionCenter)
        assertEquals(emptyList(), fake.calls)
        focused("Forget this PC")

        press(Key.DirectionCenter)
        back()
        assertEquals(emptyList(), fake.calls)

        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        assertEquals(listOf("forget"), fake.calls)
        focused("Pair a PC")
    }

    @Test
    fun recentEventsOpenFromTheHelpCardScrollAndGoBack() {
        show(FakeSharing())
        press(Key.DirectionUp)
        press(Key.DirectionCenter)
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        focused("Recent events")
        press(Key.DirectionCenter)
        focusedLine("example event 40")
        repeat(30) { press(Key.DirectionDown) }
        focusedLine("example event 10")
        back()
        focused("Recent events")
        assertEquals(emptyList(), fake.calls)
    }

    /** The clock stands still except for the frames given here, far less than the sheet takes to grow. */
    @Test
    fun theOptionsSheetTakesKeysWhileItGrows() {
        show(FakeSharing())
        press(Key.DirectionUp)
        compose.mainClock.autoAdvance = false
        compose.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
        repeat(2) { compose.mainClock.advanceTimeByFrame() }
        focused("Pair a different PC")
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        repeat(4) { compose.mainClock.advanceTimeByFrame() }
        focused("Connected to Gaming PC")
        assertEquals(emptyList(), fake.calls)
    }

    @Test
    fun aSwitchPressedAgainMidwayEndsWhereItShould() {
        show(FakeSharing())
        press(Key.DirectionRight)
        compose.mainClock.autoAdvance = false
        repeat(2) {
            compose.onRoot().performKeyInput { pressKey(Key.DirectionCenter) }
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(listOf("set b true", "set b false"), fake.calls)
        focusedRow("b")
    }

    @Test
    fun aPairingCodeClosesTheEvents() {
        show(FakeSharing(pcName = null, pcConnected = false, pairing = PairingView.Waiting))
        press(Key.DirectionDown)
        focused("Recent events")
        press(Key.DirectionCenter)
        focusedLine("example event 40")
        back()
        focused("Cancel")
        press(Key.DirectionDown)
        press(Key.DirectionCenter)
        change { pairing = PairingView.Confirm("123456", "Gaming PC", null) }
        focused("Deny")
    }
}
