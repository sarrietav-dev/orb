package dev.orb.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.orb.gliff.GliffKeyMapper

/**
 * Compact terminal/desktop accessory strip shown directly above the soft keyboard:
 * - Row 1: Esc, Tab, Ctrl, Alt, Super, Shift, Arrows, Keys toggle, Hide
 * - Expandable Keys tray: Home, End, PgUp, PgDn, Ins, Del, F1-F12, PrtSc, common chords
 */
@Composable
fun KeyboardAccessoryStrip(
    modifierStates: Map<ModifierKey, StickyKeyState>,
    onToggleModifier: (ModifierKey) -> Unit,
    onTapKey: (Long) -> Unit,
    onSendChord: (List<Long>, Long) -> Unit,
    onHideKeyboard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("keyboard_accessory_strip"),
        color = Color(0xF014171D),
        tonalElevation = 6.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Expandable row: navigation, function keys, and one-tap desktop chords
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF101318))
                        .padding(horizontal = 6.dp, vertical = 3.dp)
                        .testTag("keyboard_expanded_tray"),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        StripKey("Home") { onTapKey(GliffKeyMapper.KEY_HOME) }
                        StripKey("End") { onTapKey(GliffKeyMapper.KEY_END) }
                        StripKey("PgUp") { onTapKey(GliffKeyMapper.KEY_PAGEUP) }
                        StripKey("PgDn") { onTapKey(GliffKeyMapper.KEY_PAGEDOWN) }
                        StripKey("Ins") { onTapKey(GliffKeyMapper.KEY_INSERT) }
                        StripKey("Del") { onTapKey(GliffKeyMapper.KEY_DELETE) }
                        StripKey("PrtSc") { onTapKey(99L) }
                        StripKey("Ctrl+C", accent = true) { onSendChord(listOf(GliffKeyMapper.KEY_LEFTCTRL), 46L) }
                        StripKey("Ctrl+V", accent = true) { onSendChord(listOf(GliffKeyMapper.KEY_LEFTCTRL), 47L) }
                        StripKey("Alt+Tab", accent = true) { onSendChord(listOf(GliffKeyMapper.KEY_LEFTALT), GliffKeyMapper.KEY_TAB) }
                        StripKey("Super+↵", accent = true) { onSendChord(listOf(GliffKeyMapper.KEY_LEFTMETA), GliffKeyMapper.KEY_ENTER) }
                    }
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val fnCodes = listOf(
                            "F1" to 59L, "F2" to 60L, "F3" to 61L, "F4" to 62L,
                            "F5" to 63L, "F6" to 64L, "F7" to 65L, "F8" to 66L,
                            "F9" to 67L, "F10" to 68L, "F11" to 87L, "F12" to 88L,
                        )
                        fnCodes.forEach { (label, code) ->
                            StripKey(label) { onTapKey(code) }
                        }
                    }
                }
            }

            // Row 1: always visible above soft keyboard
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StripKey("Esc") { onTapKey(GliffKeyMapper.KEY_ESC) }
                StripKey("Tab") { onTapKey(GliffKeyMapper.KEY_TAB) }
                ModifierKey.entries.forEach { mod ->
                    val st = modifierStates[mod] ?: StickyKeyState.OFF
                    StripModifierKey(
                        label = mod.label,
                        state = st,
                        onClick = { onToggleModifier(mod) },
                    )
                }
                StripKey("←") { onTapKey(GliffKeyMapper.KEY_LEFT) }
                StripKey("↓") { onTapKey(GliffKeyMapper.KEY_DOWN) }
                StripKey("↑") { onTapKey(GliffKeyMapper.KEY_UP) }
                StripKey("→") { onTapKey(GliffKeyMapper.KEY_RIGHT) }
                StripKey(if (expanded) "Keys▾" else "Keys▸", accent = expanded, tag = "btn_expand_keys") {
                    expanded = !expanded
                }
                StripKey("Hide", danger = true, tag = "btn_hide_keyboard") { onHideKeyboard() }
            }
        }
    }
}

@Composable
private fun StripKey(
    label: String,
    accent: Boolean = false,
    danger: Boolean = false,
    tag: String? = null,
    onClick: () -> Unit,
) {
    val bg = when {
        danger -> Color(0xFF3A1D24)
        accent -> Color(0xFF28354D)
        else -> OrbColors.SurfaceElevated
    }
    val fg = when {
        danger -> OrbColors.Danger
        accent -> OrbColors.Accent
        else -> OrbColors.TextPrimary
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp)
            .let { if (tag != null) it.testTag(tag) else it },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, color = fg)
    }
}

@Composable
private fun StripModifierKey(
    label: String,
    state: StickyKeyState,
    onClick: () -> Unit,
) {
    val bg = when (state) {
        StickyKeyState.OFF -> OrbColors.SurfaceElevated
        StickyKeyState.LATCHED -> Color(0xFF2D436B)
        StickyKeyState.LOCKED -> OrbColors.Accent
    }
    val fg = when (state) {
        StickyKeyState.OFF -> OrbColors.TextPrimary
        StickyKeyState.LATCHED -> OrbColors.Accent
        StickyKeyState.LOCKED -> Color(0xFF0B0D12)
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        val text = if (state == StickyKeyState.LOCKED) "$label•" else label
        Text(text, fontSize = 11.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = fg)
    }
}
