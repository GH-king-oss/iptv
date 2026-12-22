package com.iptv.tv.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.iptv.tv.theme.IptvColors
import com.iptv.tv.util.fmtClock
import com.iptv.tv.util.fmtDateLabel

/**
 * 时钟叶子（1.2-test 时钟隔离）：nowMillis 的收集只发生在这个小组件里，
 * 每秒一跳只重组这一行日期+时钟，不再唤醒菜单/设置整棵树重组。
 * 父组件只传 modifier/字号，自身不再 collect nowMillis。
 */
@Composable
fun MenuClock(
    vm: IptvViewModel,
    modifier: Modifier = Modifier,
    dateFontSize: TextUnit = 20.sp,
    clockFontSize: TextUnit = 26.sp,
    showDate: Boolean = true,
) {
    val nowMillis by vm.nowMillis.collectAsState()
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (showDate) {
            Text(text = fmtDateLabel(nowMillis), color = IptvColors.Muted, fontSize = dateFontSize)
            Spacer(Modifier.width(12.dp))
        }
        Text(text = fmtClock(nowMillis), color = Color.White, fontSize = clockFontSize)
    }
}
