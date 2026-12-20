package io.github.xsend.desktop

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import io.github.xsend.core.Peer
import io.github.xsend.core.TransferModels
import java.awt.Dimension
import java.awt.datatransfer.DataFlavor
import java.io.File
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

fun main() = application {
    val controller = remember { DesktopController() }
    DisposableEffect(Unit) {
        controller.start()
        onDispose { controller.close() }
    }
    Window(
        onCloseRequest = {
            controller.close()
            exitApplication()
        },
        title = "Xsend",
        state = rememberWindowState(width = 1120.dp, height = 780.dp)
    ) {
        DisposableEffect(controller) {
            window.minimumSize = Dimension(980, 680)
            onDispose { }
        }
        MaterialTheme(colorScheme = XsendColors) {
            Surface(Modifier.fillMaxSize(), color = Canvas) {
                App(controller)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalComposeUiApi::class)
@Composable
private fun App(controller: DesktopController) {
    val dropTarget = remember(controller) {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                return try {
                    val transferable = event.awtTransferable
                    if (!transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) return false
                    val data = transferable.getTransferData(DataFlavor.javaFileListFlavor)
                    val files = (data as? List<*>)?.filterIsInstance<File>() ?: return false
                    if (files.isEmpty()) return false
                    controller.addInputs(files)
                    true
                } catch (_: Exception) {
                    false
                }
            }
        }
    }
    Column(
        modifier = Modifier.fillMaxSize().dragAndDropTarget(
            shouldStartDragAndDrop = { event ->
                try {
                    event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)
                } catch (_: Exception) {
                    false
                }
            },
            target = dropTarget
        ).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Header(controller)
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            DevicesPanel(controller, Modifier.width(360.dp).fillMaxHeight())
            SendPanel(controller, Modifier.weight(1f).fillMaxHeight())
        }
        if (controller.transfers.isNotEmpty()) {
            TransfersPanel(controller, Modifier.fillMaxWidth().heightIn(max = 228.dp))
        }
        controller.error.value?.let { message ->
            ErrorBanner(message, onDismiss = { controller.error.value = null })
        }
    }

    controller.pairingRequest.value?.let { request ->
        PairingRequestDialog(request, controller)
    }
    controller.senderPairingCode.value?.let { code ->
        SenderPairingDialog(code)
    }
}

@Composable
private fun Header(controller: DesktopController) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(Brand),
            contentAlignment = Alignment.Center
        ) {
            Text("X", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Black)
        }
        Column(Modifier.weight(1f)) {
            Text("Xsend", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Ink)
            Text(
                "局域网直传 · 不上传云端 · 仅可信设备",
                fontSize = 13.sp,
                color = Muted
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            val node = controller.node
            Text(
                if (node != null) "本机：${node.deviceName} · ${node.shortId}" else "无法读取本机身份",
                color = Ink,
                fontWeight = FontWeight.Medium,
                fontSize = 13.sp
            )
            Text(controller.status.value, color = Muted, fontSize = 12.sp)
        }
        OutlinedButton(onClick = { controller.openReceiveFolder() }) {
            Text("打开接收目录")
        }
    }
}

@Composable
private fun DevicesPanel(controller: DesktopController, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("附近设备", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("同一子网自动发现；找不到时手动输入 IP", fontSize = 12.sp, color = Muted)
                }
                val count = controller.peers.size
                Text("$count", color = Brand, fontWeight = FontWeight.Bold)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = controller.manualHost.value,
                    onValueChange = { controller.manualHost.value = it },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("手动 IP") },
                    placeholder = { Text("192.168.1.20") }
                )
                Button(
                    onClick = { controller.connectManual() },
                    enabled = controller.hasNode
                ) { Text("连接") }
            }
            HorizontalDivider(color = Line)
            if (controller.peers.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("还没有发现设备", color = Ink, fontWeight = FontWeight.Medium)
                        Text(
                            "请确认两台设备连接到同一 Wi-Fi/热点，\n或者输入对方的 IPv4 地址。",
                            color = Muted,
                            fontSize = 13.sp
                        )
                    }
                }
            } else {
                val revision = controller.trustRevision.value
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(controller.peers, key = { it.fingerprint }) { peer ->
                        val trusted = remember(peer.fingerprint, revision) {
                            controller.isTrusted(peer.fingerprint)
                        }
                        DeviceRow(controller, peer, trusted)
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(controller: DesktopController, peer: Peer, trusted: Boolean) {
    val canSend = trusted && controller.selectedFiles.isNotEmpty() && !controller.busy.value && !controller.scanning.value
    Column(
        modifier = Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (trusted) BrandSoft else Color(0xFFF8FAFC))
            .border(1.dp, if (trusted) Color(0xFFBFDBFE) else Line, RoundedCornerShape(14.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(peer.name, fontWeight = FontWeight.SemiBold, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${peer.host}:${peer.port} · ${peer.shortId()}", fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (trusted) {
                Pill("已信任", Good, Color(0xFFDCFCE7))
            } else {
                Pill("未配对", Warn, Color(0xFFFEF3C7))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            if (trusted) {
                Button(
                    onClick = { controller.sendTo(peer) },
                    enabled = canSend,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (controller.busy.value) "发送中…" else "发送到这台设备")
                }
            } else {
                OutlinedButton(
                    onClick = { controller.pair(peer) },
                    enabled = controller.senderPairingCode.value == null,
                    modifier = Modifier.weight(1f)
                ) { Text("配对这台设备") }
            }
        }
    }
}

@Composable
private fun SendPanel(controller: DesktopController, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("发送", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = Ink)
                    Text("一次任务可包含多个文件和文件夹，接收端自动校验", fontSize = 12.sp, color = Muted)
                }
                if (controller.selectedFiles.isNotEmpty()) {
                    TextButton(onClick = { controller.clearSelection() }, enabled = !controller.busy.value) {
                        Text("清空")
                    }
                }
            }
            Box(
                modifier = Modifier.fillMaxWidth().height(96.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(Color(0xFFF8FAFC))
                    .border(1.dp, Color(0xFFCBD5E1), RoundedCornerShape(15.dp))
                    .padding(14.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("把文件或文件夹拖到窗口里的任意位置", fontWeight = FontWeight.SemiBold, color = Ink)
                    Text("也可以使用下面的按钮选择；不会上传到互联网", fontSize = 12.sp, color = Muted)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { controller.pickFiles() }, enabled = !controller.busy.value && !controller.scanning.value) {
                    Text("添加文件")
                }
                OutlinedButton(onClick = { controller.pickFolder() }, enabled = !controller.busy.value && !controller.scanning.value) {
                    Text("添加文件夹")
                }
                if (controller.scanning.value) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text("正在读取文件…", fontSize = 12.sp, color = Muted)
                }
                Spacer(Modifier.weight(1f))
                Text(controller.selectedSummary.value, fontSize = 12.sp, color = if (controller.selectedFiles.isEmpty()) Muted else Brand, fontWeight = FontWeight.Medium)
            }
            HorizontalDivider(color = Line)
            if (controller.selectedFiles.isEmpty()) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text("选择文件后，在左侧选择一台已信任设备发送", color = Muted, fontSize = 13.sp)
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(controller.selectedFiles, key = { it.relativePath }) { file ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(Modifier.size(7.dp).clip(RoundedCornerShape(50)).background(Brand))
                            Column(Modifier.weight(1f)) {
                                Text(file.relativePath, color = Ink, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(formatBytes(file.size), color = Muted, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TransfersPanel(controller: DesktopController, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("传输", fontWeight = FontWeight.Bold, color = Ink, fontSize = 16.sp)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(controller.transfers, key = { it.transferId + ":" + it.direction.name + ":" + it.startedAtMillis }) { progress ->
                    TransferRow(progress)
                }
            }
        }
    }
}

@Composable
private fun TransferRow(progress: TransferModels.TransferProgress) {
    val fraction = if (progress.totalBytes > 0) {
        (progress.transferredBytes.toDouble() / progress.totalBytes.toDouble()).coerceIn(0.0, 1.0).toFloat()
    } else if (progress.status == TransferModels.Status.COMPLETED) 1f else 0f
    val elapsedSeconds = max(1L, (progress.updatedAtMillis - progress.startedAtMillis) / 1000L)
    val speed = if (progress.status == TransferModels.Status.RUNNING) progress.transferredBytes / elapsedSeconds else 0L
    val direction = if (progress.direction == TransferModels.Direction.SEND) "发送给" else "接收自"
    val color = when (progress.status) {
        TransferModels.Status.COMPLETED -> Good
        TransferModels.Status.FAILED, TransferModels.Status.CANCELLED -> Bad
        else -> Brand
    }
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("$direction ${progress.peerName}", color = Ink, fontWeight = FontWeight.Medium, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(progress.status.name, color = color, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        LinearProgressIndicator(
            progress = { fraction },
            modifier = Modifier.fillMaxWidth().height(7.dp).clip(RoundedCornerShape(99.dp)),
            color = color,
            trackColor = Color(0xFFE2E8F0)
        )
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${formatBytes(progress.transferredBytes)} / ${formatBytes(progress.totalBytes)}", fontSize = 11.sp, color = Muted)
            if (speed > 0) Text("${formatBytes(speed)}/s", fontSize = 11.sp, color = Muted)
            if (progress.currentFile.isNotEmpty()) {
                Text(progress.currentFile, fontSize = 11.sp, color = Muted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
            if (progress.message.isNotEmpty()) {
                Text(progress.message, fontSize = 11.sp, color = if (progress.status == TransferModels.Status.FAILED) Bad else Muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PairingRequestDialog(request: PairingUi, controller: DesktopController) {
    AlertDialog(
        onDismissRequest = { },
        title = { Text("配对请求") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("“${request.peer.name}” 请求与本机配对。")
                Text("请确认对方屏幕上显示的是下面这组数字：", fontSize = 13.sp, color = Muted)
                CodeBlock(request.code)
                Text("只有两台设备上的验证码完全一致时才确认。配对后对方可以直接向本机发送文件。", fontSize = 12.sp, color = Muted)
            }
        },
        confirmButton = {
            Button(onClick = { controller.answerPairing(true) }) { Text("验证码一致，确认配对") }
        },
        dismissButton = {
            TextButton(onClick = { controller.answerPairing(false) }) { Text("拒绝") }
        }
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
        Text(code, fontSize = 32.sp, fontWeight = FontWeight.Black, letterSpacing = 8.sp, fontFamily = FontFamily.Monospace, color = Brand)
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
