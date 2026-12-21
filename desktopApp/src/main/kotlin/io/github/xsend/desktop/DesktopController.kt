package io.github.xsend.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.xsend.core.LocalFiles
import io.github.xsend.core.Peer
import io.github.xsend.core.SourceFile
import io.github.xsend.core.TransferModels
import io.github.xsend.core.XsendConfig
import io.github.xsend.core.XsendException
import io.github.xsend.core.XsendListener
import io.github.xsend.core.XsendNode
import io.github.xsend.core.web.WebEntrySnapshot
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.Desktop
import java.io.File
import java.nio.file.Path
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

data class PairingUi(val requestId: String, val peer: Peer, val code: String)

class DesktopController {
    private var nodeOrNull: XsendNode? = null
    val peers = mutableStateListOf<Peer>()
    val transfers = mutableStateListOf<TransferModels.TransferProgress>()
    val selectedFiles = mutableStateListOf<SourceFile>()
    val pairingRequest = mutableStateOf<PairingUi?>(null)
    val senderPairingCode = mutableStateOf<String?>(null)
    val manualHost = mutableStateOf("")
    val status = mutableStateOf("正在启动…")
    val error = mutableStateOf<String?>(null)
    val scanning = mutableStateOf(false)
    val busy = mutableStateOf(false)
    val trustRevision = mutableStateOf(0)
    val selectedSummary = mutableStateOf("尚未选择文件")
    val webSnapshot = mutableStateOf<WebEntrySnapshot?>(null)
    val showWebDialog = mutableStateOf(false)

    private val selectedInputs = mutableListOf<Path>()
    private val webShareFiles = mutableListOf<SourceFile>()
    private var pendingSend: PendingSend? = null

    private data class PendingSend(val peerFingerprint: String, val signature: String, val transferId: String)

    private val listener = object : XsendListener {
        override fun onPeersChanged(peers: List<Peer>) = onUi {
            this@DesktopController.peers.clear()
            this@DesktopController.peers.addAll(peers)
        }

        override fun onTrustChanged() = onUi {
            trustRevision.value += 1
        }

        override fun onPairingRequest(requestId: String, peer: Peer, securityCode: String) = onUi {
            pairingRequest.value = PairingUi(requestId, peer, securityCode)
        }

        override fun onTransferChanged(progress: TransferModels.TransferProgress) = onUi {
            val index = transfers.indexOfFirst {
                it.transferId == progress.transferId && it.direction == progress.direction
            }
            if (index >= 0) transfers[index] = progress else transfers.add(0, progress)
            while (transfers.size > 12) transfers.removeAt(transfers.lastIndex)
        }

        override fun onWebChanged() = onUi { refreshWebState() }
    }

    init {
        try {
            nodeOrNull = XsendNode(XsendConfig.forDesktop())
        } catch (e: Exception) {
            error.value = "初始化失败：${e.message}"
            status.value = "无法启动"
        }
    }

    val node: XsendNode? get() = nodeOrNull
    val hasNode: Boolean get() = nodeOrNull != null

    fun start() {
        val node = nodeOrNull ?: return
        try {
            node.start(listener)
            refreshWebState()
            status.value = "在线 · 本机 ${node.deviceName} · ${node.shortId} · TCP ${node.transferPort}"
        } catch (e: Exception) {
            error.value = "启动失败：${e.message}"
            status.value = "无法启动"
        }
    }

    fun close() {
        nodeOrNull?.stop()
    }

    fun isTrusted(fingerprint: String): Boolean = nodeOrNull?.isTrusted(fingerprint) == true

    fun addInputs(files: List<File>) {
        if (files.isEmpty() || scanning.value) return
        val candidates = selectedInputs + files.map { it.toPath() }
        scanning.value = true
        error.value = null
        Thread({
            try {
                val built = LocalFiles.fromPaths(candidates)
                onUi {
                    selectedInputs.clear()
                    selectedInputs.addAll(candidates)
                    selectedFiles.clear()
                    selectedFiles.addAll(built)
                    val total = built.sumOf { it.size }
                    selectedSummary.value = "${built.size} 个文件 · ${formatBytes(total)}"
                    scanning.value = false
                }
            } catch (e: Exception) {
                onUi {
                    scanning.value = false
                    error.value = friendlyError(e)
                }
            }
        }, "xsend-file-scan").start()
    }

    fun clearSelection() {
        selectedInputs.clear()
        selectedFiles.clear()
        pendingSend = null
        selectedSummary.value = "尚未选择文件"
        error.value = null
    }

    fun pickFiles() {
        val chooser = JFileChooser().apply {
            dialogTitle = "选择要发送的文件"
            fileSelectionMode = JFileChooser.FILES_ONLY
            isMultiSelectionEnabled = true
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            addInputs(chooser.selectedFiles.toList())
        }
    }

    fun pickFolder() {
        val chooser = JFileChooser().apply {
            dialogTitle = "选择要发送的文件夹"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isMultiSelectionEnabled = false
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
            addInputs(listOf(chooser.selectedFile))
        }
    }

    fun connectManual() {
        val node = nodeOrNull ?: return
        val raw = manualHost.value.trim()
        if (raw.isEmpty()) {
            error.value = "请输入接收端 IP，例如 192.168.1.20"
            return
        }
        val host: String
        val port: Int
        if (raw.contains(':')) {
            val pieces = raw.split(':')
            host = pieces[0]
            port = pieces.getOrNull(1)?.toIntOrNull() ?: 49322
        } else {
            host = raw
            port = 49322
        }
        status.value = "正在连接 $host:$port…"
        error.value = null
        Thread({
            try {
                val peer = node.probeManual(host, port)
                onUi { status.value = "已发现 ${peer.name} · ${peer.host}:${peer.port}" }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e); status.value = "手动连接失败" }
            }
        }, "xsend-probe").start()
    }

    fun pair(peer: Peer) {
        val node = nodeOrNull ?: return
        if (senderPairingCode.value != null) return
        error.value = null
        status.value = "正在与 ${peer.name} 配对…"
        Thread({
            try {
                val paired = node.pair(peer) { code -> onUi { senderPairingCode.value = code } }
                onUi {
                    senderPairingCode.value = null
                    trustRevision.value += 1
                    status.value = "已信任 ${paired.name}"
                }
            } catch (e: Exception) {
                onUi {
                    senderPairingCode.value = null
                    error.value = friendlyError(e)
                    status.value = "配对未完成"
                }
            }
        }, "xsend-pair").start()
    }

    fun answerPairing(accepted: Boolean) {
        val request = pairingRequest.value ?: return
        pairingRequest.value = null
        nodeOrNull?.resolvePairing(request.requestId, accepted)
    }

    fun sendTo(peer: Peer) {
        val node = nodeOrNull ?: return
        val files = selectedFiles.toList()
        if (files.isEmpty()) {
            error.value = "请先选择文件或文件夹"
            return
        }
        if (!node.isTrusted(peer.fingerprint)) {
            error.value = "请先与 ${peer.name} 配对"
            return
        }
        if (busy.value) return
        busy.value = true
        error.value = null
        status.value = "正在发送到 ${peer.name}…"
        val signature = files.joinToString("|") { it.relativePath + ":" + it.size + ":" + it.id }
        val transferId = if (pendingSend?.peerFingerprint == peer.fingerprint && pendingSend?.signature == signature) {
            pendingSend!!.transferId
        } else {
            XsendNode.newTransferId()
        }
        pendingSend = PendingSend(peer.fingerprint, signature, transferId)
        Thread({
            try {
                val completed = node.sendFiles(peer, transferId, files)
                onUi {
                    busy.value = false
                    pendingSend = null
                    status.value = "已发送 ${completed.size} 个文件到 ${peer.name}"
                }
            } catch (e: Exception) {
                onUi {
                    busy.value = false
                    error.value = friendlyError(e)
                    status.value = "发送失败，再次点击发送会续传同一任务"
                }
            }
        }, "xsend-send").start()
    }

    fun refreshWebState() {
        val snapshot = nodeOrNull?.webSnapshot
        onUi { webSnapshot.value = snapshot }
    }

    fun setWebEntryEnabled(enabled: Boolean) {
        val node = nodeOrNull ?: return
        error.value = null
        onUi { refreshWebState() }
        Thread({
            try {
                node.setWebEntryEnabled(enabled)
                onUi {
                    if (!enabled) webShareFiles.clear()
                    refreshWebState()
                }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e); refreshWebState() }
            }
        }, "xsend-web-toggle").start()
    }

    fun regenerateWebToken() {
        val node = nodeOrNull ?: return
        node.regenerateWebEntryToken()
        refreshWebState()
    }

    fun resolveWebRequest(requestId: String, accepted: Boolean) {
        nodeOrNull?.resolveWebSession(requestId, accepted)
        refreshWebState()
    }

    fun revokeWebSession(sessionId: String) {
        nodeOrNull?.revokeWebSession(sessionId)
        refreshWebState()
    }

    fun revokeAllWebSessions() {
        nodeOrNull?.revokeAllWebSessions()
        refreshWebState()
    }

    fun pickWebShareFiles() {
        val chooser = JFileChooser().apply {
            dialogTitle = "选择要分享给网页的文件"
            fileSelectionMode = JFileChooser.FILES_ONLY
            isMultiSelectionEnabled = true
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) addWebShareInputs(chooser.selectedFiles.toList())
    }

    fun pickWebShareFolder() {
        val chooser = JFileChooser().apply {
            dialogTitle = "选择要分享给网页的文件夹"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isMultiSelectionEnabled = false
        }
        if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) addWebShareInputs(listOf(chooser.selectedFile))
    }

    private fun addWebShareInputs(inputs: List<File>) {
        val node = nodeOrNull ?: return
        if (inputs.isEmpty()) return
        val existing = webShareFiles.toList()
        error.value = null
        Thread({
            try {
                val built = LocalFiles.fromPaths(inputs.map { it.toPath() })
                onUi {
                    webShareFiles.clear()
                    webShareFiles.addAll(existing)
                    webShareFiles.addAll(built)
                    try { node.setWebShares(webShareFiles.toList()) } catch (e: Exception) { error.value = friendlyError(e) }
                    refreshWebState()
                }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e) }
            }
        }, "xsend-web-share-scan").start()
    }

    fun clearWebShares() {
        webShareFiles.clear()
        nodeOrNull?.clearWebShares()
        refreshWebState()
    }

    fun copyToClipboard(text: String): Boolean {
        return try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
            true
        } catch (e: Exception) {
            error.value = "复制失败：${e.message}"
            false
        }
    }

    fun openReceiveFolder() {
        val node = nodeOrNull ?: return
        try {
            Desktop.getDesktop().open(node.receiveRoot.toFile())
        } catch (e: Exception) {
            error.value = "无法打开接收目录：${node.receiveRoot}"
        }
    }

    private fun onUi(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeLater(block)
    }

    private fun friendlyError(e: Exception): String {
        if (e is XsendException) {
            return when (e.code) {
                "untrusted" -> "对方尚未信任本机，请重新配对"
                "peer_identity_changed" -> "对方证书已变化，必须重新配对"
                "pair_rejected" -> "对方拒绝了配对"
                "pair_timeout" -> "配对确认超时"
                "checksum_mismatch" -> "校验失败，接收端已丢弃该文件"
                "network_error" -> "网络连接失败，请确认两台设备在同一子网并检查防火墙"
                "source_changed" -> "发送过程中源文件发生了变化"
                else -> "${e.code}: ${e.message}"
            }
        }
        return e.message ?: e.javaClass.simpleName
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
