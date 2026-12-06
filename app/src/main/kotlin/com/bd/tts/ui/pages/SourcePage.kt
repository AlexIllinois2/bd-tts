package com.bd.tts.ui.pages

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.bd.tts.resident.ResidentKeeper
import com.bd.tts.ui.SwitchRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.bd.tts.ui.ActionButton
import com.bd.tts.ui.Actions
import com.bd.tts.ui.DropdownRow
import com.bd.tts.ui.GroupCard
import com.bd.tts.ui.SectionLabel
import com.bd.tts.util.Prefs

@Composable
fun SourcePage(refresh: Int, toast: (String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs.get(ctx) }
    var voice by remember(refresh) { mutableStateOf(prefs.voice()) }
    var voices by remember(refresh) { mutableStateOf(listOf(voice)) }
    var pickerOpen by remember { mutableStateOf(false) }
    var resident by remember(refresh) { mutableStateOf(prefs.residentEnabled()) }
    var batteryIgnored by remember(refresh) {
        mutableStateOf((ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
            .isIgnoringBatteryOptimizations(ctx.packageName))
    }

    // 进页面就枚举语音包里的音色，否则下拉只有当前一项，用户根本没法切换。
    LaunchedEffect(refresh) {
        Actions.listVoices(ctx) { list, _ ->
            if (list.isNotEmpty()) voices = (list + voice)
                .filterNot { it.equals("BV001", ignoreCase = true) }
                .distinct().ifEmpty { listOf(voice) }
        }
    }

    val treeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        Actions.verifyVoicePackage(ctx, uri.toString()) { ok, msg ->
            if (ok) Actions.invalidate(ctx)
            toast(msg)
        }
    }
    val zipLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            ctx.contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        Actions.verifyVoicePackage(ctx, uri.toString()) { ok, msg ->
            if (ok) Actions.invalidate(ctx)
            toast(msg)
        }
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {

        item {
            SectionLabel("语音包")
            GroupCard {
                // 只保留一个入口，点开弹窗再选 zip / 文件夹。
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                    ActionButton("选择语音包", Icons.Default.Edit,
                        { pickerOpen = true }, Modifier.fillMaxWidth())
                }
            }
        }

        item {
            SectionLabel("音色")
            GroupCard {
                DropdownRow(Icons.Default.Settings, "当前音色",
                    "切换后下次合成生效",
                    voices, voice, onSelect = {
                        voice = it; prefs.voice(it); Actions.invalidate(ctx)
                        toast("音色=$it · 下次合成按新音色重启引擎")
                    })
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
                    ActionButton("刷新音色列表", Icons.Default.Refresh, {
                        Actions.listVoices(ctx) { list, err ->
                            if (list.isNotEmpty()) { voices = list; toast("找到 ${list.size} 个音色") }
                            else toast("没枚举到音色：$err")
                        }
                    }, Modifier.fillMaxWidth())
                }
            }
        }

        item {
            SectionLabel("常驻")
            GroupCard {
                SwitchRow(
                    icon = Icons.Default.Settings,
                    title = "服务常驻",
                    subtitle = "开机自启 · 引擎支持环境 / 引擎 / 注音前端常驻（默认开）",
                    checked = resident,
                    onCheckedChange = { on ->
                        resident = on
                        prefs.residentEnabled(on)
                        ResidentKeeper.sync(ctx)
                        toast(if (on) "已开启：环境 / 引擎 / 注音前端保持就绪" else "已关闭常驻")
                    }
                )
                if (resident && !batteryIgnored) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        TextButton(onClick = {
                            try {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                                        .setData(Uri.parse("package:${ctx.packageName}"))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            } catch (_: Exception) { toast("当前系统不支持直达电池优化设置") }
                        }) { Text("加入电池优化白名单") }
                    }
                }
            }
        }

        item {
            SectionLabel("快捷设置")
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("系统 TTS", Icons.Default.Settings,
                    { Actions.openSystemTts(ctx) }, Modifier.fillMaxWidth())
            }
        }

        item { Spacer(Modifier.height(24.dp)) }
    }

    if (pickerOpen) {
        AlertDialog(
            onDismissRequest = { pickerOpen = false },
            title = { Text("选择语音包类型") },
            text = {
                Column {
                    Text("zip 文件：选择语音包 zip；文件夹：选择解压好的语音包目录。")
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = {
                        pickerOpen = false
                        zipLauncher.launch(arrayOf("application/zip", "*/*"))
                    }) { Text("zip 文件") }
                    TextButton(onClick = {
                        pickerOpen = false
                        treeLauncher.launch(null)
                    }) { Text("文件夹") }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickerOpen = false }) { Text("取消") }
            }
        )
    }
}
