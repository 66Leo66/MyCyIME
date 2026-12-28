package com.kingzcheung.xime.ui.settings

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.kingzcheung.xime.clipboard.sync.WeTypeDevices
import com.kingzcheung.xime.clipboard.sync.WeTypePairingUi
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeGroup
import com.kingzcheung.xime.settings.SettingsPreferences
import com.kingzcheung.xime.ui.i18n.Text

@Composable
fun WeTypeDevicesPanel() {
    val context = LocalContext.current
    val status by WeTypeDevices.status.collectAsState()
    val paired by WeTypeDevices.paired.collectAsState()
    val group by WeTypeDevices.group.collectAsState()
    val localName by WeTypeDevices.localDeviceName.collectAsState()
    val hasIdentity by WeTypeDevices.hasIdentity.collectAsState()
    val localUin by WeTypeDevices.localUin.collectAsState()
    val pairingUi by WeTypeDevices.pairingUi.collectAsState()
    val error by WeTypeDevices.error.collectAsState()
    val busy by WeTypeDevices.busy.collectAsState()

    fun isEnabled() = SettingsPreferences.isClipboardSyncEnabled(context) &&
        SettingsPreferences.getClipboardSyncPluginId(context) == WeTypeDevices.ID

    var enabled by remember { mutableStateOf(isEnabled()) }

    DisposableEffect(context) {
        WeTypeDevices.initialize(context)
        val prefs = SettingsPreferences.getPrefsPublic(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> enabled = isEnabled() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
            WeTypeDevices.cancelPairing()
        }
    }

    WeTypeDevicesPanelContent(
        status = status,
        paired = paired,
        group = group,
        localDeviceName = localName,
        hasIdentity = hasIdentity,
        localUin = localUin,
        enabled = enabled,
        pairingUi = pairingUi,
        error = error,
        busy = busy,
        onEnabled = { checked ->
            if (checked) SettingsPreferences.setClipboardSyncPluginId(context, WeTypeDevices.ID)
            SettingsPreferences.setClipboardSyncEnabled(context, checked)
            enabled = checked
        },
        onJoinWithCode = { code, name -> WeTypeDevices.joinWithCode(code, name) },
        onIssueCode = { name -> WeTypeDevices.startIssueCode(name) },
        onConfirmIssued = { WeTypeDevices.confirmIssuedPairing() },
        onCancelPairing = { WeTypeDevices.cancelPairing() },
        onRefresh = { WeTypeDevices.refreshDevices() },
        onTestConnection = { WeTypeDevices.testConnection() },
        onResetIdentity = { WeTypeDevices.resetIdentity() },
    )
}

@Composable
internal fun WeTypeDevicesPanelContent(
    status: String,
    paired: Boolean,
    group: WeTypeGroup?,
    localDeviceName: String,
    hasIdentity: Boolean,
    localUin: Long,
    enabled: Boolean,
    pairingUi: WeTypePairingUi,
    error: String?,
    busy: Boolean,
    onEnabled: (Boolean) -> Unit,
    onJoinWithCode: (code: String, deviceName: String) -> Unit,
    onIssueCode: (deviceName: String) -> Unit,
    onConfirmIssued: () -> Unit,
    onCancelPairing: () -> Unit,
    onRefresh: () -> Unit,
    onTestConnection: () -> Unit,
    onResetIdentity: () -> Unit,
) {
    var codeInput by remember { mutableStateOf("") }
    var deviceNameInput by remember(localDeviceName) { mutableStateOf(localDeviceName) }
    var confirmReset by remember { mutableStateOf(false) }

    SettingsSection(title = "微信输入法跨设备剪贴板", content = {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .settingsSearchAnchor("微信输入法跨设备剪贴板", bleed = 16.dp, bleedVertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(status, style = MaterialTheme.typography.titleMedium)
            Text(
                "兼容微信输入法（WeType）跨设备剪贴板（基于开源 wx-ime-sdk 协议，非腾讯官方实现），配对后请手动开启同步。开启后，复制的文字和图片将通过微信输入法服务发送到配对设备。请勿同步敏感内容。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (paired && group != null) {
                HorizontalDivider()
                group.devices.forEach { device ->
                    val isSelf = device.uin == localUin
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("wetype-device:${device.uin}"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                if (isSelf) "${device.name}（本机）" else device.name,
                                style = MaterialTheme.typography.titleSmall,
                            )
                            Text(
                                device.platformLabel,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("启用微信输入法剪贴板同步")
                        Text(
                            "自动同步复制的文字与图片（最大 16 MB）；优先 WebSocket 实时推送，断线时自动降级为低频轮询。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = enabled,
                        onCheckedChange = onEnabled,
                        modifier = Modifier.testTag("wetype-sync-switch"),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = onRefresh, enabled = !busy) { Text("刷新设备") }
                    TextButton(onClick = onTestConnection, enabled = !busy) { Text("测试连接") }
                    TextButton(onClick = { confirmReset = true }, enabled = !busy) { Text("重置配对") }
                }
            }

            when (pairingUi) {
                WeTypePairingUi.Idle -> {
                    if (!paired) {
                        if (!hasIdentity) {
                            OutlinedTextField(
                                value = deviceNameInput,
                                onValueChange = { if (it.length <= 40) deviceNameInput = it },
                                label = { Text("本机显示名称") },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("wetype-device-name"),
                            )
                        } else {
                            Text(
                                "本机名称：$localDeviceName",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedTextField(
                                value = codeInput,
                                onValueChange = { raw ->
                                    codeInput = raw.filter { it in '0'..'9' }.take(6)
                                },
                                label = { Text("输入官方 6 位配对码") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("wetype-code-input"),
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(
                                onClick = { onJoinWithCode(codeInput, deviceNameInput) },
                                enabled = !busy && codeInput.length == 6,
                                modifier = Modifier.testTag("wetype-join-button"),
                            ) {
                                Text("配对")
                            }
                        }
                        OutlinedButton(
                            onClick = { onIssueCode(deviceNameInput) },
                            enabled = !busy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("wetype-issue-button"),
                        ) {
                            Text("或者：本机生成 6 位配对码")
                        }
                        if (hasIdentity) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = onRefresh, enabled = !busy) { Text("刷新设备") }
                                TextButton(onClick = { confirmReset = true }, enabled = !busy) {
                                    Text("重置本机身份")
                                }
                            }
                        }
                    }
                }

                is WeTypePairingUi.Joining -> {
                    Text(
                        if (pairingUi.peerName != null) {
                            "配对码 ${pairingUi.code} · 等待「${pairingUi.peerName}」确认…"
                        } else {
                            "正在使用配对码 ${pairingUi.code} 加入设备组…"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(
                        onClick = onCancelPairing,
                        modifier = Modifier.testTag("wetype-cancel-pairing"),
                    ) {
                        Text("取消配对")
                    }
                }

                is WeTypePairingUi.IssuingCode -> {
                    Text("本机 6 位配对码（剩余 ${pairingUi.remainingSeconds} 秒）", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        pairingUi.code.chunked(3).joinToString(" "),
                        style = MaterialTheme.typography.headlineMedium.copy(fontFamily = FontFamily.Monospace),
                        modifier = Modifier.testTag("wetype-issued-code"),
                    )
                    if (pairingUi.pendingBindId != null && pairingUi.pendingPeerName != null) {
                        Text(
                            "设备「${pairingUi.pendingPeerName}」请求加入配对组，请确认。",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = onConfirmIssued,
                                enabled = !busy,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("wetype-confirm-pairing"),
                            ) {
                                Text("确认配对")
                            }
                            TextButton(
                                onClick = onCancelPairing,
                                modifier = Modifier.testTag("wetype-cancel-pairing"),
                            ) {
                                Text("取消")
                            }
                        }
                    } else {
                        Text(
                            "在另一台设备的微信输入法中打开「跨设备复制粘贴 → 添加设备」输入上方配对码。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(
                            onClick = onCancelPairing,
                            modifier = Modifier.testTag("wetype-cancel-pairing"),
                        ) {
                            Text("取消")
                        }
                    }
                }
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
    })

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("重置微信输入法配对身份？") },
            text = {
                Text("将清除本机保存的密钥与配对状态，并关闭微信输入法同步。由于协议限制，官方微信输入法设备列表中的旧条目需在官方应用内手动移除。")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    onResetIdentity()
                }) {
                    Text("确认重置")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("取消") }
            },
        )
    }
}
