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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * “原版 v2 超透薄纱”视觉语言（2026-12-04 用户定稿）：
 * - 面板：超透薄纱——白底 alpha 约 0.23 + 顶部柔光 + 白边，圆角 18dp
 * - 字体：全白字；次要文字浅灰
 * - 焦点：D 斜杠——斜切平行四边形框，白边上下 + 细青边左右（两条黑色斜杆已去掉）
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

/** 超透薄纱面板：半透明底 + 顶部柔光 + 白边。 */
fun Modifier.sheerPanel(cornerDp: Int = 18): Modifier = this
    .background(
        brush = Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.30f),
                IptvColors.SheerPanel,
                Color.Black.copy(alpha = 0.10f),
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
 * D 斜杠焦点框：斜切平行四边形；上下边白、左右边细青；外层一圈青色微光。
 * 斜切量 14dp，与定稿视频一致。
 */
fun Modifier.dSlashFocus(enabled: Boolean): Modifier = this.drawBehind {
    if (!enabled) return@drawBehind
    val skew = 14.dp.toPx()
    val w = size.width
    val h = size.height
    // 外层微光
    val glow = Path().apply {
        moveTo(-skew - 4f, -4f); lineTo(w - 4f, -4f); lineTo(w + skew + 4f, h + 4f); lineTo(4f, h + 4f); close()
    }
    drawPath(glow, color = IptvColors.Cyan.copy(alpha = 0.25f), style = Stroke(width = 6.dp.toPx()))
    val frame = Path().apply {
        moveTo(-skew, 0f); lineTo(w, 0f); lineTo(w + skew, h); lineTo(0f, h); close()
    }
    // 上下白边
    drawLine(IptvColors.White, Offset(-skew + 2f, 0f), Offset(w - 2f, 0f), strokeWidth = 2.5.dp.toPx())
    drawLine(IptvColors.White, Offset(2f, h), Offset(w + skew - 2f, h), strokeWidth = 2.5.dp.toPx())
    // 左右细青边
    drawLine(IptvColors.Cyan, Offset(-skew, 0f), Offset(0f, h), strokeWidth = 1.5.dp.toPx())
    drawLine(IptvColors.Cyan, Offset(w, 0f), Offset(w + skew, h), strokeWidth = 1.5.dp.toPx())
    drawPath(frame, color = Color.White.copy(alpha = 0.08f))
}

/** 菜单入场：从屏幕外整个滑入 + 淡入（350ms，看得见又不拖沓）。 */
val menuEnter = fadeIn(animationSpec = tween(600)) +
    slideInHorizontally(animationSpec = tween(600)) { -it }

/** 卡片/页面入场：缩放 + 淡入（250ms）。 */
val cardEnter = fadeIn(animationSpec = tween(250)) +
    scaleIn(animationSpec = tween(250), initialScale = 0.96f)

/** 卡片/页面退场：淡出。 */
val cardExit = fadeOut(animationSpec = tween(180))

/** 菜单后的暗角：视频在后面继续播，左侧菜单区压暗一点保证白字可读。
 * alpha = 遮罩强度（0–1），默认 0.70（亮客厅），夜间 0.45–0.55。 */
@Composable
fun MenuScrim(alpha: Float = 0.70f) {
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.horizontalGradient(
                    listOf(Color.Black.copy(alpha = alpha), Color.Transparent),
                    endX = 900f,
                )
            )
    )
}
