package com.lorelog

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/*
 * 디자인 토큰. 데스크톱(desktop/shell/ui/app.css)과 이름과 값이 같다. 색을 바꿀 때는 두 곳을 함께 바꾼다.
 * 화면은 색상 값을 직접 쓰지 않고 [Lore] 로 읽는다. 폰 배경색(동적 색)은 따르지 않는다.
 * 본문·보조 글자는 라이트·다크 모두 배경과 묶음 배경 위에서 대비 4.5:1 이상이다.
 */
private val Light = lightColorScheme(
    primary = Color(0xFF1D4FD7), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDFE7FB), onPrimaryContainer = Color(0xFF12307F),
    secondary = Color(0xFF5A5F66), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF3F4F2), onSecondaryContainer = Color(0xFF16181C),
    background = Color(0xFFFFFFFF), onBackground = Color(0xFF16181C),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF16181C),
    surfaceVariant = Color(0xFFF3F4F2), onSurfaceVariant = Color(0xFF5A5F66),
    surfaceContainerHighest = Color(0xFFF3F4F2), surfaceContainerHigh = Color(0xFFF3F4F2), surfaceContainer = Color(0xFFF3F4F2),
    outline = Color(0xFF7B8087), outlineVariant = Color(0xFFD9DBD6),
    error = Color(0xFFB3261E), onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFDECEA), onErrorContainer = Color(0xFF16181C),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF8FB0FF), onPrimary = Color(0xFF0C1530),
    primaryContainer = Color(0xFF22315A), onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFA9B0BA), onSecondary = Color(0xFF121417),
    secondaryContainer = Color(0xFF1D2024), onSecondaryContainer = Color(0xFFECEEF1),
    background = Color(0xFF121417), onBackground = Color(0xFFECEEF1),
    surface = Color(0xFF121417), onSurface = Color(0xFFECEEF1),
    surfaceVariant = Color(0xFF1D2024), onSurfaceVariant = Color(0xFFA9B0BA),
    surfaceContainerHighest = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF1D2024), surfaceContainer = Color(0xFF1D2024),
    outline = Color(0xFF7D8590), outlineVariant = Color(0xFF343941),
    error = Color(0xFFFFB4A9), onError = Color(0xFF3A1D1B),
    errorContainer = Color(0xFF3A1D1B), onErrorContainer = Color(0xFFECEEF1),
)

/** 기록 종류의 색. 타임라인에서 종류를 구분하는 데만 쓴다(아이콘과 제목이 함께 있어 색만으로 구분하지 않는다). */
@Immutable
internal data class KindColors(val voice: Color, val call: Color, val app: Color, val place: Color, val notification: Color)

private val LightKinds = KindColors(
    voice = Color(0xFF1D4FD7), call = Color(0xFF0B7A5B), app = Color(0xFF6B5B00), place = Color(0xFFA03E12), notification = Color(0xFF8A2C6B),
)
private val DarkKinds = KindColors(
    voice = Color(0xFF8FB0FF), call = Color(0xFF63D2AE), app = Color(0xFFD9C24A), place = Color(0xFFFFB08A), notification = Color(0xFFF0A3D3),
)
private val LocalKinds = staticCompositionLocalOf { LightKinds }

/** 토큰을 읽는 곳. 색은 지금 테마(라이트·다크)의 값이다. */
internal object Lore {
    val colors: ColorScheme @Composable @ReadOnlyComposable get() = MaterialTheme.colorScheme
    val kinds: KindColors @Composable @ReadOnlyComposable get() = LocalKinds.current
    /** 화면 배경 */
    val ground: Color @Composable @ReadOnlyComposable get() = colors.background
    /** 묶음 배경 */
    val card: Color @Composable @ReadOnlyComposable get() = colors.surfaceVariant
    val line: Color @Composable @ReadOnlyComposable get() = colors.outlineVariant
    /** 체크 칸처럼 누를 수 있는 것의 테두리(배경과 3:1 이상) */
    val edge: Color @Composable @ReadOnlyComposable get() = colors.outline
    val ink: Color @Composable @ReadOnlyComposable get() = colors.onBackground
    val sub: Color @Composable @ReadOnlyComposable get() = colors.onSurfaceVariant
    val accent: Color @Composable @ReadOnlyComposable get() = colors.primary
    val onAccent: Color @Composable @ReadOnlyComposable get() = colors.onPrimary
    /** 고른 문장의 배경 */
    val picked: Color @Composable @ReadOnlyComposable get() = colors.primaryContainer
    /** 수집 중단·오류·지난 기한 */
    val danger: Color @Composable @ReadOnlyComposable get() = colors.error

    /** 글자 크기: 제목 22, 소제목 17, 본문 16, 보조 14, 라벨 12 */
    val title = 22.sp
    val section = 17.sp
    val body = 16.sp
    val small = 14.sp
    val label = 12.sp

    val radius = 12.dp
    /** 누를 수 있는 것의 최소 크기 */
    val touch = 48.dp

    val font = FontFamily(
        Font(R.font.pretendard_regular, FontWeight.Normal),
        Font(R.font.pretendard_semibold, FontWeight.SemiBold),
    )
}

private val LoreShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
)

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal) =
    TextStyle(fontFamily = Lore.font, fontSize = size.sp, lineHeight = line.sp, fontWeight = weight)

private val LoreTypography = Typography(
    headlineSmall = style(22, 30, FontWeight.SemiBold),
    titleLarge = style(22, 30, FontWeight.SemiBold),
    titleMedium = style(17, 24, FontWeight.SemiBold),
    titleSmall = style(16, 24, FontWeight.SemiBold),
    bodyLarge = style(16, 24),
    bodyMedium = style(16, 24),
    bodySmall = style(14, 20),
    labelLarge = style(14, 20, FontWeight.SemiBold),
    labelMedium = style(14, 20),
    labelSmall = style(12, 16),
)

/** 앱의 테마. 라이트·다크는 기기 설정을 따른다. */
@Composable
internal fun LoreTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    CompositionLocalProvider(LocalKinds provides if (dark) DarkKinds else LightKinds) {
        MaterialTheme(colorScheme = if (dark) Dark else Light, shapes = LoreShapes, typography = LoreTypography, content = content)
    }
}
