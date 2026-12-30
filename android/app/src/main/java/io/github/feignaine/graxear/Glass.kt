package io.github.feignaine.graxear

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RuntimeShader
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.exp
import kotlin.random.Random

// The glass look: the app is lit by the colours of the song's cover (or a quiet aurora in the theme's colour), and the
// bars at the bottom are sheets of clear glass that bend what scrolls behind them.

/** How much of the bottom of a page lies behind the glass bars. Lists end this much higher. */
val LocalBarSpace = compositionLocalOf { 0.dp }

// ───── The light behind everything ─────

private const val Field = 24
private const val LightWidth = 180
private const val LightHeight = 360

/** The cover as a small field of soft, slightly more vivid colours: red, green and blue from 0 to 255 per cell. */
private suspend fun coverField(context: Context, uri: Uri): FloatArray? {
    val request = ImageRequest.Builder(context).data(uri).size(96).allowHardware(false).build()
    val bitmap = context.imageLoader.execute(request).drawable?.toBitmap(Field, Field) ?: return null
    val pixels = IntArray(Field * Field).also { bitmap.getPixels(it, 0, Field, 0, 0, Field, Field) }
    var field = FloatArray(Field * Field * 3) { ((pixels[it / 3] shr (16 - 8 * (it % 3))) and 0xFF).toFloat() }
    repeat(3) { field = boxBlur(boxBlur(field, across = true), across = false) }
    for (cell in 0 until Field * Field) {
        val at = cell * 3
        val grey = 0.299f * field[at] + 0.587f * field[at + 1] + 0.114f * field[at + 2]
        for (i in 0..2) field[at + i] = (grey + (field[at + i] - grey) * 1.45f).coerceAtLeast(0f)
    }
    return field
}

private fun boxBlur(from: FloatArray, across: Boolean) = FloatArray(from.size) { index ->
    val cell = index / 3
    val x = cell % Field
    val y = cell / Field
    var sum = 0f
    for (d in -2..2) {
        val sx = if (across) (x + d).coerceIn(0, Field - 1) else x
        val sy = if (across) y else (y + d).coerceIn(0, Field - 1)
        sum += from[(sy * Field + sx) * 3 + index % 3]
    }
    sum / 5
}

private fun smooth(t: Float) = t * t * (3 - 2 * t)

/** A soft light: where it is, how far it reaches, and its colour. */
private class Glow(val x: Float, val y: Float, val reach: Float, color: Color) {
    val rgb = floatArrayOf(color.red * 255, color.green * 255, color.blue * 255)
}

/** One small picture, stretched over the whole screen: it costs nothing while the music plays. */
private fun makeLight(field: FloatArray?, palette: Palette): ImageBitmap {
    val hue = hueOf(palette.accent)
    val chroma = chromaOf(palette.accent).coerceAtMost(0.11f)
    val level = if (palette.dark) 0.44f else 0.80f
    val glows = listOf(
        Glow(0.05f, 0.02f, 0.42f, oklch(level, chroma * 1.25f, hue)),
        Glow(1.00f, 0.22f, 0.36f, oklch(level, chroma, (hue + 300) % 360)),
        Glow(0.85f, 0.95f, 0.44f, oklch(level, chroma, (hue + 45) % 360)),
        Glow(0.00f, 0.72f, 0.34f, oklch(level, chroma, (hue + 335) % 360)),
    )
    val noise = Random(7)
    val pixels = IntArray(LightWidth * LightHeight)
    val base = floatArrayOf(palette.bg.red * 255, palette.bg.green * 255, palette.bg.blue * 255)
    val c = FloatArray(3)
    val weight = if (field == null) 0.62f else 0.24f
    for (y in 0 until LightHeight) for (x in 0 until LightWidth) {
        val u = (x + 0.5f) / LightWidth
        val v = (y + 0.5f) / LightHeight
        base.copyInto(c)
        for (glow in glows) {
            val dx = (u - glow.x) * 0.62f
            val dy = v - glow.y
            val s = exp(-(dx * dx + dy * dy) / (glow.reach * glow.reach)) * weight
            for (i in 0..2) c[i] += if (palette.dark) glow.rgb[i] * s else (glow.rgb[i] - c[i]) * s
        }
        if (field != null) {
            // A tall screen shows the middle of the cover.
            val fx = (0.5f + (u - 0.5f) * 0.72f) * (Field - 1)
            val fy = v * (Field - 1)
            val x0 = fx.toInt().coerceAtMost(Field - 2)
            val y0 = fy.toInt().coerceAtMost(Field - 2)
            val tx = smooth(fx - x0)
            val ty = smooth(fy - y0)
            for (i in 0..2) {
                val top = field[(y0 * Field + x0) * 3 + i] * (1 - tx) + field[(y0 * Field + x0 + 1) * 3 + i] * tx
                val bottom = field[((y0 + 1) * Field + x0) * 3 + i] * (1 - tx) + field[((y0 + 1) * Field + x0 + 1) * 3 + i] * tx
                val color = top * (1 - ty) + bottom * ty
                c[i] += if (palette.dark) color * 0.62f else (color - c[i]) * 0.30f
            }
        }
        // Text has to stay readable: never bright in the dark theme, never dark in the light one.
        val luma = 0.299f * c[0] + 0.587f * c[1] + 0.114f * c[2]
        if (palette.dark && luma > 0f) {
            val limit = 64f - 18f * v
            val soft = limit * (1 - exp(-luma / limit)) / luma
            for (i in 0..2) c[i] *= soft
        } else if (!palette.dark && luma < 205f) {
            val lift = (205f - luma) / (255f - luma)
            for (i in 0..2) c[i] += (255f - c[i]) * lift
        }
        // A little grain hides the steps in dark gradients.
        val grain = noise.nextFloat() - 0.5f
        var argb = 0xFF
        for (i in 0..2) argb = (argb shl 8) or (c[i] + grain + 0.5f).toInt().coerceIn(0, 255)
        pixels[y * LightWidth + x] = argb
    }
    return Bitmap.createBitmap(pixels, LightWidth, LightHeight, Bitmap.Config.ARGB_8888).asImageBitmap()
}

/** Keeps the light in step with the song and the theme. Null on the black theme, which stays really black. */
@Composable
fun rememberGlassLight(state: AppState): ImageBitmap? {
    val context = LocalContext.current
    val palette = LocalPalette.current
    val black = state.store.themeMode == "black"
    val artwork = state.player.current?.let { state.player.metadata.artworkUri ?: it.mediaMetadata.artworkUri }
        .takeIf { state.store.playerLook == "immersive" }
    var light by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(artwork, palette, black) {
        light = if (black) null else withContext(Dispatchers.Default) {
            makeLight(artwork?.let { coverField(context, it) }, palette)
        }
    }
    return light
}

@Composable
fun GlassLight(light: ImageBitmap?, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(GxBg)) {
        Crossfade(light, animationSpec = tween(900), label = "light") { shown ->
            if (shown != null) {
                Image(
                    shown,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier.fillMaxSize(),
                )
            } else Box(Modifier.fillMaxSize())
        }
    }
}

// ───── Glass ─────

/** What lies behind the glass: the page, recorded while it is drawn so the bars can show it again, bent. */
class GlassSource(val layer: GraphicsLayer) {
    var origin by mutableStateOf(Offset.Zero)
}

val LocalGlassSource = staticCompositionLocalOf<GlassSource?> { null }

/** Null before Android 12, which cannot blur: the glass is then nearly solid. */
@Composable
fun rememberGlassSource(): GlassSource? {
    if (Build.VERSION.SDK_INT < 31) return null
    val layer = rememberGraphicsLayer()
    return remember(layer) { GlassSource(layer) }
}

fun Modifier.glassSource(source: GlassSource?): Modifier = if (source == null) this else
    onGloballyPositioned { source.origin = it.positionInRoot() }.drawWithContent {
        source.layer.record { this@drawWithContent.drawContent() }
        drawLayer(source.layer)
    }

// Near its edge the sheet is curved: it shows what is further inside, with the colours slightly apart, and catches light.
private const val Lens = """
uniform shader content;
uniform float2 size;
uniform float radius;
uniform float band;
uniform float bend;

float edge(float2 p) {
    float2 q = abs(p - size * 0.5) - size * 0.5 + radius;
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - radius;
}

half4 main(float2 p) {
    float t = clamp(1.0 + edge(p) / band, 0.0, 1.0);
    float2 slope = float2(edge(p + float2(1.0, 0.0)) - edge(p - float2(1.0, 0.0)), edge(p + float2(0.0, 1.0)) - edge(p - float2(0.0, 1.0)));
    float2 outward = slope / max(length(slope), 0.001);
    float2 shift = outward * t * t * bend;
    half r = content.eval(p - shift).r;
    half g = content.eval(p - shift * 1.07).g;
    half b = content.eval(p - shift * 1.14).b;
    half shine = half(t * t * t * (0.05 + 0.13 * abs(dot(outward, float2(0.6, 0.8)))));
    return half4(half3(r, g, b) + half3(shine), 1.0);
}
"""

@RequiresApi(31)
private fun blurEffect(blur: Float) =
    android.graphics.RenderEffect.createBlurEffect(blur, blur, android.graphics.Shader.TileMode.CLAMP)

@RequiresApi(33)
private fun lensEffect(size: Size, radius: Float, density: Float): android.graphics.RenderEffect {
    val shader = RuntimeShader(Lens)
    shader.setFloatUniform("size", size.width, size.height)
    shader.setFloatUniform("radius", radius.coerceAtMost(size.height / 2))
    shader.setFloatUniform("band", 20f * density)
    shader.setFloatUniform("bend", 26f * density)
    return android.graphics.RenderEffect.createChainEffect(
        android.graphics.RenderEffect.createRuntimeShaderEffect(shader, "content"),
        blurEffect(7f * density),
    )
}

@RequiresApi(31)
private fun glassEffect(size: Size, radius: Float, density: Float): androidx.compose.ui.graphics.RenderEffect {
    // A phone that cannot compile the shader still gets the blur.
    val lens = if (Build.VERSION.SDK_INT >= 33) runCatching { lensEffect(size, radius, density) }.getOrNull() else null
    return (lens ?: blurEffect(16f * density)).asComposeRenderEffect()
}

/** The bright edge of a sheet of glass: light from the top left, and a little back from the bottom right. */
@Composable
fun glassEdge(): Brush {
    val dark = LocalPalette.current.dark
    return remember(dark) {
        val strong = if (dark) 0.42f else 0.95f
        val weak = if (dark) 0.09f else 0.45f
        Brush.linearGradient(
            0f to Color.White.copy(alpha = strong),
            0.35f to Color.White.copy(alpha = weak),
            0.7f to Color.White.copy(alpha = weak),
            1f to Color.White.copy(alpha = strong * 0.65f),
        )
    }
}

/** A floating sheet of glass over the page. [tint] colours it. */
@Composable
fun GlassSheet(modifier: Modifier = Modifier, radius: Dp = 28.dp, tint: Color? = null, content: @Composable BoxScope.() -> Unit) {
    val palette = LocalPalette.current
    val source = LocalGlassSource.current
    val density = LocalDensity.current
    val shape = RoundedCornerShape(radius)
    Box(
        modifier
            .shadow(14.dp, shape, clip = false, ambientColor = Color.Black.copy(alpha = 0.5f), spotColor = Color.Black.copy(alpha = 0.6f))
            .clip(shape),
    ) {
        if (source != null && Build.VERSION.SDK_INT >= 31) {
            var place by remember { mutableStateOf(Offset.Zero) }
            var area by remember { mutableStateOf(IntSize.Zero) }
            val effect = remember(area, radius, density) {
                if (area.width == 0 || area.height == 0) null
                else glassEffect(Size(area.width.toFloat(), area.height.toFloat()), with(density) { radius.toPx() }, density.density)
            }
            Box(
                Modifier.matchParentSize()
                    .onSizeChanged { area = it }
                    .onGloballyPositioned { place = it.positionInRoot() }
                    .graphicsLayer {
                        renderEffect = effect
                        this.shape = shape
                        clip = true
                    }
                    .drawBehind {
                        val shift = source.origin - place
                        translate(shift.x, shift.y) { drawLayer(source.layer) }
                    },
            )
        }
        // Enough colour to read on, whatever scrolls behind; nearly solid where the page behind cannot be blurred.
        val solid = if (source == null) 0.95f else if (palette.dark) 0.46f else 0.52f
        val body = tint ?: if (palette.dark) palette.panel else Color.White
        Box(
            Modifier.matchParentSize().background(body.copy(alpha = solid)).background(
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = if (palette.dark) 0.13f else 0.35f),
                    0.45f to Color.White.copy(alpha = if (palette.dark) 0.03f else 0.05f),
                    1f to Color.White.copy(alpha = if (palette.dark) 0.05f else 0.10f),
                ),
            ).border(1.dp, glassEdge(), shape),
        )
        content()
    }
}

/** A flat card of glass inside a page: only the light and the edge, nothing to bend. */
@Composable
fun Modifier.glassCard(radius: Dp = 18.dp): Modifier {
    val shape = RoundedCornerShape(radius)
    return clip(shape).background(GxCard).border(1.dp, glassEdge(), shape)
}
