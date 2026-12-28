package wireless.tv

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/* Colours, font, background and icons of the one dark look (docs/restyle-look.md). */

@OptIn(ExperimentalTextApi::class)
private fun inter(weight: FontWeight) =
    Font(R.font.inter, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))

private val INTER = FontFamily(inter(FontWeight.Normal), inter(FontWeight.SemiBold), inter(FontWeight.Bold))

internal val WHITE = Color.White
internal val SOFT = Color(0xFFA9ABB0)
internal val LIME = Color(0xFFB7E28F)
internal val ON_LIME = Color(0xFF15200D)

/** A light that fades smoothly to nothing, with no visible edge. */
internal fun glow(color: Color, center: Offset, radius: Float) = Brush.radialGradient(
    0f to color,
    .25f to color.copy(alpha = color.alpha * .78f),
    .5f to color.copy(alpha = color.alpha * .42f),
    .75f to color.copy(alpha = color.alpha * .13f),
    1f to color.copy(alpha = 0f),
    center = center,
    radius = radius,
)

/** The colour of the light a kind of device gives off. */
internal fun light(kind: String, logo: Boolean = false) = when {
    logo -> LIME
    kind == "keyboard" -> Color(0xFF6F8FE8)
    kind == "controller" -> Color(0xFF2FC3A8)
    kind == "drive" -> Color(0xFFE8626A)
    else -> Color(0xFF9AA6BC)
}

internal fun style(size: Float, weight: FontWeight = FontWeight.Normal, line: Float = size * 1.3f) =
    TextStyle(fontFamily = INTER, fontSize = size.sp, fontWeight = weight, lineHeight = line.sp)

/** One soft spot of colour, in the 2560 x 1440 pixels of the design picture. */
private class Spot(val x: Float, val y: Float, val radius: Float, val color: Color)

private class Gradient(val top: Color, val bottom: Color, val spots: List<Spot>)

/** Near black, with a soft grey light left of the middle and a faint blue one bottom right. */
private val BACKGROUND = Gradient(
    Color(0xFF121518),
    Color(0xFF111316),
    listOf(
        Spot(-60f, 760f, 1500f, Color(0xFF2E3233)),
        Spot(1280f, 620f, 1500f, Color(0x8023272D)),
        Spot(2560f, 1280f, 800f, Color(0x66222A3A)),
    ),
)

/** Both gradients, each painted once; the screen and the cards only copy from them. */
internal class Backdrop {
    val screen = paint(BACKGROUND)

    /** Size of the screen in pixels, so that a card can copy what lies behind it. */
    var size by mutableStateOf(IntSize(1920, 1080))

    private fun paint(gradient: Gradient): ImageBitmap {
        val width = 960
        val height = 540
        val scale = width / 2560f
        val bitmap = ImageBitmap(width, height)
        CanvasDrawScope().draw(
            Density(1f),
            LayoutDirection.Ltr,
            androidx.compose.ui.graphics.Canvas(bitmap),
            Size(width.toFloat(), height.toFloat()),
        ) {
            drawRect(Brush.verticalGradient(listOf(gradient.top, gradient.bottom)))
            gradient.spots.forEach {
                drawRect(
                    Brush.radialGradient(
                        listOf(it.color, it.color.copy(alpha = 0f)),
                        Offset(it.x * scale, it.y * scale),
                        it.radius * scale,
                    ),
                )
            }
        }
        return bitmap
    }
}

/** White line icons on a 24 x 24 grid: the same paths as the PC's icons.js. */
private val ICONS = mapOf(
    "controller" to "M7 7.5h10a4.75 4.75 0 0 1 0 9.5c-1.5 0-2.2-1-3-2.2h-4c-.8 1.2-1.5 2.2-3 2.2a4.75 4.75 0 0 1 0-9.5z " +
        "M7.2 10v3.2 M5.6 11.6h3.2",
    "keyboard" to "M4.5 6.5h15a2 2 0 0 1 2 2v7a2 2 0 0 1-2 2h-15a2 2 0 0 1-2-2v-7a2 2 0 0 1 2-2z " +
        "M6.5 10h.01 M10.2 10h.01 M13.8 10h.01 M17.5 10h.01 M8 14h8",
    "drive" to "M5 7h14a2 2 0 0 1 2 2v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V9a2 2 0 0 1 2-2z M6.5 14h3 M16.8 12h.01",
    "serial" to "M9 3v5 M15 3v5 M6.5 8h11v3a5.5 5.5 0 0 1-11 0z M12 16.5V21",
    "other" to "M12 4v13.5 M10 6l2-3 2 3z M12 14.5l-4.5-3V9 M12 12.5l4.5-3V8 M7.5 8h.01 M16.5 7h.01 " +
        "M12 17.6a1.7 1.7 0 1 0 .01 0z",
)

private fun tileColor(kind: String, logo: Boolean) = when {
    logo -> LIME
    kind == "keyboard" -> Color(0xFF5F74C9)
    kind == "controller" -> Color(0xFF0A918C)
    kind == "drive" -> Color(0xFFD9484D)
    else -> Color(0xFF4A4E57)
}

/** A round tile with the icon of a kind of device; `logo` is the app's own lime one. */
@Composable
internal fun Tile(kind: String, size: Dp, icon: Dp, logo: Boolean = false) {
    val path = remember(kind) { PathParser().parsePathString(ICONS[kind] ?: ICONS.getValue("other")).toPath() }
    Box(
        Modifier.size(size).drawBehind {
            val color = light(kind, logo)
            val r = this.size.minDimension / 2
            drawCircle(glow(color.copy(alpha = .34f), center, r * 3.3f), r * 3.3f)
            drawCircle(color.copy(alpha = .14f), r * 1.54f)
        }.background(tileColor(kind, logo), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(icon)) {
            scale(this.size.width / 24f, Offset.Zero) {
                drawPath(path, if (logo) ON_LIME else WHITE, style = Stroke(1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}
