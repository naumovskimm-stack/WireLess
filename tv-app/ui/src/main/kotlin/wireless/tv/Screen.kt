package wireless.tv

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import kotlinx.coroutines.delay
import wireless.control.PairingView
import wireless.usb.DeviceRow

/** Focus key of the pill at the top: pairing, or what can be done with the paired PC. */
private const val PILL = "pill"
private const val STALL_MS = 10_000L
private const val NOT_SHOWING = "Android hides ordinary keyboards, mice and hubs, so they cannot be shared. " +
    "Unplug other devices and plug them in again."

private val CARD_SHAPE = RoundedCornerShape(21.dp)
private val BUTTON_SHAPE = RoundedCornerShape(50)
private val PANEL = Color(0xFF141619)
private val RAISED = Color(0xFF282B30)
private val SHEET = Color(0xF7202226)
private val EDGE = Color(0x1FFFFFFF)
private val PILL_FILL = Color(0xFF17191D)

/** The whole screen. `changed` asks the owner to read the status again, `opened` counts the times the app was opened. */
@Composable
fun WireLessScreen(status: Status?, sharing: Sharing, opened: Int = 0, changed: () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        val backdrop = remember { Backdrop() }
        Box(
            Modifier.fillMaxSize().onSizeChanged { backdrop.size = it }.drawBehind {
                drawImage(backdrop.screen, dstSize = backdrop.size)
            },
        ) {
            if (status == null) return@Box
            val act = { action: Sharing.() -> Unit ->
                sharing.action()
                changed()
            }
            var options by remember { mutableStateOf(false) }
            var forgetting by remember { mutableStateOf(false) }
            var keptIt by remember { mutableStateOf(false) }
            // The log, read when it is opened.
            var events by remember { mutableStateOf<List<String>?>(null) }
            var readEvents by remember { mutableStateOf(false) }
            // Where the focus was, so that it survives pairing, a sheet and device changes.
            val focus = remember { Focus() }
            val pairing = status.pairing
            val paired = status.pcName != null
            BackHandler(enabled = pairing != PairingView.Closed) { act { closePairing() } }
            BackHandler(enabled = options && pairing == PairingView.Closed) {
                if (forgetting) {
                    forgetting = false
                    keptIt = true
                } else {
                    options = false
                }
            }
            // A pairing code must never wait behind the log.
            val mayRead = pairing == PairingView.Closed || pairing == PairingView.Waiting
            if (!mayRead) events = null
            // Last, so that Back closes the log first.
            BackHandler(enabled = events != null) { events = null }
            val openEvents = {
                readEvents = true
                events = sharing.recentEvents()
            }
            when {
                events != null && mayRead -> Events(events.orEmpty())
                pairing != PairingView.Closed -> Pairing(pairing, status, act, openEvents)
                options && forgetting && paired -> Question(
                    title = "Forget ${status.pcName}?",
                    text = "It can no longer use devices until you pair it again.",
                    safe = "Keep it",
                    risky = "Forget",
                    onSafe = {
                        forgetting = false
                        keptIt = true
                    },
                    onRisky = {
                        forgetting = false
                        options = false
                        act { forgetPc() }
                    },
                )
                options && paired -> Options(
                    status,
                    onForgetButton = keptIt,
                    onEventsButton = readEvents,
                    onEvents = openEvents,
                    onPair = {
                        options = false
                        act { openPairing() }
                    },
                    onForget = {
                        readEvents = false
                        forgetting = true
                    },
                )
                else -> Devices(status, focus, opened, backdrop, act) {
                    if (paired) {
                        keptIt = false
                        readEvents = false
                        options = true
                    } else {
                        act { openPairing() }
                    }
                }
            }
        }
    }
}

private class Focus {
    var key: String? = null
    var rows: List<DeviceRow> = emptyList()
    val requesters = HashMap<String, FocusRequester>()

    /** The card that Down from the pill goes back to. */
    var card: String? = null

    /** The opening of the app that the focus belongs to. */
    var opened = 0

    /** No device was there to highlight yet, so the first one to show up gets the focus. */
    var waiting = false

    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
}

/** By the maker's name: a renamed device shows it again until it is approved. */
private fun model(row: DeviceRow) = row.maker to row.detail.substringBefore(" ·")

private fun rowKey(row: DeviceRow) = "row:${row.id}"

@Composable
private fun Devices(
    status: Status,
    focus: Focus,
    opened: Int,
    backdrop: Backdrop,
    act: (Sharing.() -> Unit) -> Unit,
    onPill: () -> Unit,
) {
    val rows = status.rows
    val list = rememberLazyListState()
    val keys = rows.map(::rowKey) + PILL
    // What the focus is on, for the hints at the bottom.
    var focusedKey by remember { mutableStateOf<String?>(null) }
    fun tracked(modifier: Modifier, key: String) = modifier.focusRequester(focus.requester(key)).onFocusChanged {
        if (it.isFocused) {
            focus.key = key
            focusedKey = key
            if (key != PILL) focus.card = key
        }
    }

    // Devices that have been on their way for too long.
    val stalled = remember { mutableStateMapOf<String, Boolean>() }
    rows.forEach { row ->
        if (row.code == "enabled" && status.pcConnected) {
            key(row.id) {
                LaunchedEffect(Unit) {
                    delay(STALL_MS)
                    stalled[row.id] = true
                }
            }
        } else {
            stalled.remove(row.id)
        }
    }

    // Keeps a visible focus: on each opening, and when the focused thing goes away or changes ID.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(keys, opened) {
        if (focus.opened != opened || (focus.waiting && rows.isNotEmpty())) {
            focus.opened = opened
            focus.key = null
            focus.card = null
            focus.waiting = false
        }
        val had = focus.key
        if (had == null) focus.waiting = status.pcName != null && rows.isEmpty()
        val before = focus.rows
        focus.rows = rows
        if (shown && had in keys) return@LaunchedEffect
        val next = when {
            had in keys -> had!!
            had?.startsWith("row:") == true -> {
                val index = before.indexOfFirst { rowKey(it) == had }
                val old = before.getOrNull(index)
                val same = rows.firstOrNull { old != null && model(it) == model(old) }
                (same ?: rows.getOrNull(index.coerceIn(0, maxOf(rows.lastIndex, 0))))?.let(::rowKey) ?: PILL
            }
            had == null && status.pcName != null && rows.isNotEmpty() -> rowKey(rows.first())
            else -> PILL
        }
        shown = true
        val index = rows.indexOfFirst { rowKey(it) == next }
        if (index >= 0 && list.layoutInfo.visibleItemsInfo.none { it.index == index }) list.scrollToItem(index)
        // The target may only exist after the next layout.
        repeat(3) {
            withFrameNanos {}
            if (runCatching { focus.requester(next).requestFocus() }.isSuccess) return@LaunchedEffect
        }
    }

    // Positions are those of the design picture, in the 960 x 540 dp of a TV.
    Box(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 48.dp, top = 42.dp)) {
            Box(Modifier.padding(top = 7.5.dp)) { Tile("other", 42.dp, 26.dp, logo = true) }
            Column(Modifier.padding(start = 22.dp)) {
                Text(
                    buildAnnotatedString {
                        append("Wire")
                        withStyle(SpanStyle(color = LIME)) { append("Less") }
                    },
                    color = WHITE,
                    style = style(31f, FontWeight.SemiBold, 38f),
                )
                Text("Plugged into this TV", color = SOFT, style = style(15f, line = 20f))
            }
        }
        val pill = when {
            status.pcName == null -> "Pair a PC"
            status.pcConnected -> "Connected to ${status.pcName}"
            else -> "${status.pcName} is not connected"
        }
        Pill(
            pill,
            dot = if (status.pcName == null) null else if (status.pcConnected) LIME else Color(0xFF6E727A),
            tracked(Modifier.align(Alignment.TopEnd).padding(end = 48.dp, top = 52.dp), PILL)
                .focusProperties { down = focus.card?.takeIf { it in keys }?.let(focus::requester) ?: FocusRequester.Default },
            onPill,
        )

        status.problem?.let {
            Box(
                Modifier.padding(start = 48.dp, top = 108.dp).fillMaxWidth().padding(end = 48.dp)
                    .background(Color(0xFF3A1D21), BUTTON_SHAPE).border(1.dp, EDGE, BUTTON_SHAPE)
                    .padding(horizontal = 16.dp, vertical = 6.dp),
            ) {
                Text(it, color = WHITE, style = style(13.5f, FontWeight.SemiBold, 17f), maxLines = 2)
            }
        }

        if (rows.isEmpty()) {
            Column(
                Modifier.padding(start = 48.dp, top = 160.dp, end = 48.dp).fillMaxWidth().height(255.dp)
                    .background(PANEL, CARD_SHAPE).border(1.dp, EDGE, CARD_SHAPE).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Tile("other", 54.dp, 36.dp)
                Spacer(Modifier.height(16.dp))
                Words("No devices. Plug a controller or other USB device into the TV.", 20f, FontWeight.Bold)
                Spacer(Modifier.height(10.dp))
                Words("Device not showing up? $NOT_SHOWING", 13.5f, color = SOFT)
            }
        } else {
            WithRoomForTheNext {
                LazyRow(
                    Modifier.padding(top = 144.dp).fillMaxWidth().testTag("devices"),
                    state = list,
                    // Room for the focused card to grow without being cut.
                    contentPadding = PaddingValues(horizontal = 48.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(22.dp),
                ) {
                    itemsIndexed(rows, key = { _, row -> row.id }) { _, row ->
                        DeviceCard(
                            row,
                            line(row, status.pcName, status.pcConnected, stalled[row.id] == true),
                            backdrop,
                            tracked(Modifier, rowKey(row)).focusProperties { up = focus.requester(PILL) },
                        ) {
                            if (row.switchable) act { setEnabled(row.id, !row.on) }
                        }
                    }
                }
            }
        }

        val ok = when {
            focusedKey == PILL -> if (status.pcName == null) "Pair a PC" else "PC options"
            rows.any { rowKey(it) == focusedKey && it.switchable } -> "Toggle sharing"
            else -> null
        }
        Hints(ok, "Exit", Modifier.align(Alignment.TopStart).padding(start = 48.dp, top = 476.dp))
    }
}

/** Scrolls so that the focused card is whole and part of its neighbour shows. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WithRoomForTheNext(content: @Composable () -> Unit) {
    val room = with(LocalDensity.current) { 47.dp.toPx() }
    val spec = remember(room) {
        object : BringIntoViewSpec {
            override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float) = when {
                offset < room -> offset - room
                offset + size + room > containerSize -> offset + size + room - containerSize
                else -> 0f
            }
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides spec, content = content)
}

/** A focusable piece of glass with a white ring when focused. */
@Composable
private fun Focusable(
    modifier: Modifier,
    shape: RoundedCornerShape,
    color: Color,
    focused: Color,
    grow: Float,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) = Surface(
    onClick = onClick,
    modifier = modifier,
    shape = ClickableSurfaceDefaults.shape(shape),
    colors = ClickableSurfaceDefaults.colors(
        containerColor = color,
        contentColor = WHITE,
        focusedContainerColor = focused,
        focusedContentColor = WHITE,
        pressedContainerColor = focused,
        pressedContentColor = WHITE,
    ),
    border = ClickableSurfaceDefaults.border(
        border = Border(BorderStroke(1.dp, EDGE), shape = shape),
        focusedBorder = Border(BorderStroke(2.5.dp, LIME), shape = shape),
    ),
    scale = ClickableSurfaceDefaults.scale(focusedScale = grow),
) { content() }

@Composable
private fun Pill(label: String, dot: Color?, modifier: Modifier, onClick: () -> Unit) =
    Focusable(modifier, RoundedCornerShape(50), PILL_FILL, RAISED, 1.05f, onClick) {
        Row(Modifier.height(37.5.dp).padding(horizontal = 17.dp), verticalAlignment = Alignment.CenterVertically) {
            dot?.let {
                Box(Modifier.size(9.dp).background(it, CircleShape))
                Spacer(Modifier.width(9.dp))
            }
            Text(
                label,
                style = style(15f, FontWeight.Bold),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 420.dp),
            )
        }
    }

@Composable
private fun DeviceCard(row: DeviceRow, line: Line, backdrop: Backdrop, modifier: Modifier, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Focusable(
        modifier.size(199.5.dp, 255.dp).onFocusChanged { focused = it.isFocused }.testTag("row:${row.id}").semantics {
            role = Role.Switch
            toggleableState = if (row.on) ToggleableState.On else ToggleableState.Off
        },
        CARD_SHAPE,
        Color.Transparent,
        Color.Transparent,
        1.047f,
        onClick,
    ) {
        Box(
            Modifier.fillMaxSize().drawWithCache {
                // The brushes are made once per size and device, not on every frame.
                val face = Brush.verticalGradient(listOf(Color(0xFF262A2F), Color(0xFF191C1F)))
                // One wide pool of light low in the card, in the device's own colour.
                val pool = Offset(size.width * .3f, size.height * .86f)
                val light = glow(light(row.kind).copy(alpha = if (row.on) .34f else .2f), pool, size.height * .56f)
                val sheen = Brush.verticalGradient(0f to Color(0x14FFFFFF), .5f to Color.Transparent)
                onDrawBehind {
                    drawRect(face)
                    scale(1.5f, 1f, pool) {
                        drawRect(light, topLeft = Offset(pool.x - size.width, 0f), size = Size(size.width * 2f, size.height))
                    }
                    if (focused) drawRect(sheen)
                }
            },
        ) {
            Box(Modifier.offset(21.75.dp, 21.75.dp)) { Tile(row.kind, 54.dp, 36.dp) }
            // Usually 37 dp below the tile; higher when a long name and reason need the room.
            Column(
                Modifier.offset(y = 76.dp).fillMaxWidth().height(114.dp).padding(horizontal = 21.75.dp)
                    .layout { measurable, constraints ->
                        val words = measurable.measure(constraints.copy(minHeight = 0))
                        layout(words.width, constraints.maxHeight) {
                            words.place(0, minOf(37.dp.roundToPx(), constraints.maxHeight - words.height).coerceAtLeast(0))
                        }
                    },
            ) {
                Text(
                    row.title,
                    style = style(20f, FontWeight.Bold, 24f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    line.text,
                    color = if (line.bad) Color(0xFFFFC4C2) else SOFT,
                    style = style(13.5f, if (line.bad) FontWeight.SemiBold else FontWeight.Normal, 18f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Toggle(row.on, row.switchable, Modifier.offset(21.75.dp, 193.dp))
        }
    }
}

@Composable
private fun Toggle(on: Boolean, enabled: Boolean, modifier: Modifier) {
    // The knob's two edges, in dp. The one in front moves first, so it stretches and then lands round.
    val left by animateFloatAsState(if (on) 35.25f else 3.75f, tween(if (on) 240 else 120, easing = LinearOutSlowInEasing))
    val right by animateFloatAsState(if (on) 68.25f else 36.75f, tween(if (on) 120 else 240, easing = LinearOutSlowInEasing))
    val track by animateColorAsState(if (on) LIME else Color(0xFF41454D), tween(200))
    val knob by animateColorAsState(if (on) Color(0xFF1B1D21) else WHITE, tween(200))
    Box(
        // The animated values are read only while drawing, so a frame redraws and nothing recomposes.
        modifier.alpha(if (enabled) 1f else .4f).size(72.dp, 40.5.dp).drawBehind {
            drawRoundRect(track, cornerRadius = CornerRadius(size.height / 2))
            val height = 33.dp.toPx()
            drawRoundRect(
                knob,
                topLeft = Offset(left.dp.toPx(), 3.75.dp.toPx()),
                size = Size((right - left).dp.toPx(), height),
                cornerRadius = CornerRadius(height / 2),
            )
        },
    )
}

/** What the OK and Back keys of the remote do now. */
@Composable
private fun Hints(ok: String?, back: String, modifier: Modifier) =
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(21.dp)) {
        ok?.let { Hint("OK", it) }
        Hint("Back", back)
    }

@Composable
private fun Hint(key: String, label: String) = Row(verticalAlignment = Alignment.CenterVertically) {
    Box(
        Modifier.height(22.dp).background(RAISED, CircleShape).padding(horizontal = 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(key, color = WHITE, style = style(13.5f, FontWeight.Bold))
    }
    Spacer(Modifier.width(8.dp))
    Text(label, color = SOFT, style = style(13.5f))
}

@Composable
private fun Words(
    text: String,
    size: Float = 15f,
    weight: FontWeight = FontWeight.Normal,
    color: Color = WHITE,
) = Text(text, color = color, style = style(size, weight), textAlign = TextAlign.Center)

/** A centred card for the PC, pairing and questions. */
@Composable
private fun Sheet(
    title: String,
    back: String,
    motion: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) = Box(Modifier.fillMaxSize()) {
    Column(
        Modifier.align(Alignment.Center).width(560.dp).then(motion).background(SHEET, CARD_SHAPE)
            .border(1.dp, EDGE, CARD_SHAPE).padding(horizontal = 28.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Words(title, 26f)
        content()
    }
    Hints("Choose", back, Modifier.align(Alignment.BottomStart).padding(start = 48.dp, bottom = 20.dp))
}

@Composable
private fun Action(label: String, modifier: Modifier, detail: String? = null, onClick: () -> Unit) =
    Focusable(modifier.fillMaxWidth(), BUTTON_SHAPE, PANEL, RAISED, 1.02f, onClick) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 8.dp)) {
            Text(label, style = style(15f, FontWeight.Bold))
            detail?.let { Text(it, color = SOFT, style = style(12.5f)) }
        }
    }

@Composable
private fun Options(
    status: Status,
    onForgetButton: Boolean,
    onEventsButton: Boolean,
    onPair: () -> Unit,
    onForget: () -> Unit,
    onEvents: () -> Unit,
) {
    val first = remember { FocusRequester() }
    val forget = remember { FocusRequester() }
    val events = remember { FocusRequester() }
    // Grows out of the pill at the top right, but not on the way back from the log or a question.
    val grown = remember { Animatable(if (onForgetButton || onEventsButton) 1f else 0f) }
    LaunchedEffect(Unit) { grown.animateTo(1f, tween(180, easing = LinearOutSlowInEasing)) }
    val growing = Modifier.graphicsLayer {
        alpha = grown.value
        scaleX = .92f + .08f * grown.value
        scaleY = scaleX
        transformOrigin = TransformOrigin(1f, 0f)
    }
    LaunchedEffect(Unit) {
        runCatching { (if (onEventsButton) events else if (onForgetButton) forget else first).requestFocus() }
    }
    Sheet(status.pcName.orEmpty(), "Close", growing) {
        Words(
            if (status.pcConnected) "● Connected" else "○ Not connected",
            color = if (status.pcConnected) LIME else SOFT,
        )
        Words("This TV's address: ${status.tvAddress}", color = SOFT)
        status.problem?.let { Words(it, color = Color(0xFFFFC9C4)) }
        Action("Pair a different PC", Modifier.focusRequester(first), onClick = onPair)
        Action("Forget this PC", Modifier.focusRequester(forget), onClick = onForget)
        Words("Device not showing up? $NOT_SHOWING", 12.5f, color = SOFT)
        Action("Recent events", Modifier.focusRequester(events), onClick = onEvents)
    }
}

/** The log, one line at a time with the remote. Read only. */
@Composable
private fun Events(lines: List<String>) = Box(Modifier.fillMaxSize()) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Column(
        Modifier.padding(start = 48.dp, end = 48.dp, top = 27.dp).fillMaxWidth().height(440.dp)
            .background(SHEET, CARD_SHAPE).border(1.dp, EDGE, CARD_SHAPE)
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Text("Recent events", color = WHITE, style = style(26f))
        Text("Newest first", color = SOFT, style = style(13.5f))
        Spacer(Modifier.height(8.dp))
        LazyColumn(Modifier.fillMaxSize().testTag("events")) {
            itemsIndexed(lines.ifEmpty { listOf("Nothing has happened yet.") }) { index, line ->
                var focused by remember { mutableStateOf(false) }
                Text(
                    line,
                    color = WHITE,
                    style = style(13.5f, line = 18f),
                    modifier = (if (index == 0) Modifier.focusRequester(first) else Modifier)
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused }
                        .background(if (focused) RAISED else Color.Transparent, BUTTON_SHAPE)
                        .focusable()
                        .padding(horizontal = 10.dp, vertical = 3.dp),
                )
            }
        }
    }
    Hints(null, "Close", Modifier.align(Alignment.BottomStart).padding(start = 48.dp, bottom = 20.dp))
}

@Composable
private fun Code(code: String) = Words(code.chunked(3).joinToString(" "), 56f, color = LIME)

@Composable
private fun Pairing(pairing: PairingView, status: Status, act: (Sharing.() -> Unit) -> Unit, onEvents: () -> Unit) {
    val first = remember { FocusRequester() }
    // Move the focus to the safe choice whenever the step changes; a new question starts on Deny.
    LaunchedEffect(pairing.javaClass, (pairing as? PairingView.Confirm)?.code) {
        runCatching { first.requestFocus() }
    }
    val safe = Modifier.focusRequester(first)
    Sheet("Pair a PC", "Cancel") {
        when (pairing) {
            PairingView.Closed -> {}
            PairingView.Waiting -> {
                Words("On your PC, open WireLess and choose \"Pair a TV\". Pairing stays open for 2 minutes.")
                Words("If the PC does not find this TV, type this address there: ${status.tvAddress}", color = SOFT)
                Words("USB data travels over your network without encryption.", color = SOFT)
                Action("Cancel", safe) { act { closePairing() } }
                // Also reachable before any PC is paired, when the log is needed most.
                Action("Recent events", Modifier, onClick = onEvents)
            }
            is PairingView.Code -> {
                Words("Type this code on ${pairing.pcName}:")
                Code(pairing.code)
                Action("Cancel", safe) { act { closePairing() } }
            }
            is PairingView.Confirm -> {
                Words("Did ${pairing.pcName} accept this code?")
                Code(pairing.code)
                pairing.replaces?.let {
                    Words("Allowing it replaces the paired PC \"$it\".", color = Color(0xFFFFD98A))
                }
                Action("Deny", safe) { act { deny(pairing.code) } }
                Action("Allow", Modifier, "Only if you typed this code on that PC yourself") { act { allow(pairing.code) } }
            }
        }
        status.problem?.let { Words(it, color = Color(0xFFFFC9C4)) }
    }
}

@Composable
private fun Question(title: String, text: String, safe: String, risky: String, onSafe: () -> Unit, onRisky: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Sheet(title, safe) {
        Words(text, color = SOFT)
        Action(safe, Modifier.focusRequester(first), onClick = onSafe)
        Action(risky, Modifier, onClick = onRisky)
    }
}
