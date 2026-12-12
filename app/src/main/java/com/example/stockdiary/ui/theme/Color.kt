package com.example.stockdiary.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * 主题定义源（设计令牌的浅色基值）。
 *
 * 这些是主题令牌的浅色基值，深色变体见 AppColors（ui/theme/AppColors.kt 的 DarkAppColors）；
 * 页面请改用 AppTheme.colors.xxx（Composable 内唯一读取入口），不要直接引用本文件的语义 val。
 *
 * **本文件只放有真实引用的基值**：要么被 LightAppColors / DarkAppColors / Light(Dark)ColorScheme
 * 或 StockCodeManager.CodeCategory.color 等非 Composable 上下文用到，要么是本文件内别名 val
 * （Primary / Secondary / Outline 那一组）的来源。零引用的基值不留在这里——曾经有一批
 * 「浅色有、深色没有」的基值（DarkGray / DarkCard / SurfaceContainer 系列等 14 个）
 * 从没进过任何配色方案，已清掉，所以本文件的深浅两组并不是一一对称的。
 */

val WhiteSurface = Color(0xFFFFFFFF)
val WhiteBackground = Color(0xFFF5F5F5)
val LightGray = Color(0xFFF0F0F0)
val MidGray = Color(0xFFE0E0E0)
val TextPrimary = Color(0xFF1A1A1A)
val TextSecondary = Color(0xFF666666)

val PrimaryGreen = Color(0xFF2E7D32)
val PrimaryGreenLight = Color(0xFF4CAF50)
val PrimaryGreenDark = Color(0xFF1B5E20)
val PrimaryGreenContainer = Color(0xFFE8F5E9)
val PrimaryGreenContainerDark = Color(0xFF1A2E1A)

val AccentGreen = Color(0xFF66BB6A)
val AccentGreenLight = Color(0xFFC8E6C9)
val AccentGreenDark = Color(0xFF388E3C)

val ProfitGreen = Color(0xFF43A047)
val LossRed = Color(0xFFE53935)

val AccentOrange = Color(0xFFFF9800)
val AccentBlue = Color(0xFF1976D2)

// 深色模式微调强调色（无 *Dark 变体的共享强调色提亮，供 DarkAppColors / DarkColorScheme 共用）。
val LossRedBright = Color(0xFFFF8A80)
val ProfitGreenBright = Color(0xFF81C784)
val WarningBright = Color(0xFFFFB74D)

val DividerLight = Color(0xFFE0E0E0)
val BorderLight = Color(0xFFEEEEEE)

val Primary = PrimaryGreen
val PrimaryLight = PrimaryGreenLight
val PrimaryDark = PrimaryGreenDark
val PrimaryContainer = PrimaryGreenContainer
val PrimaryContainerDark = PrimaryGreenContainerDark

val Secondary = AccentGreen
val SecondaryLight = AccentGreenLight
val SecondaryDark = AccentGreenDark
val SecondaryContainer = Color(0x1A4CAF50)
val SecondaryContainerDark = Color(0xFF1A1E1A)

val Tertiary = AccentBlue
val TertiaryLight = Color(0xFF64B5F6)
val TertiaryDark = Color(0xFF1565C0)
val TertiaryContainer = Color(0x1A1976D2)
val TertiaryContainerDark = Color(0xFF1A1E20)

val Error = LossRed
val ErrorLight = LossRed
val ErrorDark = Color(0xFFC62828)
val ErrorContainer = Color(0xFFFFEBEE)
val ErrorContainerDark = Color(0xFF1E1212)

val Surface = WhiteSurface
val SurfaceDark = Color(0xFF121212)
val SurfaceContainerLowestDark = Color(0xFF0E0E0E)
val SurfaceContainerLow = LightGray
val SurfaceContainerLowDark = Color(0xFF181818)
val SurfaceContainerDark = Color(0xFF1E1E1E)
val SurfaceContainerHighDark = Color(0xFF242424)
val SurfaceContainerHighestDark = Color(0xFF2A2A2A)

val Background = WhiteBackground
val BackgroundDark = Color(0xFF0E0E0E)

val OnPrimary = Color(0xFFFFFFFF)
val OnPrimaryDark = Color(0xFF0E0E0E)
val OnSecondary = Color(0xFF0A0A0A)
val OnSecondaryDark = Color(0xFF0E0E0E)
val OnBackground = TextPrimary
val OnBackgroundDark = Color(0xFFE8E8E8)
val OnSurface = TextPrimary
val OnSurfaceDark = Color(0xFFE8E8E8)
val OnSurfaceVariant = TextSecondary
val OnSurfaceVariantDark = Color(0xFFAAAAAA)
val OnError = Color(0xFFFFFFFF)
val OnErrorDark = Color(0xFFFFFFFF)

val Outline = BorderLight
val OutlineDark = Color(0xFF333333)
val OutlineVariant = DividerLight
val OutlineVariantDark = Color(0xFF2A2A2A)

val InverseSurface = TextPrimary
val InverseSurfaceDark = Color(0xFFE8E8E8)
val InverseOnSurface = WhiteSurface
val InverseOnSurfaceDark = Color(0xFF121212)
val InversePrimary = PrimaryGreenLight
val InversePrimaryDark = PrimaryGreen

val Scrim = Color(0xFF000000)
val ScrimDark = Color(0xE6000000)

val Success = ProfitGreen
val Warning = AccentOrange
val Info = AccentBlue
val Disabled = Color(0xFFBDBDBD)
val DisabledDark = Color(0xFF424242)
