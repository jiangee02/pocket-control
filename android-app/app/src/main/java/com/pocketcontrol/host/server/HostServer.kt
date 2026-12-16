package com.pocketcontrol.host.server

import com.pocketcontrol.host.service.SessionService
import com.pocketcontrol.host.service.VideoSink
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoWSD
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 直连模式的内置服务器：同端口托管主控网页（HTTP）+ 会话通道（WebSocket）。
 * 安全：PIN 鉴权（错误 6 次拉黑 IP）；握手后所有帧走 AES-GCM 端到端加密。
 */
class HostServer(port: Int, private val svc: SessionService) : NanoWSD(port) {

    val clients = CopyOnWriteArrayList<Sock>()
    private val failState = ConcurrentHashMap<String, FailState>()

    private class FailState {
        var count = 0
        var bannedUntil = 0L
    }

    /** 所有入口（WS 鉴权、/stream、/file、/upload）共用同一套失败计数与临时封禁。
     *  之前只有 WS 拉黑，HTTP 接口可以无限制试 6 位 PIN。 */
    private fun pinAllowed(ip: String, pin: String?): Boolean {
        val st = failState.computeIfAbsent(ip) { FailState() }
        val now = System.currentTimeMillis()
        synchronized(st) {
            if (st.bannedUntil > now) return false
            if (st.bannedUntil != 0L) { st.bannedUntil = 0L; st.count = 0 }
            val expected = svc.sessionPin
            val ok = pin != null && expected.isNotEmpty() &&
                java.security.MessageDigest.isEqual(
                    pin.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
            if (ok) {
                st.count = 0
                return true
            }
            st.count++
            if (st.count >= 6) {
                // 首次封 60s，之后逐次翻倍，最长 10 分钟；避免一次失误永久拉黑同局域网设备
                val seconds = (60L shl minOf(4, st.count - 6)).coerceAtMost(600L)
                st.bannedUntil = now + seconds * 1000
                svc.log("来自 $ip 的 PIN 尝试过多，已临时封禁 ${seconds}s")
            }
        }
        // 拖慢在线猜测：与 WS 鉴权一致
        try { Thread.sleep(350) } catch (_: Exception) {}
        return false
    }

    inner class Sock(val hs: NanoHTTPD.IHTTPSession) : WebSocket(hs), VideoSink {
        @Volatile var authed = false
        val ip: String = hs.remoteIpAddress ?: "unknown"
        val sendLock = Any()
        var sendFails = 0

        override fun onOpen() {}

        override fun onClose(code: WebSocketFrame.CloseCode?, reason: String?, byRemote: Boolean) {
            clients.remove(this)
            if (authed) svc.onClientGone()
        }

        override fun onPong(frame: WebSocketFrame?) {}

        override fun onException(e: IOException?) {
            clients.remove(this)
            // 异常断开（手机切网、Wi-Fi 掉线、主控端强杀）不会走 onClose，
            // 漏掉 onClientGone 会让会话一直以为还有人在看，编码器永远不停、状态灯也亮着
            if (authed) svc.onClientGone()
        }

        override fun onMessage(frame: WebSocketFrame) {
            try {
                if (frame.opCode == WebSocketFrame.OpCode.Text) {
                    val text = frame.textPayload ?: return
                    if (authed) svc.onClientText(text) else handleAuth(text)
                } else if (frame.opCode == WebSocketFrame.OpCode.Binary) {
                    val payload = frame.binaryPayload ?: return
                    if (!authed || payload.isEmpty()) return
                    // 二进制帧（文件 chunks）与视频一样端到端加密，必须先解密再分发，
                    // 否则 data[0] 是 IV 字节而非 0x02，上传的文件会写成 0 字节
                    val plain = svc.unwrapFrame(payload) ?: return
                    svc.onClientBinary(plain)
                }
            } catch (_: Exception) {}
        }

        private fun handleAuth(text: String) {
            val pin = try {
                val j = org.json.JSONObject(text)
                if (j.optString("t") == "auth") j.optString("pin") else null
            } catch (_: Exception) { null }
            if (!pinAllowed(ip, pin)) {
                try { send("""{"t":"auth-fail"}""") } catch (_: Exception) {}
                closeSock()
                return
            }
            if (svc.tryAuth(text)) {
                authed = true
                clients.add(this)
                // hello 必须明文发送：浏览器要靠它携带的盐派生密钥，此后才切换到加密
                try { send(svc.helloJson()) } catch (_: Exception) {}
                svc.onClientHello()
                svc.sendConfigTo(this)
            } else {
                try { send("""{"t":"auth-fail"}""") } catch (_: Exception) {}
                closeSock()
            }
        }

        fun closeSock() {
            try { close(WebSocketFrame.CloseCode.NormalClosure, "bye", false) } catch (_: Exception) {}
        }

        /** VideoSink 实现：发送已含类型前缀的帧。
         *  加密失败必须跳过本帧（不能发明文，也不能把明文当密文让主控解出花屏）。 */
        override fun sendFrame(frame: ByteArray): Boolean = synchronized(sendLock) {
            try {
                val enc = svc.wrapFrameOrNull(frame) ?: return false
                send(enc)
                true
            } catch (e: Exception) { noteSendFail(e); false }
        }

        fun noteSendFail(e: Exception) {
            sendFails++
            if (sendFails == 1 || sendFails % 100 == 0) {
                svc.log("向主控端发送数据失败（第 $sendFails 次）：${e.message}")
            }
        }
    }

    override fun openWebSocket(handshake: NanoHTTPD.IHTTPSession): WebSocket = Sock(handshake)

    /** TCP_NODELAY：默认的 Nagle 会把每帧末尾的小包压到收到 ACK 才发（实测可多 40ms），
     *  视频帧和触控这类小包必须立刻出去。NanoHTTPD 自己不设，只能在接收连接时补上。 */
    override fun createClientHandler(finalAccept: java.net.Socket, inputStream: java.io.InputStream): ClientHandler {
        try { finalAccept.tcpNoDelay = true } catch (_: Throwable) {}
        return super.createClientHandler(finalAccept, inputStream)
    }

    override fun serveHttp(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val uri = session.uri ?: "/"
        return try {
            when {
                uri == "/" || uri == "/index.html" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "text/html; charset=utf-8",
                        svc.assets.open("index.html")
                    ).apply { addHeader("Cache-Control", "no-store") }
                uri == "/jmuxer.min.js" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "application/javascript; charset=utf-8",
                        svc.assets.open("jmuxer.min.js")
                    ).apply { addHeader("Cache-Control", "max-age=3600") }
                // 加密回退脚本必须每次取新的：它和 index.html 里的函数调用是一体的，
                // 缓存住旧版会在升级后出现「页面是新的、加密函数是旧的」→ 派生密钥时抛异常
                uri == "/crypto-fallback.js" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "application/javascript; charset=utf-8",
                        svc.assets.open("crypto-fallback.js")
                    ).apply { addHeader("Cache-Control", "no-store") }
                uri == "/favicon-192.png" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "image/png",
                        svc.assets.open("favicon-192.png")
                    ).apply { addHeader("Cache-Control", "max-age=3600") }
                uri == "/favicon-128.png" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "image/png",
                        svc.assets.open("favicon-128.png")
                    ).apply { addHeader("Cache-Control", "max-age=3600") }
                uri == "/favicon-64.png" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "image/png",
                        svc.assets.open("favicon-64.png")
                    ).apply { addHeader("Cache-Control", "max-age=3600") }
                uri == "/favicon-32.png" ->
                    newChunkedResponse(
                        NanoHTTPD.Response.Status.OK, "image/png",
                        svc.assets.open("favicon-32.png")
                    ).apply { addHeader("Cache-Control", "max-age=3600") }
                uri.startsWith("/stream") -> serveStream(session)
                uri.startsWith("/file") -> serveFileDownload(session)
                uri.startsWith("/upload") -> serveUpload(session)
                else -> newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "404")
            }
        } catch (e: Exception) {
            newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "asset missing")
        }
    }

    /** 下行流：视频+文本统一走 HTTP chunked，绕开 WS 下行（库在部分安卓环境握手后发送不可达） */
    private fun serveStream(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val pin = session.parameters["pin"]?.firstOrNull() ?: ""
        if (!pinAllowed(session.remoteIpAddress ?: "unknown", pin)) {
            return newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, "text/plain", "bad pin")
        }
        val queue = StreamQueue().also { q -> q.lagBudgetMs = { svc.streamLagBudgetMs() } }
        val sink = object : SessionService.StreamSink {
            /** 视频帧已在 SessionService 里打好 TLV 头并加密，这里直接入队，不再整帧拷贝 */
            override fun sendFramed(framed: ByteArray, droppable: Boolean, ptsMs: Long) {
                queue.enqueue(framed, droppable, ptsMs)
            }
            override fun send(type: Int, payload: ByteArray, droppable: Boolean) {
                val l = payload.size
                val framed = ByteArray(5 + l)
                framed[0] = type.toByte()
                framed[1] = (l ushr 24 and 0xff).toByte()
                framed[2] = (l ushr 16 and 0xff).toByte()
                framed[3] = (l ushr 8 and 0xff).toByte()
                framed[4] = (l and 0xff).toByte()
                System.arraycopy(payload, 0, framed, 5, l)
                queue.enqueue(framed, droppable)
            }
            override fun close() { queue.finish() }
            override fun flushVideo() { queue.dropVideoFrames() }
        }
        svc.registerStream(sink)
        // HTTP 响应结束（主控断开/刷新）时注销 sink，否则旧流一直占着「观看者」名额，
        // 日志里会出现 下行流已建立（2） 且编码器无法按无人观看暂停
        queue.onClose = { svc.unregisterStream(sink) }
        // 拥塞丢帧后立刻要关键帧：否则主控要等固定 2 秒 GOP，期间一直是花屏
        queue.onNeedKey = { svc.requestKeyFrame() }
        try {
            // 配置包类型必须是 0x03。编码器刚启动时 cachedCfg() 还是 null，
            // 此时只发关键帧主控也解不出来（没有 SPS/PPS 就无法建解码器），
            // 必须等配置产出后立刻补发，否则会一直黑屏直到用户手动重连。
            svc.sendConfigWhenReady(sink)
            svc.requestKeyFrame()
        } catch (_: Exception) {}
        return newChunkedResponse(NanoHTTPD.Response.Status.OK, "application/octet-stream", queue)
            .apply { addHeader("Cache-Control", "no-store") }
    }

    /** 专用下载通道：单独一条 HTTP 连接把文件加密推给主控，不再挤视频下行流（传文件时画面不卡、不丢帧）。
     *   body 格式与上行一致：[4 字节大端长度][AES-GCM 密文]…；X-File-Size 给主控算进度。
     *   skip=N：跳过前 N 个完整 256KB 明文块（主控暂停后继续用，密文块与明文块一一对应）。 */
    private fun serveFileDownload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val pin = session.parameters["pin"]?.firstOrNull() ?: ""
        val path = session.parameters["path"]?.firstOrNull() ?: ""
        if (!pinAllowed(session.remoteIpAddress ?: "unknown", pin))
            return newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, "text/plain", "bad pin")
        val f = svc.fileForDownload(path)
            ?: return newFixedLengthResponse(NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "no file")
        val skip = session.parameters["skip"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        // 分片并行下载：count 限定本连接只发多少个 256KB 块（缺省=发到文件尾）
        val count = session.parameters["count"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(1) ?: Int.MAX_VALUE
        // enc=0：主控在文件面板关了「传输加密」，本连接只发明文帧（仅文件内容；PIN 仍校验）
        val plain = session.parameters["enc"]?.firstOrNull() == "0"
        svc.beginTransfer()
        val ins = FramedCipherInputStream(java.io.FileInputStream(f), svc, skip, count, plain) { svc.endTransfer() }
        return newChunkedResponse(NanoHTTPD.Response.Status.OK, "application/octet-stream", ins).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("X-File-Name", java.net.URLEncoder.encode(f.name, "UTF-8"))
            addHeader("X-File-Size", f.length().toString())
        }
    }

    /** 专用上传通道：直接从 socket 流式读请求体（NanoHTTPD 不预先缓冲 body），解密写入接收目录。
     *  独立连接，触控指令仍走原 WS，互不排队。结果 JSON 加密后返回。 */
    private fun serveUpload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val pin = session.parameters["pin"]?.firstOrNull() ?: ""
        if (!pinAllowed(session.remoteIpAddress ?: "unknown", pin))
            return newFixedLengthResponse(NanoHTTPD.Response.Status.FORBIDDEN, "text/plain", "bad pin")
        if (session.method != NanoHTTPD.Method.POST)
            return newFixedLengthResponse(NanoHTTPD.Response.Status.METHOD_NOT_ALLOWED, "text/plain", "POST only")
        val name = session.parameters["name"]?.firstOrNull() ?: "file"
        val dest = session.parameters["dest"]?.firstOrNull() ?: "app"
        val rel = session.parameters["rel"]?.firstOrNull() ?: ""
        val total = session.headers["content-length"]?.toLongOrNull() ?: -1L
        if (total < 0)
            return newFixedLengthResponse(NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "need content-length")
        // 声明的原始文件大小（非 body 密文长度）：落盘后逐字节核对，防止截断/多写。
        // 旧网页不带该参数时为 null，保持兼容，不做强制校验。
        val expectedSize = session.parameters["size"]?.firstOrNull()?.toLongOrNull()?.takeIf { it >= 0 }
        // enc=0：主控关掉了「传输加密」，body 只有长度前缀没有密文，回执也是明文 JSON
        val plain = session.parameters["enc"]?.firstOrNull() == "0"
        val uid = session.parameters["uid"]?.firstOrNull()
        val off = session.parameters["off"]?.firstOrNull()?.toLongOrNull()
        val part = session.parameters["part"]?.firstOrNull()?.toIntOrNull()
        val parts = session.parameters["parts"]?.firstOrNull()?.toIntOrNull()
        val size = session.parameters["size"]?.firstOrNull()?.toLongOrNull()
        val end = session.parameters["end"]?.firstOrNull()?.toLongOrNull()
        svc.beginTransfer()
        val result = try {
            if (uid != null && off != null && part != null && parts != null && size != null)
                svc.receiveHttpUploadPart(uid, name, dest, rel, size, off, end, part, parts, total, session.inputStream, plain)
            else
                svc.receiveHttpUpload(name, dest, rel, total, expectedSize, session.inputStream, plain)
        } finally {
            svc.endTransfer()
        }
        val bytes = result.toByteArray(Charsets.UTF_8)
        // 加密失败时不能把明文回执当成密文返回：主控解密失败后只会显示「网络错误」，
        // 这里直接返回 500，让用户看到明确的失败而不是无限重试。
        val body = if (plain) bytes else svc.wrapFrameOrNull(bytes)
            ?: return newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "text/plain", "encrypt failed")
        return newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/octet-stream",
            java.io.ByteArrayInputStream(body), body.size.toLong()
        ).apply { addHeader("Connection", "close") }
    }
}

/** 把明文 InputStream 切成 256KB 块、逐块 AES-GCM 加密并加 4 字节大端长度前缀输出，
 *  供专用下载通道流式发送（边读边加密边发，主控边收边解密，不必整文件进内存）。
 *  每块读满 256KB（末块除外），保证「第 N 个密文块 = 第 N 个明文块」，主控暂停后可用 skip=N 续传。 */
private class FramedCipherInputStream(
    private val plain: java.io.InputStream,
    private val svc: SessionService,
    skipChunks: Int = 0,
    maxChunks: Int = Int.MAX_VALUE,
    private val plainMode: Boolean = false,
    private val onClose: (() -> Unit)? = null
) : java.io.InputStream() {
    private val buf = ByteArray(256 * 1024)
    private var out: ByteArray? = null
    private var pos = 0
    private var eof = false
    private var leftChunks = maxChunks

    init {
        // 续传：跳过前 skipChunks 个完整块（只读盘不加密，开销很小）
        var left = skipChunks
        while (left > 0 && !eof) {
            if (readFull() < buf.size) eof = true
            left--
        }
    }

    /** 读满 buf；返回实际读到的字节数（<buf.size 表示已到文件尾） */
    private fun readFull(): Int {
        var n = 0
        while (n < buf.size) {
            val r = try { plain.read(buf, n, buf.size - n) } catch (e: IOException) { -1 }
            if (r < 0) break
            n += r
        }
        return n
    }

    private fun next(): Boolean {
        if (eof || leftChunks <= 0) return false
        val n = readFull()
        if (n == 0) { eof = true; return false }
        if (n < buf.size) eof = true
        leftChunks--
        val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
        val enc = if (plainMode) chunk else (svc.wrapFrameOrNull(chunk)
            ?: throw IOException("encrypt failed"))
        val frame = ByteArray(4 + enc.size)
        frame[0] = (enc.size ushr 24 and 0xff).toByte()
        frame[1] = (enc.size ushr 16 and 0xff).toByte()
        frame[2] = (enc.size ushr 8 and 0xff).toByte()
        frame[3] = (enc.size and 0xff).toByte()
        System.arraycopy(enc, 0, frame, 4, enc.size)
        out = frame; pos = 0
        return true
    }

    override fun read(): Int {
        while (true) {
            val o = out
            if (o != null && pos < o.size) return o[pos++].toInt() and 0xff
            if (!next()) return -1
        }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (true) {
            val o = out
            if (o != null && pos < o.size) {
                val n = minOf(len, o.size - pos)
                System.arraycopy(o, pos, b, off, n); pos += n; return n
            }
            if (!next()) return -1
        }
    }

    override fun close() {
        try { plain.close() } catch (_: Exception) {}
        try { onClose?.invoke() } catch (_: Exception) {}
    }
}

/** 多写者安全的下行流缓冲，替代 PipedInputStream/PipedOutputStream。
 *  Piped 流会记住「最后一个写线程」，任何短命线程（文件/剪贴板回报）写完即死会触发
 *  「Write end dead」使整条下行流永久关闭（画面卡死但操控仍有效）。队列式无此问题。
 *  积压策略：按「时间」而不是字节——最旧视频帧离最新帧超过 400ms 就把整段视频丢掉、等新的
 *  关键帧。按字节算（6MB @ 3.5Mbps = 14 秒）会让主控看十几秒前的画面。 */
private class StreamQueue(
    private val capacity: Int = 64,
    /** 字节兜底：时间戳缺失或 IDR 特别大时仍要有硬上限，防止堆爆内存 */
    private val maxBytes: Int = 2 * 1024 * 1024
) : java.io.InputStream() {
    /** 视频积压的时间预算(ms)：按画质档位动态给（流畅 300 / 均衡 400 / 高清 700），
     *  高清宁可多等几十毫秒也不丢帧，流畅则优先保实时。 */
    @Volatile var lagBudgetMs: () -> Long = { 400L }
    private var bytes = 0
    private class Item(val data: ByteArray, val droppable: Boolean, val ptsMs: Long, val isVideo: Boolean)
    private val q = ArrayDeque<Item>()
    private val lock = Object()
    @Volatile private var closed = false
    private var cur: ByteArray? = null
    private var pos = 0
    var onClose: (() -> Unit)? = null
    /** 丢过帧后需要立刻要一个关键帧，否则主控只能一直看残缺画面 */
    var onNeedKey: (() -> Unit)? = null
    // 丢过普通帧后，参考链已经断了：在拿到关键帧之前不再下发 P 帧，否则主控满屏花屏
    private var skipUntilKey = false
    private var lastKeyReqAt = 0L
    // 主控还没开始读（刚连上、正在派生密钥）时不要启用「等关键帧」：那只会让起播更慢
    private var readAny = false

    /** 传输开始/结束时清掉积压的旧视频帧：不清的话网络恢复后旧帧一股脑涌到主控，
     *  画面会落后好几秒（「传完文件画面卡半天」的根因）。文本帧（回执/心跳）保留。 */
    fun dropVideoFrames() {
        synchronized(lock) {
            if (dropVideoLocked()) {
                skipUntilKey = true
                requestKeyLocked()
            }
        }
    }

    /** 丢掉队列里所有视频帧（含关键帧）：积压时旧 IDR 也已经过时，留着它只会让主控先看到旧画面。
     *  配置包、文本回执、文件块一律保留。 */
    private fun dropVideoLocked(): Boolean {
        var dropped = false
        val it = q.iterator()
        while (it.hasNext()) {
            val item = it.next()
            if (item.isVideo) { it.remove(); bytes -= item.data.size; dropped = true }
        }
        return dropped
    }

    /** 队列里最旧视频帧的采集时间：用来判断主控「现在看到的是多少毫秒前」 */
    private fun firstVideoPtsLocked(): Long {
        for (item in q) if (item.isVideo && item.ptsMs > 0) return item.ptsMs
        return 0L
    }

    private fun requestKeyLocked() {
        val now = System.currentTimeMillis()
        if (now - lastKeyReqAt < 300) return
        lastKeyReqAt = now
        try { onNeedKey?.invoke() } catch (_: Exception) {}
    }

    fun enqueue(b: ByteArray, droppable: Boolean = false, ptsMs: Long = 0L) {
        synchronized(lock) {
            if (closed) throw java.io.IOException("stream closed")
            // 类型前缀在帧首：0x01 视频帧（可丢=P 帧）、0x03 配置、0x10 文本、0x02 文件块
            val isVideo = b.isNotEmpty() && b[0] == 0x01.toByte()
            val isKey = isVideo && !droppable
            if (isKey) skipUntilKey = false
            // 缺参考帧的 P 帧一律不送：送过去只会让主控花屏，等关键帧到来再恢复
            if (skipUntilKey && isVideo && droppable) return
            // 时间预算：最旧视频帧离当前帧超过 400ms，就把整段视频丢掉并要一个新的 IDR。
            // 只丢中间几帧等于断了参考链（主控会花屏到下一个 IDR），所以干脆整段清空。
            if (isVideo && ptsMs > 0 && readAny) {
                val first = firstVideoPtsLocked()
                if (first > 0 && ptsMs - first > lagBudgetMs() && dropVideoLocked()) {
                    skipUntilKey = true
                    requestKeyLocked()
                    if (droppable) return   // 这一帧的参考帧也被丢了，等 IDR 再接
                }
            }
            if (q.size >= capacity || bytes + b.size > maxBytes) {
                // 拥塞时只从最旧的一端丢「可丢弃」的普通视频帧。
                // 关键帧绝不能丢：主控拿不到 IDR 就再也解不出画面（永久黑屏且无法自愈）。
                var dropped = false
                val it = q.iterator()
                while ((q.size >= capacity || bytes + b.size > maxBytes) && it.hasNext()) {
                    val item = it.next()
                    if (item.droppable) { it.remove(); bytes -= item.data.size; dropped = true }
                }
                if (dropped) {
                    if (readAny) {
                        skipUntilKey = true
                        requestKeyLocked()
                    }
                }
                // 仍然满说明积压的都是必须送达的消息。绝不能在这里等待：
                // 本方法由编码线程调用，一旦阻塞，视频编码与触控回执会一起卡住，
                // 用户感知就是「整个软件卡死」。超过硬上限只可能是客户端已停止读取，
                // 此时断流让主控重连，比拖死编码线程更安全。
                if (q.size >= capacity * 8) throw java.io.IOException("stream backlog")
            }
            q.addLast(Item(b, droppable, ptsMs, isVideo))
            bytes += b.size
            lock.notifyAll()
        }
    }

    fun finish() { synchronized(lock) { finishLocked() } }

    private fun finishLocked() {
        if (closed) return
        closed = true
        q.clear()
        bytes = 0
        lock.notifyAll()
        try { onClose?.invoke() } catch (_: Exception) {}
    }

    private fun chunk(): ByteArray? {
        while (true) {
            val c = cur
            if (c != null && pos < c.size) return c
            synchronized(lock) {
                while (q.isEmpty() && !closed) {
                    try { lock.wait() } catch (_: InterruptedException) { Thread.currentThread().interrupt(); return null }
                }
                if (q.isEmpty()) { cur = null; return null }
                val item = q.removeFirst()
                bytes -= item.data.size
                cur = item.data; pos = 0; readAny = true
                lock.notifyAll()   // 唤醒因可靠消息积压而等待的写入线程
            }
        }
    }

    override fun read(): Int {
        val c = chunk() ?: return -1
        return c[pos++].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val c = chunk() ?: return -1
        val n = minOf(len, c.size - pos)
        System.arraycopy(c, pos, b, off, n)
        pos += n
        return n
    }

    override fun available(): Int {
        val c = cur ?: return 0
        return c.size - pos
    }

    override fun close() { finish() }
}
