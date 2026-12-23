package app.iduanju.ui.components

import android.widget.ImageView
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.iduanju.R

/**
 * 软件 logo（启动图标）。
 * ic_launcher 在 API 26+ 是 adaptive-icon XML，Compose painterResource 加载它会直接抛异常闪退
 * （build 166 MV 全屏/电视版首页即因此崩），必须用原生 ImageView 加载。
 */
@Composable
fun AppLogoImage(modifier: Modifier = Modifier) {
    AndroidView(
        factory = { ctx ->
            ImageView(ctx).apply {
                setImageResource(R.mipmap.ic_launcher)
                scaleType = ImageView.ScaleType.CENTER_CROP
                contentDescription = "X短剧"
            }
        },
        modifier = modifier,
    )
}
