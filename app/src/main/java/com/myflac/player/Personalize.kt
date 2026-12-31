package com.myflac.player

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.ui.unit.IntOffset
import androidx.compose.runtime.*
import androidx.compose.foundation.border
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import kotlin.math.cos
import kotlin.math.sin

class ThemeDef(val id: String, val name: String, val dark: Boolean, val bg: Color, val card: Color, val nav: Color, val fg: Color, val accent: Color, val accent2: Color, val glass: Boolean = false)

object Themes {
    private val dk = Color.White
    private val lt = Color(0xFF15131C)
    val list = listOf(
        ThemeDef("midnight", "Midnight", true, Color(0xFF0A0A12), Color(0xFF171722), Color(0xFF161622), dk, Color(0xFF9B6BFF), Color(0xFFF472B6)),
        ThemeDef("daylight", "Daylight", false, Color(0xFFF3F1FA), Color.White, Color.White, Color(0xFF111114), Color(0xFF7C4DFF), Color(0xFFEC4899)),
        ThemeDef("glassdark", "Liquid Glass", true, Color(0xFF070B1F), Color.White.copy(alpha = .12f), Color.White.copy(alpha = .14f), Color.White, Color(0xFF5AA9FF), Color(0xFFFF6BB5), true),
        ThemeDef("glasslight", "Liquid Glass Light", false, Color(0xFFDCE8FF), Color.White.copy(alpha = .55f), Color.White.copy(alpha = .62f), Color(0xFF0B1630), Color(0xFF0A84FF), Color(0xFFFF5FA2), true),
        ThemeDef("amoled", "AMOLED Black", true, Color(0xFF000000), Color(0xFF101012), Color(0xFF0B0B0D), dk, Color(0xFF22D3EE), Color(0xFF6366F1)),
        ThemeDef("ocean", "Ocean", true, Color(0xFF06121C), Color(0xFF0E2233), Color(0xFF0C1E2E), dk, Color(0xFF38BDF8), Color(0xFF2DD4BF)),
        ThemeDef("sunset", "Sunset", true, Color(0xFF1A0B0B), Color(0xFF2A1414), Color(0xFF241010), dk, Color(0xFFFB923C), Color(0xFFF43F5E)),
        ThemeDef("forest", "Forest", true, Color(0xFF07130D), Color(0xFF10231A), Color(0xFF0D1F16), dk, Color(0xFF34D399), Color(0xFFA3E635)),
        ThemeDef("slate", "Slate", true, Color(0xFF0F172A), Color(0xFF1E293B), Color(0xFF1B2538), dk, Color(0xFF818CF8), Color(0xFF38BDF8)),
        ThemeDef("mocha", "Mocha", true, Color(0xFF14100E), Color(0xFF241C18), Color(0xFF201915), dk, Color(0xFFD6A36B), Color(0xFFF59E9E)),
        ThemeDef("rose", "Rose Light", false, Color(0xFFFFF1F4), Color.White, Color.White, Color(0xFF2A1018), Color(0xFFE11D48), Color(0xFFFB7185)),
        ThemeDef("sand", "Sand Light", false, Color(0xFFFAF5EA), Color.White, Color.White, Color(0xFF241C0E), Color(0xFFB7791F), Color(0xFFF59E0B)),
        ThemeDef("crimson", "Crimson", true, Color(0xFF140608), Color(0xFF241012), Color(0xFF1F0E10), dk, Color(0xFFEF4444), Color(0xFFF97316)),
        ThemeDef("neon", "Neon Night", true, Color(0xFF08060F), Color(0xFF14101F), Color(0xFF110D1B), dk, Color(0xFF00E5FF), Color(0xFFFF2E93)),
        ThemeDef("graphite", "Graphite", true, Color(0xFF121212), Color(0xFF1E1E1E), Color(0xFF1A1A1A), dk, Color(0xFFA1A1AA), Color(0xFF71717A)),
        ThemeDef("aurora", "Aurora", true, Color(0xFF071A1A), Color(0xFF0F2A2A), Color(0xFF0C2424), dk, Color(0xFF5EEAD4), Color(0xFFA78BFA)),
        ThemeDef("plum", "Plum", true, Color(0xFF150A1E), Color(0xFF25132F), Color(0xFF200F29), dk, Color(0xFFC084FC), Color(0xFFF0ABFC)),
        ThemeDef("lavender", "Lavender Light", false, Color(0xFFF5F0FF), Color.White, Color.White, Color(0xFF1B1030), Color(0xFF8B5CF6), Color(0xFFA78BFA)),
        ThemeDef("sky", "Sky Light", false, Color(0xFFEEF6FF), Color.White, Color.White, Color(0xFF0B1B2E), Color(0xFF0284C7), Color(0xFF38BDF8)),
        ThemeDef("peach", "Peach Light", false, Color(0xFFFFF4EC), Color.White, Color.White, Color(0xFF2B1608), Color(0xFFF97316), Color(0xFFFB7185)),
        ThemeDef("paper", "Paper", false, Color(0xFFF7F7F5), Color.White, Color.White, Color(0xFF111111), Color(0xFF111827), Color(0xFF6B7280)),
        ThemeDef("mint", "Mint Light", false, Color(0xFFEFF8F4), Color.White, Color.White, Color(0xFF0E1F18), Color(0xFF059669), Color(0xFF22D3EE))
    )
    val accents = listOf(0xFF9B6BFF, 0xFF38BDF8, 0xFF34D399, 0xFFFB923C, 0xFFF43F5E, 0xFFFACC15, 0xFFEC4899, 0xFF22D3EE)
    fun resolve(id: String, systemDark: Boolean): ThemeDef =
        if (id == "auto") list[if (systemDark) 0 else 1] else list.firstOrNull { it.id == id } ?: list[0]
}

/** Animation settings. Everything respects the master switch and the speed. */
object Fx {
    var on by mutableStateOf(true)
    var speed by mutableStateOf(1f)
    var flow by mutableStateOf(true)
    var pages by mutableStateOf(true)
    var bounce by mutableStateOf(true)
    var list by mutableStateOf(true)
    var art by mutableStateOf(true)
    var bars by mutableStateOf(true)
    /** 0 smooth, 1 springy, 2 fade only */
    var style by mutableStateOf(1)
    private var sp: SharedPreferences? = null

    fun init(c: Context) {
        val p = c.getSharedPreferences("fx", 0); sp = p
        on = p.getBoolean("on", true); speed = p.getFloat("speed", 1f).coerceIn(.5f, 2f)
        flow = p.getBoolean("flow", true); pages = p.getBoolean("pages", true); bounce = p.getBoolean("bounce", true)
        style = p.getInt("style", 1); list = p.getBoolean("list", true); art = p.getBoolean("art", true); bars = p.getBoolean("bars", true)
    }
    fun use(flag: Boolean) = on && flag
    fun ms(base: Int) = (base / speed).toInt().coerceAtLeast(1)
    fun putFlag(k: String, v: Boolean) {
        when (k) { "on" -> on = v; "flow" -> flow = v; "pages" -> pages = v; "bounce" -> bounce = v; "list" -> list = v; "art" -> art = v; "bars" -> bars = v }
        sp?.edit()?.putBoolean(k, v)?.apply()
    }
    fun putStyle(v: Int) { style = v; sp?.edit()?.putInt("style", v)?.apply() }
    fun <T> spec(): FiniteAnimationSpec<T> = if (style == 1) spring(dampingRatio = .82f, stiffness = 320f * speed) else tween(ms(340), easing = FastOutSlowInEasing)
    fun overlayIn(vertical: Boolean): EnterTransition = when {
        !use(pages) -> EnterTransition.None
        style == 2 -> fadeIn(tween(ms(260)))
        vertical -> slideInVertically(spec<IntOffset>()) { it } + fadeIn(tween(ms(200)))
        else -> slideInHorizontally(spec<IntOffset>()) { it } + fadeIn(tween(ms(200)))
    }
    fun overlayOut(vertical: Boolean): ExitTransition = when {
        !use(pages) -> ExitTransition.None
        style == 2 -> fadeOut(tween(ms(220)))
        vertical -> slideOutVertically(tween(ms(300))) { it } + fadeOut(tween(ms(220)))
        else -> slideOutHorizontally(tween(ms(300))) { it } + fadeOut(tween(ms(220)))
    }
    fun putSpeed(v: Float) { speed = v.coerceIn(.5f, 2f); sp?.edit()?.putFloat("speed", speed)?.apply() }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.glow(a: Float) {
    val w = size.width; val h = size.height
    val glass = Pal.theme.glass
    val al = if (glass) (if (Pal.dark) .72f else .55f) else if (Pal.dark) .27f else .15f
    val third = if (glass) (if (Pal.dark) Color(0xFF7CE7FF) else Color(0xFFA78BFA)) else Pal.accent
    fun blob(cx: Float, cy: Float, r: Float, c: Color, k: Float) =
        drawCircle(Brush.radialGradient(listOf(c.copy(alpha = al * k), Color.Transparent), center = Offset(cx, cy), radius = r), radius = r, center = Offset(cx, cy))
    blob(w * (.25f + .22f * sin(a)), h * (.10f + .07f * cos(a * 1.3f)), w * .95f, Pal.accent, 1f)
    blob(w * (.82f + .16f * cos(a * .8f)), h * (.28f + .10f * sin(a * 1.1f)), w * .85f, Pal.accent2, .8f)
    blob(w * (.5f + .32f * sin(a * .6f + 1f)), h * (.68f + .08f * cos(a * .9f)), w * .9f, third, if (glass) .8f else .5f)
}

/** Liquid glass surface finish: a soft light sheen across the top and a thin bright rim. Only on glass themes. */
fun Modifier.glassEdge(shape: androidx.compose.ui.graphics.Shape): Modifier =
    if (Pal.theme.glass) this.background(Brush.verticalGradient(listOf(Color.White.copy(alpha = if (Pal.dark) .16f else .55f), Color.Transparent), endY = 220f), shape).border(1.dp, Brush.linearGradient(listOf(Color.White.copy(alpha = if (Pal.dark) .55f else .95f), Color.White.copy(alpha = .08f), Color.White.copy(alpha = if (Pal.dark) .3f else .7f))), shape) else this

/** The page background: slow drifting colour glows in the theme's accent colours, or a still glow when flow is off. */
fun Modifier.flowBackground(): Modifier = composed {
    if (!Fx.use(Fx.flow)) {
        drawBehind { if (Pal.theme.glass) glow(.6f) else drawRect(Brush.verticalGradient(listOf(Pal.accent.copy(alpha = if (Pal.dark) .24f else .12f), Color.Transparent), endY = size.height * .42f)) }
    } else {
        val t = rememberInfiniteTransition(label = "flow")
        val a by t.animateFloat(0f, 6.2832f, infiniteRepeatable(tween(Fx.ms(28000), easing = LinearEasing)), label = "a")
        drawBehind { glow(a) }
    }
}

/** A list row as a glass tile (glass themes only). Put it before clickable so the whole tile is tappable. */
fun Modifier.glassRow(radius: androidx.compose.ui.unit.Dp = 18.dp): Modifier {
    if (!Pal.theme.glass) return this
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(radius)
    return this.padding(horizontal = 12.dp, vertical = 3.dp).clip(shape).background(Pal.card).glassEdge(shape)
}

/** A card with padding inside, as glass (glass themes only). */
fun Modifier.glassCard(radius: androidx.compose.ui.unit.Dp = 18.dp): Modifier {
    if (!Pal.theme.glass) return this
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(radius)
    return this.clip(shape).background(Pal.card).glassEdge(shape).padding(8.dp)
}
