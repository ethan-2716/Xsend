package io.github.xsend.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.xsend.core.Peer
import io.github.xsend.core.TransferModels
import java.util.Locale
import kotlin.math.max

private val Ink = Color(0xFF0F172A)
private val Muted = Color(0xFF64748B)
private val Brand = Color(0xFF2563EB)
private val BrandSoft = Color(0xFFEFF6FF)
private val Line = Color(0xFFE2E8F0)
private val Canvas = Color(0xFFF8FAFC)
private val Good = Color(0xFF15803D)
private val Bad = Color(0xFFB91C1C)
private val Warn = Color(0xFFB45309)

private val XsendColors = lightColorScheme(
    primary = Brand,
    onPrimary = Color.White,
    background = Canvas,
    surface = Color.White,
    onSurface = Ink,
    outline = Line
)

class MainActivity : ComponentActivity() {
    private lateinit var controller: AndroidController

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        controller = AndroidController(this)
        controller.start()
        setContent {
            MaterialTheme(colorScheme = XsendColors) {
                Surface(modifier = Modifier.fillMaxSize(), color = Canvas) {
                    XsendApp(controller)
                }
            }
        }
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onDestroy() {
        if (isFinishing) controller.close()
        super.onDestroy()
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val uris = extractUris(intent)
        if (uris.isNotEmpty()) controller.addSharedUris(uris)
    }

    @Suppress("DEPRECATION")
    private fun extractUris(intent: Intent): List<Uri> {
        val result = mutableListOf<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.addAll(it) }
        } else if (intent.action == Intent.ACTION_SEND) {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { result.add(it) }
        }
        if (result.isEmpty()) {
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { result.add(it) }
            }
        }
        return result
    }
}

@Composable
private fun XsendApp(controller: AndroidController) {
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) controller.addPickedUris(uris)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) controller.addSafFolder(uri)
    }

    Box(Modifier.fillMaxSize().background(Canvas).safeDrawingPadding()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(top = 12.dp, bottom = 28.dp)
        ) {
            item { Header(controller) }
            item { ManualConnectCard(controller) }

            item {
                SectionTitle(
                    title = "附近设备",
                    subtitle = "同一 Wi-Fi/热点自动发现；找不到时输入电脑 IP"
                )
            }
            if (controller.peers.isEmpty()) {
                item { EmptyDevicesCard() }
            } else {
                val revision = controller.trustRevision.value
                items(controller.peers, key = { it.fingerprint }) { peer ->
                    val trusted = remember(peer.fingerprint, revision) { controller.isTrusted(peer.fingerprint) }
                    DeviceCard(controller, peer, trusted)
                }
            }

            item { SelectedFilesCard(controller, onPickFiles = { filePicker.launch(arrayOf("*/*")) }, onPickFolder = { folderPicker.launch(null) }) }

            if (controller.transfers.isNotEmpty()) {
                item { SectionTitle(title = "传输", subtitle = "历史仅保留本次运行") }
                items(controller.transfers, key = { it.transferId + ":" + it.direction.name + ":" + it.startedAtMillis }) { progress ->
                    TransferCard(progress)
                }
            }

            if (controller.receivedFiles.isNotEmpty()) {
                item { SectionTitle(title = "最近接收", subtitle = "保存在应用专属接收目录，可打开或分享") }
                item { ReceivedFilesCard(controller) }
            }

            controller.error.value?.let { message ->
                item { ErrorBanner(message, onDismiss = { controller.error.value = null }) }
            }
        }

        controller.pairingRequest.value?.let { request ->
            PairingRequestDialog(request, controller)
        }
        controller.senderPairingCode.value?.let { code ->
            SenderPairingDialog(code)
        }
    }
}

@Composable
private fun Header(controller: AndroidController) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(Brand),
            contentAlignment = Alignment.Center
        ) {
            Text("X", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Black)
        }
        Column(Modifier.weight(1f)) {
            Text("Xsend", color = Ink, fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Text(controller.status.value, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("局域网直传 · 仅可信设备 · 不上传云端", color = Muted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun ManualConnectCard(controller: AndroidController) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = controller.manualHost.value,
                onValueChange = { controller.manualHost.value = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("手动 IP") },
                placeholder = { Text("192.168.1.20") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri)
            )
            Button(onClick = { controller.connectManual() }, enabled = controller.hasNode) { Text("连接") }
        }
    }
}

@Composable
private fun SectionTitle(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text(title, color = Ink, fontSize = 17.sp, fontWeight = FontWeight.Bold)
        Text(subtitle, color = Muted, fontSize = 12.sp)
    }
}

@Composable
private fun EmptyDevicesCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text("还没有发现设备", color = Ink, fontWeight = FontWeight.Medium)
            Text("让电脑也打开 Xsend；如果仍看不到，在上方输入电脑 IP。", color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun DeviceCard(controller: AndroidController, peer: Peer, trusted: Boolean) {
    val canSend = trusted && controller.selectedFiles.isNotEmpty() && !controller.busy.value && !controller.scanning.value
    Card(
        modifier = Modifier.fillMaxWidth().border(1.dp, if (trusted) Color(0xFFBFDBFE) else Line, RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = if (trusted) BrandSoft else Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(peer.name, color = Ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${peer.host}:${peer.port} · ${peer.shortId()}", color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Pill(if (trusted) "已信任" else "未配对", if (trusted) Good else Warn, if (trusted) Color(0xFFDCFCE7) else Color(0xFFFEF3C7))
            }
            if (trusted) {
                Button(onClick = { controller.sendTo(peer) }, enabled = canSend, modifier = Modifier.fillMaxWidth()) {
                    Text(if (controller.busy.value) "发送中…" else "发送到这台设备")
                }
            } else {
                OutlinedButton(
                    onClick = { controller.pair(peer) },
                    enabled = controller.senderPairingCode.value == null,
                    modifier = Modifier.fillMaxWidth()
                ) { Text("配对这台设备") }
            }
        }
    }
}

@Composable
private fun SelectedFilesCard(controller: AndroidController, onPickFiles: () -> Unit, onPickFolder: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("待发送", color = Ink, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(controller.selectedSummary.value, color = if (controller.selectedFiles.isEmpty()) Muted else Brand, fontSize = 12.sp)
                }
                if (controller.scanning.value) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                if (controller.selectedFiles.isNotEmpty()) {
                    TextButton(onClick = { controller.clearSelection() }, enabled = !controller.busy.value && !controller.scanning.value) {
                        Text("清空")
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = onPickFiles,
                    enabled = !controller.busy.value && !controller.scanning.value,
                    modifier = Modifier.weight(1f)
                ) { Text("添加文件") }
                OutlinedButton(
                    onClick = onPickFolder,
                    enabled = !controller.busy.value && !controller.scanning.value,
                    modifier = Modifier.weight(1f)
                ) { Text("添加文件夹") }
            }
            if (controller.selectedFiles.isEmpty()) {
                Text("可从其他 App 分享文件到 Xsend，或在这里选择文件/文件夹。", color = Muted, fontSize = 12.sp)
            } else {
                HorizontalDivider(color = Line)
                controller.selectedFiles.take(20).forEach { file ->
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(6.dp).clip(RoundedCornerShape(50)).background(Brand))
                        Text(file.relativePath, color = Ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(formatBytes(file.size), color = Muted, fontSize = 11.sp)
                    }
                }
                if (controller.selectedFiles.size > 20) {
                    Text("还有 ${controller.selectedFiles.size - 20} 个文件未展开", color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun TransferCard(progress: TransferModels.TransferProgress) {
    val fraction = if (progress.totalBytes > 0) {
        (progress.transferredBytes.toDouble() / progress.totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
    } else if (progress.status == TransferModels.Status.COMPLETED) 1f else 0f
    val elapsed = max(1L, (progress.updatedAtMillis - progress.startedAtMillis) / 1000L)
    val speed = if (progress.status == TransferModels.Status.RUNNING) progress.transferredBytes / elapsed else 0L
    val color = when (progress.status) {
        TransferModels.Status.COMPLETED -> Good
        TransferModels.Status.FAILED, TransferModels.Status.CANCELLED -> Bad
        else -> Brand
    }
    val direction = if (progress.direction == TransferModels.Direction.SEND) "发送给" else "接收自"
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$direction ${progress.peerName}", color = Ink, fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.weight(1f))
                Text(progress.status.name, color = color, fontWeight = FontWeight.Bold, fontSize = 11.sp)
            }
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
                color = color,
                trackColor = Color(0xFFE2E8F0)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${formatBytes(progress.transferredBytes)} / ${formatBytes(progress.totalBytes)}", color = Muted, fontSize = 11.sp)
                if (speed > 0) Text("${formatBytes(speed)}/s", color = Muted, fontSize = 11.sp)
                if (progress.currentFile.isNotEmpty()) {
                    Text(progress.currentFile, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                }
            }
            if (progress.message.isNotEmpty()) {
                Text(progress.message, color = if (progress.status == TransferModels.Status.FAILED) Bad else Muted, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun ReceivedFilesCard(controller: AndroidController) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(13.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            controller.receivedFiles.take(12).forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(item.name, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(item.path, color = Muted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { controller.openReceived(item) }) { Text("打开") }
                    TextButton(onClick = { controller.shareReceived(item) }) { Text("分享") }
                }
            }
            if (controller.receivedFiles.size > 12) {
                Text("还有 ${controller.receivedFiles.size - 12} 个已接收文件，可在应用接收目录中找到。", color = Muted, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun PairingRequestDialog(request: AndroidPairingUi, controller: AndroidController) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text("配对请求") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("“${request.peer.name}” 请求与本机配对。")
                Text("请确认对方屏幕上显示的是下面这组数字：", fontSize = 13.sp, color = Muted)
                CodeBlock(request.code)
                Text("只有两台设备上的验证码完全一致时才确认。配对后对方可直接向本机发送文件。", fontSize = 12.sp, color = Muted)
            }
        },
        confirmButton = { Button(onClick = { controller.answerPairing(true) }) { Text("一致，确认配对") } },
        dismissButton = { TextButton(onClick = { controller.answerPairing(false) }) { Text("拒绝") } }
    )
}

@Composable
private fun SenderPairingDialog(code: String) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text("等待接收端确认") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("请让接收端查看并确认屏幕上的验证码。")
                CodeBlock(code)
                Text("只有两台设备上显示的数字一致时，才让对方点击确认。", fontSize = 12.sp, color = Muted)
            }
        },
        confirmButton = { }
    )
}

@Composable
private fun CodeBlock(code: String) {
    Box(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(BrandSoft).padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(code, color = Brand, fontSize = 30.sp, fontWeight = FontWeight.Black, letterSpacing = 7.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun Pill(text: String, foreground: Color, background: Color) {
    Box(
        modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(background).padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(text, color = foreground, fontSize = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFFEF2F2)).border(1.dp, Color(0xFFFECACA), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(message, color = Bad, fontSize = 13.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss) { Text("关闭") }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var index = -1
    while (value >= 1024.0 && index < units.lastIndex) {
        value /= 1024.0
        index++
    }
    return String.format(Locale.ROOT, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[index])
}
