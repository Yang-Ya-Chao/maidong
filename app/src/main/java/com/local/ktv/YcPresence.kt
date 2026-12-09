package com.local.ktv

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * 在线状态长连接模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * 在线状态长连接（与 Win 端 DataService.StartHeartbeat 同构）。
 *
 * 背景：麦动端原本走「一命令一连接」的短连接（[YcAccount.command]），播歌只在点歌瞬间
 * 发一次 GET_SONG_URLS，之后流量全在 CDN，空闲零请求 —— 服务端因此完全看不到客户端存活，
 * 后台用户管理里安卓端永远显示离线。
 *
 * 这里补两条常驻连接，让服务端能实时判定在线并支持封禁推送：
 *   1. 心跳连接：每 30 秒写一次 `HEARTBEAT|userId`（服务端 45 秒超时判定）；
 *   2. 监听连接：注册 `LOGIN|userId` 后阻塞读，服务端可主动下发 `BAN|原因` / `KICK|原因`。
 *
 * 两条连接各自独立重连，互不影响；所有网络操作都在守护线程里，调用方无需关心线程，
 * start/stop 可在任意线程调用（含主线程），不会阻塞。
 */
object YcPresence {

    private const val TAG = "YcPresence"

    /** 心跳间隔：必须小于服务端 45 秒超时 */
    private const val HEARTBEAT_INTERVAL_MS = 30_000L

    /** 断线后的重连延迟，避免服务端重启期间疯狂重试 */
    private const val RECONNECT_DELAY_MS = 5_000L

    private const val CONNECT_TIMEOUT_MS = 8_000

    @Volatile private var running = false
    @Volatile private var currentUserId = 0
    @Volatile private var heartbeatSocket: Socket? = null
    @Volatile private var listenSocket: Socket? = null

    /** 服务端推送封禁通知（回调跑在监听线程，UI 方自行切主线程） */
    @Volatile var onBanned: ((String) -> Unit)? = null

    /** 服务端推送踢下线通知（回调跑在监听线程，UI 方自行切主线程） */
    @Volatile var onKicked: ((String) -> Unit)? = null

    /**
     * 启动在线状态长连接。重复调用会先停掉旧连接再按新 userId 重启。
     * @param userId 已登录的用户ID，<= 0 时直接忽略（未登录不建立长连接）
     */
    @Synchronized
    fun start(userId: Int) {
        if (userId <= 0) return
        if (running && currentUserId == userId) return
        stop()
        currentUserId = userId
        running = true
        Thread({ heartbeatLoop(userId) }, "yc-heartbeat").apply { isDaemon = true; start() }
        Thread({ listenLoop(userId) }, "yc-listen").apply { isDaemon = true; start() }
        Log.i(TAG, "在线状态长连接已启动: userId=$userId")
    }

    /**
     * 停止两条长连接；已登录时异步发一次 LOGOUT 让服务端立即标记离线。
     * 不阻塞调用线程：socket 直接 close，LOGOUT 交给后台线程。
     */
    @Synchronized
    fun stop() {
        val uid = currentUserId
        running = false
        currentUserId = 0
        closeQuietly(heartbeatSocket)
        closeQuietly(listenSocket)
        heartbeatSocket = null
        listenSocket = null
        // 尽力通知服务端下线，失败无所谓：服务端还有 45 秒心跳超时兜底
        if (uid > 0) {
            Thread({ runCatching { sendOnce("LOGOUT|$uid") } }, "yc-logout").apply { isDaemon = true; start() }
        }
        Log.i(TAG, "在线状态长连接已停止")
    }

    /** 心跳连接：连上后周期性写 HEARTBEAT，断线自动重连。服务端对该连接不回包。 */
    private fun heartbeatLoop(userId: Int) {
        while (running) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(YcAccount.host, YcAccount.tcpPort), CONNECT_TIMEOUT_MS)
                socket.soTimeout = 0
                heartbeatSocket = socket
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                Log.i(TAG, "心跳连接已建立")
                while (running) {
                    writer.write("HEARTBEAT|$userId\r\n")
                    writer.flush()
                    Thread.sleep(HEARTBEAT_INTERVAL_MS)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                if (running) Log.w(TAG, "心跳连接异常，准备重连: ${e.message}")
            } finally {
                closeQuietly(socket)
                if (heartbeatSocket === socket) heartbeatSocket = null
            }
            if (!sleepQuietly(RECONNECT_DELAY_MS)) return
        }
    }

    /** 监听连接：注册 LOGIN 后阻塞读服务端推送，收到 BAN/KICK 回调给上层并停止。 */
    private fun listenLoop(userId: Int) {
        while (running) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.connect(InetSocketAddress(YcAccount.host, YcAccount.tcpPort), CONNECT_TIMEOUT_MS)
                socket.soTimeout = 0
                listenSocket = socket
                val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
                writer.write("LOGIN|$userId\r\n")
                writer.flush()
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                Log.i(TAG, "监听连接已建立")
                while (running) {
                    // 服务端 .NET UTF8 输出可能带 BOM，行首需剥掉
                    val line = reader.readLine()?.trimStart('\uFEFF') ?: break
                    when {
                        line.startsWith("BAN|") -> {
                            val reason = line.substringAfter("BAN|")
                            Log.w(TAG, "收到封禁通知: $reason")
                            running = false
                            onBanned?.invoke(reason)
                            return
                        }
                        line.startsWith("KICK|") -> {
                            val reason = line.substringAfter("KICK|")
                            Log.w(TAG, "收到踢下线通知: $reason")
                            running = false
                            onKicked?.invoke(reason)
                            return
                        }
                    }
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: Exception) {
                if (running) Log.w(TAG, "监听连接异常，准备重连: ${e.message}")
            } finally {
                closeQuietly(socket)
                if (listenSocket === socket) listenSocket = null
            }
            if (!sleepQuietly(RECONNECT_DELAY_MS)) return
        }
    }

    /** 发一条命令后立即关闭连接（LOGOUT 用，无需读响应）。阻塞调用。 */
    private fun sendOnce(command: String) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(YcAccount.host, YcAccount.tcpPort), CONNECT_TIMEOUT_MS)
            val writer = OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8)
            writer.write("$command\r\n")
            writer.flush()
        }
    }

    private fun closeQuietly(socket: Socket?) {
        if (socket == null) return
        runCatching { socket.close() }
    }

    /** 可被中断的 sleep。返回 false 表示线程被中断，调用方应退出循环。 */
    private fun sleepQuietly(millis: Long): Boolean = try {
        Thread.sleep(millis)
        running
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}
