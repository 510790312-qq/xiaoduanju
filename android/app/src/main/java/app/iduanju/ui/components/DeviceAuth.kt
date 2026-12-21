package app.iduanju.ui.components

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/**
 * 设备身份验证（U15；从 `HomeScreen.requireDeviceAuth` 的文件夹锁抽出来共用）。
 *
 * 实现方式：`KeyguardManager.createConfirmDeviceCredentialIntent`（系统锁屏验证），
 * 而不是 `BiometricPrompt`，理由有三：
 * 1. 与 iOS `.deviceOwnerAuthentication` 同语义——生物识别（指纹 / 面容）优先，
 *    未录入生物识别时自动回落到锁屏密码 / 图案 / PIN，一次调用全覆盖；
 *    只用 `BiometricPrompt` 反而要另接 `DEVICE_CREDENTIAL` 才能回落密码。
 * 2. 零新依赖：`androidx.biometric` 不在工程依赖里；Keyguard 是框架 API，
 *    文件夹锁已在用同一套代码，行为已被验证过。
 * 3. 未设锁屏密码的设备上 `createConfirmDeviceCredentialIntent` 返回 null，
 *    此时与 iOS `passcodeNotSet` 时跳过验证一致：直接通过并通过
 *    `onUnavailable` 告诉调用方（调用方自行决定提示文案）。
 *
 * 用法：`val deviceAuth = rememberDeviceAuth(onUnavailable = { toast = it }, onFailed = { toast = "身份验证未通过" })`，
 * 再 `deviceAuth("解锁隐藏片源", "请验证指纹、面容或锁屏密码", { … })`。
 */
@Composable
fun rememberDeviceAuth(
    onUnavailable: (String) -> Unit = {},
    onFailed: () -> Unit = {},
): (title: String, desc: String, onVerified: () -> Unit) -> Unit {
    val ctx = LocalContext.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    val credentialLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val action = pendingAction
        pendingAction = null
        if (result.resultCode == Activity.RESULT_OK) {
            action?.invoke()
        } else {
            onFailed()
        }
    }
    return { title, desc, onVerified ->
        val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        @Suppress("DEPRECATION")
        val intent = if (km?.isDeviceSecure == true) {
            km.createConfirmDeviceCredentialIntent(title, desc)
        } else {
            null
        }
        if (intent != null) {
            pendingAction = onVerified
            credentialLauncher.launch(intent)
        } else {
            onUnavailable("设备未设置锁屏密码，已直接通过验证")
            onVerified()
        }
    }
}
