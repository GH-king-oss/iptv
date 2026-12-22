package com.iptv.tv.theme

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * “原版 v2 超透薄纱”视觉语言（2026-12-04 用户定稿）：
 * - 面板：超透薄纱——白底 alpha 约 0.23 + 顶部柔光 + 白边，圆角 18dp
 * - 字体：全白字；次要文字浅灰
 * - 焦点：干净圆角矩形底色加亮，不画平行四边形框；亮度恢复以前的淡度
 * - 排版工整、不越线：文字先量宽再落笔，超宽自动缩小、再超宽截断加 …
 * - 行之间不画横线分隔
 * - 入场动态：菜单从左滑入淡入，卡片缩放淡入；分组切换时也有入场动效
 */
object IptvColors {
    val Cyan = Color(86, 214, 255)
    val White = Color.White
    val Muted = Color(208, 213, 219)
    val Dim = Color(170, 180, 192)
    /** 超透薄纱面板底色（alpha~58/255）。 */
    val SheerPanel = Color.White.copy(alpha = 0.23f)
    val SheerPanelSoft = Color.White.copy(alpha = 0.13f)
    val PanelBorder = Color.White.copy(alpha = 0.55f)
    val Scrim = Color.Black.copy(alpha = 0.35f)
}

/** 深色磨砂面板：半透明深底 + 顶部柔光 + 白边，比之前更遮光。 */
fun Modifier.sheerPanel(cornerDp: Int = 18): Modifier = this
    .background(
        brush = Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.12f),
                Color.Black.copy(alpha = 0.18f),
                Color.Black.copy(alpha = 0.30f),
            )
        ),
        shape = RoundedCornerShape(cornerDp.dp),
    )
    .drawBehind {
        drawRoundRect(
            color = IptvColors.PanelBorder,
            size = size,
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(cornerDp.dp.toPx()),
            style = Stroke(width = 1.dp.toPx()),
        )
    }

/**
 * 焦点高亮（2026-12-08）：不画平行四边形框，只画干净的圆角矩形底色；
 * 亮度恢复以前的淡度（白 8%，跟以前 dSlashFocus 的填充一样淡），不刺眼。
 * 只改视觉，不动按键逻辑：遥控仍按下标走。
 * alpha 可调（2026-12-10）：主菜单聚焦高亮档位，默认 8%，档位高了更亮。
 */
fun Modifier.dSlashFocus(enabled: Boolean, alpha: Float = 0.08f): Modifier = this.drawBehind {
    if (!enabled) return@drawBehind
    drawRoundRect(
        color = Color.White.copy(alpha = alpha),
        size = size,
        cornerRadius = CornerRadius(14.dp.toPx()),
    )
}

/** 菜单入场：从屏幕外滑入 + 淡入（1.2-test 600→250ms：跟手不拖沓，
 *  遥控连按时动画不再叠着排队，看着不像卡）。 */
val menuEnter = fadeIn(animationSpec = tween(250)) +
    slideInHorizontally(animationSpec = tween(250)) { -it }

/** 卡片/页面入场：缩放 + 淡入（250ms）。 */
val cardEnter = fadeIn(animationSpec = tween(250)) +
    scaleIn(animationSpec = tween(250), initialScale = 0.96f)

/** 卡片/页面退场：淡出。 */
val cardExit = fadeOut(animationSpec = tween(180))

/** 菜单后的遮罩：整块菜单区均匀铺黑，不渐变到透明，视频在后面继续播。
 * alpha = 遮罩强度（0–1），默认 0.70（亮客厅），夜间 0.45–0.55。 */
@Composable
fun MenuScrim(alpha: Float = 0.70f) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = alpha))
    )
}
