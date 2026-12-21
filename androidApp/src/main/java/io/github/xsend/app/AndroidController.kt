package io.github.xsend.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.documentfile.provider.DocumentFile
import io.github.xsend.core.CryptoUtil
import io.github.xsend.core.Peer
import io.github.xsend.core.SourceFile
import io.github.xsend.core.TransferModels
import io.github.xsend.core.XsendConfig
import io.github.xsend.core.XsendException
import io.github.xsend.core.XsendListener
import io.github.xsend.core.XsendNode
import io.github.xsend.core.web.WebEntrySnapshot
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.Locale

data class AndroidPairingUi(val requestId: String, val peer: Peer, val code: String)
data class ReceivedItem(val path: String, val name: String)

class AndroidController(context: Context) {
    private val context: Context = context.applicationContext
    private var nodeOrNull: XsendNode? = null
    val peers = mutableStateListOf<Peer>()
    val transfers = mutableStateListOf<TransferModels.TransferProgress>()
    val selectedFiles = mutableStateListOf<SourceFile>()
    val receivedFiles = mutableStateListOf<ReceivedItem>()
    val pairingRequest = mutableStateOf<AndroidPairingUi?>(null)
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

    private var multicastLock: WifiManager.MulticastLock? = null
    private val webShareFiles = mutableListOf<SourceFile>()
    private var pendingSend: PendingSend? = null

    private data class PendingSend(val peerFingerprint: String, val signature: String, val transferId: String)

    private val listener = object : XsendListener {
        override fun onPeersChanged(peers: List<Peer>) = onUi {
            this@AndroidController.peers.clear()
            this@AndroidController.peers.addAll(peers)
        }

        override fun onTrustChanged() = onUi { trustRevision.value += 1 }

        override fun onPairingRequest(requestId: String, peer: Peer, securityCode: String) = onUi {
            pairingRequest.value = AndroidPairingUi(requestId, peer, securityCode)
        }

        override fun onWebChanged() = onUi { refreshWebState() }

        override fun onTransferChanged(progress: TransferModels.TransferProgress) = onUi {
            val index = transfers.indexOfFirst {
                it.transferId == progress.transferId && it.direction == progress.direction
            }
            if (index >= 0) transfers[index] = progress else transfers.add(0, progress)
            while (transfers.size > 12) transfers.removeAt(transfers.lastIndex)
            if (progress.direction == TransferModels.Direction.RECEIVE && progress.status == TransferModels.Status.COMPLETED) {
                for (file in progress.completedFiles) {
                    if (receivedFiles.none { it.path == file.path }) {
                        receivedFiles.add(0, ReceivedItem(file.path, file.path.substringAfterLast('/')))
                    }
                }
                while (receivedFiles.size > 50) receivedFiles.removeAt(receivedFiles.lastIndex)
            }
        }
    }

    init {
        try {
            val dataDir = File(context.filesDir, "xsend")
            val receiveDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                ?: File(context.filesDir, "downloads")
            val name = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifEmpty { "Android" }
            nodeOrNull = XsendNode(XsendConfig(dataDir.toPath(), receiveDir.toPath(), name))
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
            acquireMulticastLock()
            refreshWebState()
            status.value = "在线 · ${node.deviceName} · ${node.shortId}"
        } catch (e: Exception) {
            error.value = "启动失败：${e.message}"
            status.value = "无法启动"
        }
    }

    fun close() {
        releaseMulticastLock()
        nodeOrNull?.stop()
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            val lock = wifi.createMulticastLock("xsend-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
            multicastLock = lock
        } catch (_: Exception) {
        }
    }

    private fun releaseMulticastLock() {
        try { multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null
    }

    fun isTrusted(fingerprint: String): Boolean = nodeOrNull?.isTrusted(fingerprint) == true

    fun addSharedUris(uris: List<Uri>) {
        if (uris.isEmpty() || scanning.value) return
        val existing = selectedFiles.map { it.relativePath }.toMutableSet()
        scanning.value = true
        error.value = null
        Thread({
            try {
                val built = ArrayList<SourceFile>()
                for (uri in uris) {
                    val label = queryDisplayName(uri) ?: "shared-file"
                    val path = uniquePath(existing, safeSegment(label))
                    val size = querySize(uri) ?: countStream(uri)
                    built.add(UriSourceFile(context, uri, path, size))
                }
                onUi {
                    selectedFiles.addAll(built)
                    scanning.value = false
                    updateSummary()
                }
            } catch (e: Exception) {
                onUi {
                    scanning.value = false
                    error.value = friendlyError(e)
                }
            }
        }, "xsend-share-scan").start()
    }

    fun addPickedUris(uris: List<Uri>) {
        for (uri in uris) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
        }
        addSharedUris(uris)
    }

    fun addSafFolder(treeUri: Uri) {
        if (scanning.value) return
        try {
            context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        val existing = selectedFiles.map { it.relativePath }.toMutableSet()
        scanning.value = true
        error.value = null
        Thread({
            try {
                val root = DocumentFile.fromTreeUri(context, treeUri)
                    ?: throw IOException("无法读取文件夹")
                val built = ArrayList<SourceFile>()
                val rootName = safeSegment(root.name ?: "folder")
                walkTree(root, rootName, existing, built)
                if (built.isEmpty()) throw IOException("文件夹中没有可发送的文件")
                onUi {
                    selectedFiles.addAll(built)
                    scanning.value = false
                    updateSummary()
                }
            } catch (e: Exception) {
                onUi {
                    scanning.value = false
                    error.value = friendlyError(e)
                }
            }
        }, "xsend-folder-scan").start()
    }

    private fun walkTree(doc: DocumentFile, path: String, existing: MutableSet<String>, out: MutableList<SourceFile>) {
        if (doc.isDirectory) {
            for (child in doc.listFiles()) {
                val childName = safeSegment(child.name ?: continue)
                walkTree(child, "$path/$childName", existing, out)
            }
        } else if (doc.isFile) {
            val unique = uniquePath(existing, path)
            val known = querySize(doc.uri)
            val size = known ?: doc.length().takeIf { it >= 0 } ?: countStream(doc.uri)
            out.add(UriSourceFile(context, doc.uri, unique, size))
        }
    }

    fun clearSelection() {
        selectedFiles.clear()
        pendingSend = null
        selectedSummary.value = "尚未选择文件"
        error.value = null
    }

    fun connectManual() {
        val node = nodeOrNull ?: return
        val raw = manualHost.value.trim()
        if (raw.isEmpty()) {
            error.value = "请输入电脑 IP，例如 192.168.1.20"
            return
        }
        val host: String
        val port: Int
        if (raw.contains(':')) {
            host = raw.substringBefore(':')
            port = raw.substringAfter(':').toIntOrNull() ?: 49322
        } else {
            host = raw
            port = 49322
        }
        status.value = "正在连接 $host:$port…"
        error.value = null
        Thread({
            try {
                val peer = node.probeManual(host, port)
                onUi { status.value = "已发现 ${peer.name}" }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e); status.value = "连接失败" }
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
            error.value = "请先选择或分享文件"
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
        val current = pendingSend
        val transferId = if (current != null && current.peerFingerprint == peer.fingerprint && current.signature == signature) {
            current.transferId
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

    fun addWebShareUris(uris: List<Uri>) {
        val node = nodeOrNull ?: return
        if (uris.isEmpty()) return
        val existing = webShareFiles.map { it.relativePath }.toMutableSet()
        error.value = null
        Thread({
            try {
                val built = ArrayList<SourceFile>()
                for (uri in uris) {
                    val label = queryDisplayName(uri) ?: "shared-file"
                    val path = uniquePath(existing, safeSegment(label))
                    val size = querySize(uri) ?: countStream(uri)
                    built.add(UriSourceFile(context, uri, path, size))
                }
                onUi {
                    webShareFiles.addAll(built)
                    try { node.setWebShares(webShareFiles.toList()) } catch (e: Exception) { error.value = friendlyError(e) }
                    refreshWebState()
                }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e) }
            }
        }, "xsend-web-share-scan").start()
    }

    fun addWebShareTree(treeUri: Uri) {
        val node = nodeOrNull ?: return
        try {
            context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {}
        val existing = webShareFiles.map { it.relativePath }.toMutableSet()
        error.value = null
        Thread({
            try {
                val root = DocumentFile.fromTreeUri(context, treeUri) ?: throw IOException("无法读取文件夹")
                val built = ArrayList<SourceFile>()
                val rootName = safeSegment(root.name ?: "folder")
                walkTree(root, rootName, existing, built)
                if (built.isEmpty()) throw IOException("文件夹中没有可分享的文件")
                onUi {
                    webShareFiles.addAll(built)
                    try { node.setWebShares(webShareFiles.toList()) } catch (e: Exception) { error.value = friendlyError(e) }
                    refreshWebState()
                }
            } catch (e: Exception) {
                onUi { error.value = friendlyError(e) }
            }
        }, "xsend-web-share-tree").start()
    }

    fun clearWebShares() {
        webShareFiles.clear()
        nodeOrNull?.clearWebShares()
        refreshWebState()
    }

    fun copyToClipboard(text: String): Boolean {
        return try {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Xsend web entry", text))
            true
        } catch (e: Exception) {
            error.value = "复制失败：${e.message}"
            false
        }
    }

    fun openReceived(item: ReceivedItem) {
        val node = nodeOrNull ?: return
        try {
            val root = node.receiveRoot.toFile().canonicalFile
            val file = File(root, item.path).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) throw IOException("路径无效")
            val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType(file.name))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "打开 ${item.name}").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            error.value = "无法打开文件：${e.message}"
        }
    }

    fun shareReceived(item: ReceivedItem) {
        val node = nodeOrNull ?: return
        try {
            val root = node.receiveRoot.toFile().canonicalFile
            val file = File(root, item.path).canonicalFile
            if (!file.path.startsWith(root.path + File.separator)) throw IOException("路径无效")
            val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType(file.name)
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "分享 ${item.name}").apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
        } catch (e: Exception) {
            error.value = "无法分享文件：${e.message}"
        }
    }

    private fun mimeType(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (_: Exception) { null }
    }

    private fun querySize(uri: Uri): Long? {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else null
            }?.takeIf { it >= 0 }
        } catch (_: Exception) { null }
    }

    private fun countStream(uri: Uri): Long {
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("无法读取文件")
        input.use {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val read = it.read(buffer)
                if (read < 0) break
                total += read
            }
            return total
        }
    }

    private fun updateSummary() {
        val total = selectedFiles.sumOf { it.size }
        selectedSummary.value = "${selectedFiles.size} 个文件 · ${formatBytes(total)}"
    }

    private fun uniquePath(existing: MutableSet<String>, desired: String): String {
        var candidate = desired
        if (existing.add(candidate)) return candidate
        val slash = desired.lastIndexOf('/')
        val dir = if (slash >= 0) desired.substring(0, slash + 1) else ""
        val name = if (slash >= 0) desired.substring(slash + 1) else desired
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (i in 1 until 10_000) {
            candidate = "$dir$stem ($i)$ext"
            if (existing.add(candidate)) return candidate
        }
        throw IOException("无法生成唯一文件名")
    }

    private fun safeSegment(raw: String): String {
        var value = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimEnd('.', ' ')
        if (value.isEmpty()) value = "file"
        val upper = value.uppercase(Locale.ROOT)
        val stem = upper.substringBefore('.')
        val reserved = setOf("CON", "PRN", "AUX", "NUL") +
            (1..9).flatMap { listOf("COM$it", "LPT$it") }
        if (stem in reserved) value = "_$value"
        return value
    }

    private fun onUi(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }

    private fun friendlyError(e: Exception): String {
        if (e is XsendException) {
            return when (e.code) {
                "untrusted" -> "对方尚未信任本机，请重新配对"
                "peer_identity_changed" -> "对方证书已变化，必须重新配对"
                "pair_rejected" -> "对方拒绝了配对"
                "pair_timeout" -> "配对确认超时"
                "checksum_mismatch" -> "校验失败，接收端已丢弃该文件"
                "network_error" -> "网络连接失败，请确认两台设备在同一子网"
                "source_changed" -> "发送过程中文件发生变化或无法读取"
                else -> "${e.code}: ${e.message}"
            }
        }
        return e.message ?: e.javaClass.simpleName
    }

    private class UriSourceFile(
        private val context: Context,
        private val uri: Uri,
        private val relativePath: String,
        private val size: Long
    ) : SourceFile {
        private val id = CryptoUtil.sha256Hex("$relativePath\n$size".toByteArray()).substring(0, 32)
        override fun getId(): String = id
        override fun getRelativePath(): String = relativePath
        override fun getSize(): Long = size
        override fun open(): InputStream = context.contentResolver.openInputStream(uri)
            ?: throw IOException("无法打开 $relativePath")
    }
}
