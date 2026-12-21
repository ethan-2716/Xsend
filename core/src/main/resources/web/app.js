(function () {
  "use strict";

  const $ = (id) => document.getElementById(id);
  const state = {
    files: [],
    uploadTaskId: null,
    uploadSignature: "",
    uploading: false,
    xhr: null,
    connected: false,
    refreshing: false,
    login: { requestId: null, secret: null, timer: null, cancelled: false },
    toastTimer: null
  };

  function el(tag, className, text) {
    const node = document.createElement(tag);
    if (className) node.className = className;
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function showToast(message, error) {
    const toast = $("toast");
    toast.textContent = message;
    toast.className = "toast" + (error ? " error" : "");
    clearTimeout(state.toastTimer);
    state.toastTimer = setTimeout(() => toast.classList.add("hidden"), 3600);
  }

  function formatBytes(bytes) {
    if (bytes < 1024) return bytes + " B";
    const units = ["KB", "MB", "GB", "TB"];
    let value = bytes;
    let index = -1;
    while (value >= 1024 && index < units.length - 1) { value /= 1024; index++; }
    return (value >= 100 ? value.toFixed(0) : value.toFixed(1)) + " " + units[index];
  }

  function randomBytes(length) {
    const bytes = new Uint8Array(length);
    if (window.crypto && window.crypto.getRandomValues) window.crypto.getRandomValues(bytes);
    else for (let i = 0; i < length; i++) bytes[i] = Math.floor(Math.random() * 256);
    return bytes;
  }

  function base64Url(bytes) {
    let binary = "";
    for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
    return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
  }

  function uuid() {
    if (window.crypto && typeof window.crypto.randomUUID === "function") return crypto.randomUUID();
    const bytes = randomBytes(16);
    bytes[6] = (bytes[6] & 15) | 64;
    bytes[8] = (bytes[8] & 63) | 128;
    const hex = Array.from(bytes, (b) => b.toString(16).padStart(2, "0")).join("");
    return hex.slice(0, 8) + "-" + hex.slice(8, 12) + "-" + hex.slice(12, 16) + "-" + hex.slice(16, 20) + "-" + hex.slice(20);
  }

  function fnv1a(text) {
    let hash = 0x811c9dc5;
    for (let i = 0; i < text.length; i++) {
      hash ^= text.charCodeAt(i);
      hash = Math.imul(hash, 0x01000193);
    }
    return (hash >>> 0).toString(16).padStart(8, "0");
  }

  function friendlyError(error) {
    if (!error) return "操作失败";
    switch (error.code) {
      case "invalid_token": return "入口链接已过期或已使用，请让主机刷新二维码后重试";
      case "request_denied": return "主机拒绝了此浏览器连接";
      case "request_expired": return "连接请求已过期，请重新扫描二维码";
      case "unauthorized": return "连接已断开，请重新扫描主机二维码";
      case "offset_mismatch": return "上传位置已变化，请点击继续发送";
      case "content_length_mismatch": return "上传大小和文件不一致";
      case "task_mismatch": return "文件列表已变化，请清空后重新选择";
      case "already_done": return "该文件已上传完成";
      case "invalid_path": return "文件名不符合接收规则，请重命名后重试";
      case "csrf": return "请求缺少安全标记，请刷新页面";
      default: return error.message || "操作失败";
    }
  }

  async function httpJson(path, options) {
    const opts = Object.assign({ method: "GET", json: null, allow401: false }, options || {});
    const headers = {};
    if (opts.method !== "GET") headers["X-Xsend-Web"] = "1";
    let body;
    if (opts.json !== null) {
      headers["Content-Type"] = "application/json";
      body = JSON.stringify(opts.json);
    }
    let response;
    try {
      response = await fetch(path, { method: opts.method, headers, body, credentials: "same-origin", cache: "no-store" });
    } catch (networkError) {
      const error = new Error("网络连接失败，请确认手机和主机在同一 Wi-Fi 或热点");
      error.code = "network_error";
      throw error;
    }
    let data = {};
    try { data = await response.json(); } catch (_) {}
    if (!response.ok) {
      const error = new Error(data.message || ("HTTP " + response.status));
      error.code = data.error || "http_error";
      error.status = response.status;
      if (response.status === 401 && !opts.allow401) {
        showLogin("连接已断开，请重新扫描主机上的二维码。", false);
      }
      throw error;
    }
    return data;
  }

  function tokenFromEntry(value) {
    const text = (value || "").trim();
    if (!text) return null;
    try {
      const url = new URL(text);
      if (url.hash) {
        const token = new URLSearchParams(url.hash.slice(1)).get("t");
        if (token) return token;
      }
    } catch (_) {}
    if (/^[A-Za-z0-9_-]{20,128}$/.test(text)) return text;
    return null;
  }

  function setLoginMessage(message, error) {
    const node = $("loginMessage");
    node.textContent = message;
    node.className = "notice" + (error ? " error" : "");
  }

  function showLogin(message, showManual, error) {
    stopLoginPolling();
    state.connected = false;
    stopStatePolling();
    $("appView").classList.add("hidden");
    $("loginView").classList.remove("hidden");
    $("codePanel").classList.add("hidden");
    setLoginMessage(message || "请粘贴主机上的入口链接", error);
    $("manualLinkBox").classList.toggle("hidden", showManual === false);
  }

  function showLoginManual(message, error) {
    showLogin(message || "请在 Xsend 主机打开“网页入口”，然后扫描二维码或粘贴完整入口链接。", true, error);
    setTimeout(() => $("entryLink").focus(), 30);
  }

  function stopLoginPolling() {
    if (state.login.timer) clearTimeout(state.login.timer);
    state.login.timer = null;
    state.login.requestId = null;
    state.login.secret = null;
  }

  async function beginLogin(token) {
    stopLoginPolling();
    state.login.cancelled = false;
    $("loginView").classList.remove("hidden");
    $("appView").classList.add("hidden");
    $("manualLinkBox").classList.add("hidden");
    $("codePanel").classList.add("hidden");
    setLoginMessage("正在向主机请求连接…", false);
    try {
      const clientNonce = base64Url(randomBytes(32));
      const ticket = await httpJson("/api/session/request", {
        method: "POST",
        json: { token, clientNonce },
        allow401: true
      });
      state.login.requestId = ticket.requestId;
      state.login.secret = ticket.secret;
      $("loginCode").textContent = ticket.code;
      setLoginMessage("等待主机确认此浏览器连接…", false);
      $("codePanel").classList.remove("hidden");
      pollLogin();
    } catch (error) {
      $("codePanel").classList.add("hidden");
      showLoginManual(friendlyError(error), true);
    }
  }

  async function pollLogin() {
    if (state.login.cancelled || !state.login.requestId) return;
    try {
      const result = await httpJson("/api/session/poll", {
        method: "POST",
        json: { requestId: state.login.requestId, secret: state.login.secret },
        allow401: true
      });
      if (result.status === "approved") {
        stopLoginPolling();
        history.replaceState(null, "", "/");
        toastSoon("已连接主机");
        showApp();
        return;
      }
      state.login.timer = setTimeout(pollLogin, 1000);
    } catch (error) {
      if (state.login.cancelled) return;
      stopLoginPolling();
      $("codePanel").classList.add("hidden");
      showLoginManual(friendlyError(error), true);
    }
  }

  function toastSoon(message) {
    setTimeout(() => showToast(message, false), 80);
  }

  function showApp() {
    state.connected = true;
    $("loginView").classList.add("hidden");
    $("appView").classList.remove("hidden");
    renderSelection();
    refreshState();
    startStatePolling();
  }

  function startStatePolling() {
    stopStatePolling();
    state.pollTimer = setInterval(() => {
      if (state.connected && !state.refreshing) refreshState();
    }, 1200);
  }

  function stopStatePolling() {
    if (state.pollTimer) clearInterval(state.pollTimer);
    state.pollTimer = null;
  }

  async function refreshState() {
    if (!state.connected || state.refreshing) return;
    state.refreshing = true;
    try {
      const data = await httpJson("/api/state");
      renderRemoteState(data);
    } catch (error) {
      if (error.status === 401) {
        state.connected = false;
        showLoginManual("连接已断开，请重新扫描主机上的二维码。", true);
      }
    } finally {
      state.refreshing = false;
    }
  }

  function renderRemoteState(data) {
    const host = data.host || {};
    $("hostLine").textContent = "主机：" + (host.name || "Xsend 主机") + " · " + (host.fingerprintShort || "");
    const session = data.session || {};
    $("sessionLine").textContent = "当前浏览器：" + (session.label || "Browser") + " · HTTPS 临时会话";
    renderShared(data.shared || []);
    renderHostUploads(data.uploads || []);
  }

  function renderShared(shared) {
    const list = $("sharedList");
    list.replaceChildren();
    $("sharedEmpty").classList.toggle("hidden", shared.length !== 0);
    shared.forEach((item) => {
      const li = el("li");
      const details = el("div", "download-name");
      details.appendChild(el("div", "path", item.path));
      details.appendChild(el("div", "meta", formatBytes(item.size)));
      li.appendChild(details);
      const link = el("a", "download-link", "下载");
      link.href = "/api/download/" + encodeURIComponent(item.id);
      link.setAttribute("download", "");
      li.appendChild(link);
      list.appendChild(li);
    });
  }

  function renderHostUploads(uploads) {
    const list = $("hostUploads");
    list.replaceChildren();
    $("hostUploadsEmpty").classList.toggle("hidden", uploads.length !== 0);
    uploads.slice().reverse().slice(0, 30).forEach((item) => {
      const li = el("li");
      li.appendChild(el("span", "file-dot"));
      const name = el("div", "file-name", (item.path || "").split("/").pop() || item.path);
      name.title = item.path || "";
      li.appendChild(name);
      const status = item.status || "";
      let badgeClass = "badge working";
      let badgeText = formatBytes(item.transferred || 0) + " / " + formatBytes(item.size || 0);
      if (status === "DONE") { badgeClass = "badge done"; badgeText = "已完成"; }
      else if (status === "FAILED" || status === "INTERRUPTED") { badgeClass = "badge failed"; badgeText = "可继续"; }
      li.appendChild(el("span", badgeClass, badgeText));
      list.appendChild(li);
    });
  }

  function uniquePath(existing, desired) {
    if (!existing.has(desired)) return desired;
    const slash = desired.lastIndexOf("/");
    const dir = slash >= 0 ? desired.slice(0, slash + 1) : "";
    const name = slash >= 0 ? desired.slice(slash + 1) : desired;
    const dot = name.lastIndexOf(".");
    const stem = dot > 0 ? name.slice(0, dot) : name;
    const ext = dot > 0 ? name.slice(dot) : "";
    for (let i = 1; i < 10000; i++) {
      const candidate = dir + stem + " (" + i + ")" + ext;
      if (!existing.has(candidate)) return candidate;
    }
    return desired + " (" + Math.floor(Math.random() * 100000) + ")";
  }

  function selectionSignature() {
    return state.files.map((item) => item.path + ":" + item.file.size).join("|");
  }

  function fileId(index, item) {
    return "f" + index + "-" + fnv1a(item.path + "|" + item.file.size);
  }

  function resetUploadTaskIfNotRunning() {
    if (state.uploading) return;
    state.uploadTaskId = null;
    state.uploadSignature = "";
    $("uploadArea").classList.add("hidden");
    $("uploadProgress").value = 0;
    $("uploadTitle").textContent = "准备发送";
    $("uploadBytes").textContent = "";
    $("uploadFile").textContent = "";
    $("cancelUploadBtn").classList.add("hidden");
    $("sendBtn").textContent = "发送到主机";
  }

  function addEntries(entries) {
    if (state.uploading) return;
    const existing = new Set(state.files.map((item) => item.path));
    for (const entry of entries) {
      if (!entry || !entry.file) continue;
      const desired = (entry.path || entry.file.name || "file").replace(/\\/g, "/");
      const path = uniquePath(existing, desired);
      existing.add(path);
      state.files.push({ file: entry.file, path });
    }
    resetUploadTaskIfNotRunning();
    renderSelection();
  }

  function clearSelection() {
    if (state.uploading) return;
    state.files = [];
    state.uploadTaskId = null;
    state.uploadSignature = "";
    renderSelection();
  }

  function renderSelection() {
    const total = state.files.reduce((sum, item) => sum + item.file.size, 0);
    const info = $("selectionInfo");
    info.textContent = state.files.length ? (state.files.length + " 个文件 · " + formatBytes(total)) : "尚未选择文件";
    info.className = "selection-info" + (state.files.length ? " has-files" : "");
    $("clearBtn").classList.toggle("hidden", state.files.length === 0);
    $("clearBtn").disabled = state.uploading;
    $("sendBtn").disabled = state.uploading || state.files.length === 0;
    $("sendBtn").textContent = state.uploading ? "发送中…" : "发送到主机";
    const list = $("selectedList");
    list.replaceChildren();
    state.files.slice(0, 150).forEach((item) => {
      const li = el("li");
      li.appendChild(el("span", "file-dot"));
      const name = el("div", "file-name", item.path);
      name.title = item.path;
      li.appendChild(name);
      li.appendChild(el("span", "file-size", formatBytes(item.file.size)));
      list.appendChild(li);
    });
    if (state.files.length > 150) {
      list.appendChild(el("li", "muted small", "还有 " + (state.files.length - 150) + " 个文件未展开"));
    }
  }

  function setUploadProgress(completed, total, fileName, title) {
    const percent = total > 0 ? Math.min(100, Math.floor(completed * 1000 / total) / 10) : 100;
    $("uploadProgress").value = percent;
    $("uploadBytes").textContent = formatBytes(Math.min(completed, total)) + " / " + formatBytes(total);
    $("uploadFile").textContent = fileName || "";
    $("uploadTitle").textContent = title || "正在发送";
  }

  function uploadOne(taskId, id, file, offset, onProgress) {
    return new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      state.xhr = xhr;
      xhr.open("PUT", "/api/upload/file/" + encodeURIComponent(taskId) + "/" + encodeURIComponent(id) + "?offset=" + offset, true);
      xhr.setRequestHeader("X-Xsend-Web", "1");
      xhr.upload.onprogress = (event) => {
        if (event.lengthComputable) onProgress(event.loaded);
      };
      xhr.onload = () => {
        state.xhr = null;
        let data = {};
        try { data = JSON.parse(xhr.responseText || "{}"); } catch (_) {}
        if (xhr.status >= 200 && xhr.status < 300) resolve(data);
        else {
          const error = new Error(data.message || ("HTTP " + xhr.status));
          error.code = data.error || "upload_error";
          error.status = xhr.status;
          reject(error);
        }
      };
      xhr.onerror = () => {
        state.xhr = null;
        const error = new Error("网络连接失败，已上传的数据会保留，可点击继续发送");
        error.code = "network_error";
        reject(error);
      };
      xhr.onabort = () => {
        state.xhr = null;
        const error = new Error("上传已取消，可点击继续发送");
        error.cancelled = true;
        reject(error);
      };
      xhr.send(file.slice(offset));
    });
  }

  async function startUpload() {
    if (state.uploading || state.files.length === 0) return;
    const signature = selectionSignature();
    if (!state.uploadTaskId || state.uploadSignature !== signature) {
      state.uploadTaskId = uuid();
      state.uploadSignature = signature;
    }
    const taskId = state.uploadTaskId;
    const manifest = state.files.map((item, index) => ({ id: fileId(index, item), path: item.path, size: item.file.size }));
    const total = state.files.reduce((sum, item) => sum + item.file.size, 0);
    state.uploading = true;
    $("uploadArea").classList.remove("hidden");
    $("cancelUploadBtn").classList.remove("hidden");
    $("sendBtn").disabled = true;
    $("sendBtn").textContent = "发送中…";
    $("clearBtn").disabled = true;
    $("pickFilesBtn").disabled = true;
    $("pickFolderBtn").disabled = true;
    setUploadProgress(0, total, "", "正在准备上传");
    try {
      const begin = await httpJson("/api/upload/begin", { method: "POST", json: { taskId, files: manifest } });
      const entries = new Map((begin.files || []).map((entry) => [entry.id, entry]));
      let completedBytes = 0;
      for (let i = 0; i < state.files.length; i++) {
        const item = state.files[i];
        const id = fileId(i, item);
        const entry = entries.get(id);
        if (!entry) throw new Error("主机没有返回该文件的上传位置");
        if (entry.done) {
          completedBytes += item.file.size;
          setUploadProgress(completedBytes, total, item.path, "已跳过已完成文件");
          continue;
        }
        const offset = entry.offset || 0;
        setUploadProgress(completedBytes + offset, total, item.path, offset > 0 ? "正在续传" : "正在发送");
        await uploadOne(taskId, id, item.file, offset, (loaded) => {
          setUploadProgress(completedBytes + offset + loaded, total, item.path, offset > 0 ? "正在续传" : "正在发送");
        });
        completedBytes += item.file.size;
        setUploadProgress(completedBytes, total, item.path, "正在发送");
      }
      setUploadProgress(total, total, "", "发送完成");
      state.uploading = false;
      state.xhr = null;
      state.uploadTaskId = null;
      state.uploadSignature = "";
      $("cancelUploadBtn").classList.add("hidden");
      $("sendBtn").disabled = false;
      $("sendBtn").textContent = "发送到主机";
      $("clearBtn").disabled = false;
      $("pickFilesBtn").disabled = false;
      $("pickFolderBtn").disabled = false;
      showToast("文件已发送到主机，可在主机的接收目录查看", false);
      refreshState();
    } catch (error) {
      state.uploading = false;
      state.xhr = null;
      $("cancelUploadBtn").classList.add("hidden");
      $("sendBtn").disabled = false;
      $("sendBtn").textContent = "继续发送";
      $("clearBtn").disabled = false;
      $("pickFilesBtn").disabled = false;
      $("pickFolderBtn").disabled = false;
      if (error.cancelled) {
        $("uploadTitle").textContent = "已取消";
        showToast("上传已取消，可点击继续发送", false);
      } else {
        $("uploadTitle").textContent = "上传中断";
        showToast(friendlyError(error), true);
      }
      refreshState();
    }
  }

  function readEntries(reader) {
    return new Promise((resolve, reject) => {
      const all = [];
      const next = () => reader.readEntries((batch) => {
        if (!batch.length) resolve(all);
        else { all.push(...batch); next(); }
      }, reject);
      next();
    });
  }

  function entryFile(entry) {
    return new Promise((resolve, reject) => entry.file(resolve, reject));
  }

  async function walkEntry(entry, prefix, output) {
    if (entry.isFile) {
      const file = await entryFile(entry);
      output.push({ file, path: prefix + entry.name });
    } else if (entry.isDirectory) {
      const reader = entry.createReader();
      const children = await readEntries(reader);
      const nextPrefix = prefix + entry.name + "/";
      for (const child of children) await walkEntry(child, nextPrefix, output);
    }
  }

  async function collectDropped(dataTransfer) {
    const output = [];
    const items = dataTransfer.items ? Array.from(dataTransfer.items) : [];
    const entries = [];
    // Grab every FileSystemEntry synchronously; the DataTransfer store is
    // cleared as soon as the first await yields.
    for (const item of items) {
      if (item.kind !== "file" || typeof item.webkitGetAsEntry !== "function") continue;
      const entry = item.webkitGetAsEntry();
      if (entry) entries.push(entry);
    }
    if (entries.length) {
      for (const entry of entries) await walkEntry(entry, "", output);
      return output;
    }
    for (const file of Array.from(dataTransfer.files || [])) output.push({ file, path: file.name });
    return output;
  }

  function bindEvents() {
    $("openLinkBtn").addEventListener("click", () => {
      const token = tokenFromEntry($("entryLink").value);
      if (!token) { setLoginMessage("链接格式不正确，请粘贴主机显示的完整入口链接。", true); return; }
      $("entryLink").value = "";
      beginLogin(token);
    });
    $("entryLink").addEventListener("keydown", (event) => {
      if (event.key === "Enter") $("openLinkBtn").click();
    });
    $("cancelLoginBtn").addEventListener("click", () => {
      state.login.cancelled = true;
      stopLoginPolling();
      showLoginManual("已取消等待。请重新扫描或粘贴入口链接。", false);
    });

    $("pickFilesBtn").addEventListener("click", () => $("filePicker").click());
    $("pickFolderBtn").addEventListener("click", () => $("folderPicker").click());
    $("filePicker").addEventListener("change", (event) => {
      const files = Array.from(event.target.files || []).map((file) => ({ file, path: file.name }));
      addEntries(files);
      event.target.value = "";
    });
    $("folderPicker").addEventListener("change", (event) => {
      const files = Array.from(event.target.files || []).map((file) => ({ file, path: file.webkitRelativePath || file.name }));
      addEntries(files);
      event.target.value = "";
    });
    $("clearBtn").addEventListener("click", clearSelection);
    $("sendBtn").addEventListener("click", startUpload);
    $("cancelUploadBtn").addEventListener("click", () => {
      if (state.xhr) state.xhr.abort();
    });

    const zone = $("dropZone");
    ["dragenter", "dragover"].forEach((name) => zone.addEventListener(name, (event) => {
      event.preventDefault();
      event.stopPropagation();
      zone.classList.add("dragging");
    }));
    ["dragleave", "dragend"].forEach((name) => zone.addEventListener(name, (event) => {
      event.preventDefault();
      zone.classList.remove("dragging");
    }));
    zone.addEventListener("drop", async (event) => {
      event.preventDefault();
      event.stopPropagation();
      zone.classList.remove("dragging");
      if (state.uploading) return;
      try { addEntries(await collectDropped(event.dataTransfer)); }
      catch (_) { showToast("无法读取拖入的文件", true); }
    });
    ["dragover", "drop"].forEach((name) => document.addEventListener(name, (event) => event.preventDefault()));

    $("refreshBtn").addEventListener("click", () => refreshState());
    $("logoutBtn").addEventListener("click", async () => {
      try { await httpJson("/api/session/logout", { method: "POST", json: {} }); } catch (_) {}
      state.connected = false;
      stopStatePolling();
      history.replaceState(null, "", "/");
      location.reload();
    });
  }

  async function boot() {
    bindEvents();
    setLoginMessage("正在检查连接…", false);
    let token = null;
    if (location.hash) token = new URLSearchParams(location.hash.slice(1)).get("t");
    if (token) { await beginLogin(token); return; }
    try {
      const data = await httpJson("/api/state", { allow401: true });
      showApp();
      renderRemoteState(data);
    } catch (error) {
      if (error.status === 401) showLoginManual("请扫描主机上的二维码或粘贴完整入口链接。", false);
      else showLoginManual(friendlyError(error), true);
    }
  }

  window.addEventListener("DOMContentLoaded", boot);
})();
