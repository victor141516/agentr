package com.agentr.car

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import com.agentr.voice.ConversationMode
import kotlin.math.cos
import kotlin.math.sin

/**
 * Album art for Android Auto, drawn like the assistant overlay: dark backdrop, colour glow on the edges and the
 * fluid orb in the middle. Android Auto shows it large in the "now playing" screen and as the background.
 */
object CarArtwork {
    private const val SIZE = 512
    private val GLOW = intArrayOf(0xFF4F8CFF.toInt(), 0xFF8B5CF6.toInt(), 0xFFEC4899.toInt(), 0xFFF59E0B.toInt(), 0xFF22D3EE.toInt())
    private val cache = HashMap<ConversationMode.Phase?, Bitmap>()

    fun forPhase(phase: ConversationMode.Phase?): Bitmap = cache.getOrPut(phase) { draw(phase) }

    private fun draw(phase: ConversationMode.Phase?): Bitmap {
        val bmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val s = SIZE.toFloat()
        val p = Paint(Paint.ANTI_ALIAS_FLAG)

        // Backdrop: deep blue-black, lighter at the top.
        p.shader = LinearGradient(0f, 0f, 0f, s, Color.rgb(24, 26, 48), Color.rgb(6, 6, 16), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)

        // Edge glow, like the assistant's border.
        val (glowAlpha, rotation) = when (phase) {
            ConversationMode.Phase.LISTENING -> 0.95f to 0f
            ConversationMode.Phase.THINKING -> 0.55f to 0.9f
            ConversationMode.Phase.SPEAKING -> 0.85f to 2.0f
            null -> 0.35f to 0f
        }
        p.shader = LinearGradient(
            s / 2 + cos(rotation) * s, s / 2 + sin(rotation) * s, s / 2 - cos(rotation) * s, s / 2 - sin(rotation) * s,
            GLOW, null, Shader.TileMode.CLAMP,
        )
        p.style = Paint.Style.STROKE
        listOf(30f to 0.18f, 14f to 0.35f, 5f to 0.95f).forEach { (w, a) ->
            p.strokeWidth = w
            p.alpha = (255 * a * glowAlpha).toInt()
            c.drawRoundRect(w / 2, w / 2, s - w / 2, s - w / 2, 44f, 44f, p)
        }
        p.style = Paint.Style.FILL
        p.alpha = 255

        // Orb: halo, three coloured blobs and a bright core. Smaller and dimmer when idle or thinking.
        val scale = when (phase) {
            ConversationMode.Phase.LISTENING -> 1.15f
            ConversationMode.Phase.SPEAKING -> 1.05f
            ConversationMode.Phase.THINKING -> 0.85f
            null -> 0.8f
        }
        val r = s * 0.2f * scale
        val cx = s / 2
        val cy = s / 2
        p.shader = RadialGradient(cx, cy, r * 1.8f, Color.argb(110, 79, 140, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 1.8f, p)
        val offsets = when (phase) {
            ConversationMode.Phase.THINKING -> listOf(0.6f, 2.7f, 4.8f)
            ConversationMode.Phase.SPEAKING -> listOf(1.2f, 3.3f, 5.4f)
            else -> listOf(0f, 2.1f, 4.2f)
        }
        offsets.forEachIndexed { i, a ->
            val bx = cx + cos(a) * r * 0.3f
            val by = cy + sin(a) * r * 0.3f
            val color = GLOW[(i * 2) % GLOW.size]
            p.shader = RadialGradient(bx, by, r, (color and 0x00FFFFFF) or (0xE6 shl 24), color and 0x00FFFFFF, Shader.TileMode.CLAMP)
            c.drawCircle(bx, by, r, p)
        }
        p.shader = RadialGradient(cx, cy, r * 0.6f, Color.argb(220, 255, 255, 255), Color.TRANSPARENT, Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r * 0.6f, p)
        return bmp
    }
}
