package com.pocketforge.ai.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * PocketForge 全局主题：**固定浅色**，不跟随系统深色模式。
 *
 * 配色思路：冷调近白背景 + 纯白卡片 + 墨绿主色，正文高对比、次级文字柔和；
 * 所有界面只从 [MaterialTheme.colorScheme] 取色，避免硬编码深色块。
 */

// ---------- 浅色主色板 ----------
private val ForgeLight = lightColorScheme(
    primary = Color(0xFF0E7C6B),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD8F3EC),
    onPrimaryContainer = Color(0xFF04322C),
    secondary = Color(0xFF15803D),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDDF3E4),
    onSecondaryContainer = Color(0xFF062B16),
    tertiary = Color(0xFF2563EB),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFE1ECFF),
    onTertiaryContainer = Color(0xFF0B2A66),
    background = Color(0xFFF5F7F9),
    onBackground = Color(0xFF121A21),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF121A21),
    surfaceVariant = Color(0xFFEEF3F6),
    onSurfaceVariant = Color(0xFF566773),
    surfaceTint = Color(0xFF0E7C6B),
    error = Color(0xFFC02626),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDECEC),
    onErrorContainer = Color(0xFF6B1111),
    outline = Color(0xFFD8E1E8),
    outlineVariant = Color(0xFFE9EFF3),
)

/**
 * 扩展语义色：主题色板之外、界面里反复用到的状态色（成功 / 警告 / 用户气泡 / 浅描边等）。
 * 通过 [LocalPfColors] 注入，需要时用 `MaterialThemePf.pfColors.success` 读取。
 */
data class PfColors(
    val success: Color = Color(0xFF10B981),
    val onSuccess: Color = Color(0xFFFFFFFF),
    val successContainer: Color = Color(0xFFD9F5EA),
    val warning: Color = Color(0xFFD97706),
    val onWarning: Color = Color(0xFFFFFFFF),
    val warningContainer: Color = Color(0xFFFBEEDD),
    val bubbleUser: Color = Color(0xFFD8F3EC),
    val onBubbleUser: Color = Color(0xFF04322C),
    val bubbleAssistant: Color = Color(0xFFFFFFFF),
    val hairline: Color = Color(0xFFE9EFF3),
    val softSurface: Color = Color(0xFFF0F5F7),
)

val LocalPfColors = staticCompositionLocalOf { PfColors() }

object MaterialThemePf {
    val pfColors: PfColors
        @Composable get() = LocalPfColors.current
}

private val PfShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun PocketForgeTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalPfColors provides PfColors()) {
        MaterialTheme(
            colorScheme = ForgeLight,
            typography = PfTypography,
            shapes = PfShapes,
            content = content,
        )
    }
}
