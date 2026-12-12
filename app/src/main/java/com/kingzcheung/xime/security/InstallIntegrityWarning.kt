package com.kingzcheung.xime.security

import androidx.compose.material3.AlertDialog
import com.kingzcheung.xime.ui.i18n.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Shown only for release builds signed outside the MyCyIME signing lineage. */
@Composable
fun InstallIntegrityWarning() {
    val context = LocalContext.current.applicationContext
    val result by produceState<InstallIntegrity.Result?>(null) {
        value = withContext(Dispatchers.IO) { InstallIntegrity.check(context) }
    }
    var dismissed by rememberSaveable { mutableStateOf(false) }
    if (result != InstallIntegrity.Result.FOREIGN || dismissed) return
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = { dismissed = true },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("MyCyIME 签名不匹配") },
        text = { Text("当前安装包的签名与 MyCyIME 发布版本不同。输入法可以读取输入内容，请确认来源可信。") },
        confirmButton = {
            TextButton(onClick = {
                dismissed = true
                runCatching { uriHandler.openUri(InstallIntegrity.DOWNLOAD_URL) }
            }) { Text("查看 MyCyIME 发布页") }
        },
        dismissButton = {
            TextButton(onClick = { dismissed = true }) { Text("知道了") }
        },
    )
}
