package ir.solina.files.ui.theme

import androidx.compose.ui.graphics.lerp
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import com.materialkolor.blend.Blend
import com.materialkolor.palettes.TonalPalette
import ir.solina.files.core.util.FileKind

data class KindColors(val container: Color, val content: Color)

object KindPalette {

    fun hue(kind: FileKind): Double? = when (kind) {
        // Redesign v2: folders get their own hue (expressive purple, 265) instead
        // of falling back to the seed's primary container — that was why every
        // folder in the screenshots came out the same washed-out brown.
        FileKind.FOLDER -> 265.0
        FileKind.BINARY -> null
        FileKind.IMAGE -> 340.0
        FileKind.VIDEO -> 27.0
        FileKind.AUDIO -> 60.0
        FileKind.ARCHIVE -> 85.0
        FileKind.APK -> 140.0
        FileKind.CODE -> 265.0
        FileKind.TEXT -> 200.0
        FileKind.PDF -> 12.0
        FileKind.FONT -> 300.0
        FileKind.DOCUMENT -> 240.0
        FileKind.ENCRYPTED -> 320.0
    }

    private val glyphCache = HashMap<Pair<FileKind, Boolean>, Color>()

    /**
     * Tint for a bare file/folder glyph drawn straight on the surface. The
     * container/content pair above is meant for tiles; its tone-30 content
     * turned every folder into a heavy navy shape, so glyphs use a mid tone.
     */
    fun glyph(kind: FileKind, colorful: Boolean, scheme: ColorScheme, dark: Boolean): Color {
        val hue = hue(kind)
        if (!colorful || hue == null) return scheme.onSurfaceVariant
        // Folders take the theme's primary; other kinds keep their own hue,
        // nudged towards it so they stay distinct but match the theme.
        if (kind == FileKind.FOLDER) return if (dark) scheme.primary else lerp(scheme.primary, Color.White, 0.3f)
        val own = synchronized(glyphCache) {
            glyphCache.getOrPut(kind to dark) {
                Color(TonalPalette.fromHueAndChroma(hue, 48.0).tone(if (dark) 80 else 50))
            }
        }
        return Color(Blend.harmonize(own.toArgb(), scheme.primary.toArgb()))
    }

    private val cache = HashMap<Pair<FileKind, Boolean>, KindColors>()

    fun colors(kind: FileKind, colorful: Boolean, scheme: ColorScheme, dark: Boolean): KindColors {
        val hue = hue(kind)
        if (!colorful || hue == null) return KindColors(scheme.surfaceContainerHighest, scheme.onSurfaceVariant)
        if (kind == FileKind.FOLDER) return KindColors(scheme.primaryContainer, scheme.onPrimaryContainer)
        return synchronized(cache) {
            cache.getOrPut(kind to dark) {
                val palette = TonalPalette.fromHueAndChroma(hue, 40.0)
                if (dark) KindColors(Color(palette.tone(30)), Color(palette.tone(90)))
                else KindColors(Color(palette.tone(90)), Color(palette.tone(30)))
            }
        }
    }
}
