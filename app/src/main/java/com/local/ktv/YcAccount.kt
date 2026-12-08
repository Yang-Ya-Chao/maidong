package com.local.ktv

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * YC 服务器 TCP 行协议（与 Win 端 ProtocolService 一致）：
 * 一命令一连接，UTF-8 单行文本。
 *   请求：CMD|arg1|arg2
 *   响应：STATUS|message|data   —— data 自身可含 '|'，按 limit=3 切分
 */
data class YcTcpResponse(val status: String, val message: String, val data: String) {
    val ok: Boolean get() = status == "SUCCESS"
}

/**
 * 登录用户信息（与 Win 端 _currentUser 同源：VALIDATE_LOGIN 响应 User JSON）。
 * userType 即「用户组」：1 普通用户 / 2 点数用户 / 3 VIP会员 / 9 管理员。
 */
data class YcUserInfo(
    val id: Int,
    val account: String,
    val nickname: String,
    val userType: Int,
    val points: Int,
    val vipExpireTime: String,
) {
    /** 用户组展示文案 */
    fun groupLabel(): String = when {
        id < 0 -> "离线用户 · 离线模式"
        userType == 2 -> "点数用户 · 剩余${points}点"
        userType == 3 -> {
            val exp = vipExpireTime.take(10)   // "2026-12-31T..." → yyyy-MM-dd
            if (exp.isNotEmpty()) "VIP会员 · 到期$exp" else "VIP会员"
        }
        userType == 9 -> "管理员"
        else -> "普通用户"
    }
}

/** YC 账号会话：保存登录态与服务器地址 */
object YcAccount {

    private const val PREF = "yc_account"
    private const val KEY_HOST = "host"
    private const val KEY_ACCOUNT = "account"
    private const val KEY_PASSWORD = "password"
    private const val KEY_REMEMBER = "remember"

    /** 常驻服务器地址（与桌面端同一台穿透服务器） */
    const val DEFAULT_ADDRESS = "frp-dad.com:30596"

    @Volatile var host: String = DEFAULT_ADDRESS
        private set
    @Volatile var tcpPort: Int = 5000
        private set
    @Volatile var userId: Int = 0
        private set
    @Volatile var user: YcUserInfo? = null
        private set
    @Volatile var account: String = ""
        private set

    /** 密码仅在「记住密码」开启时落盘 */
    @Volatile private var password: String = ""

    /** 是否勾选了「记住密码」 */
    @Volatile var remembered: Boolean = false
        private set

    /** 用户信息变动回调（扣点刷新点数用）；回调跑在触发线程，UI 方自行切主线程 */
    @Volatile var onUserChanged: (() -> Unit)? = null

    /**
     * 当前曲库是否为 YC，由 MainActivity 在曲库切换/恢复后同步过来。
     * 避免直接依赖 SongLibrary 实例，YcAccount 保持独立。
     */
    @Volatile private var ycCatalogActive = false

    fun applyLogin(user: YcUserInfo) {
        this.user = user
        this.userId = user.id
        this.account = user.account
        syncPresence()
    }

    /**
     * 按「已登录 YC 账号 + 当前曲库为 YC」双条件同步在线状态长连接。
     *
     * 只有真正在用 YC 曲库时才占用服务端连接；停留在 i歌霸曲库时不建立长连接，
     * 不干扰原作者的曲库流程。幂等，可重复调用（登录、切曲库、启动恢复时都会调）。
     */
    fun syncPresence() {
        if (loggedIn && ycCatalogActive) YcPresence.start(userId) else YcPresence.stop()
    }

    /** MainActivity 在曲库切换/恢复后告知当前是否处于 YC 曲库，并同步长连接。 */
    fun markCatalogActive(yc: Boolean) {
        ycCatalogActive = yc
        syncPresence()
    }

    /** 扣点后用 GET_USER 最新信息原地更新 */
    fun updateUser(u: YcUserInfo) {
        if (u.id != userId) return
        this.user = u
        this.account = u.account
        onUserChanged?.invoke()
    }

    fun clear() {
        YcPresence.stop()
        user = null
        userId = 0
        account = ""
        password = ""
    }

    /**
     * 用「记住密码」落盘的凭据静默重登，恢复登录态。
     *
     * 应用重启后 userId/user 会归零，而曲库来源仍是 YC，若不重登就会卡在
     * 「未找到可用曲库」（服务端索引直链强制鉴权）。阻塞调用，禁止主线程。
     *
     * @return true 表示当前已登录（原本就登录或重登成功）
     */
    @Synchronized
    fun tryAutoLogin(context: Context): Boolean {
        if (loggedIn) return true
        if (!remembered || account.isBlank() || password.isBlank()) return false
        return try {
            applyLogin(login(context, account, password))
            loggedIn
        } catch (e: Exception) {
            Log.w("YcAccount", "自动重登失败: ${e.message}")
            false
        }
    }

    // ---------------- 本地存储 ----------------

    private fun credentialsVault(context: Context) =
        IgebaSessionVault(context, java.io.File(context.noBackupFilesDir, "yc-credentials.bin"))

    fun load(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        applyAddress(prefs.getString(KEY_HOST, DEFAULT_ADDRESS) ?: DEFAULT_ADDRESS)
        account = prefs.getString(KEY_ACCOUNT, "").orEmpty()
        val remember = prefs.getBoolean(KEY_REMEMBER, false)
        val saved = if (remember) runCatching { credentialsVault(context).load() }.getOrNull() else null
        password = saved?.takeIf { it.optString(KEY_ACCOUNT) == account }?.optString(KEY_PASSWORD).orEmpty()
        if (remember && password.isEmpty()) {
            val legacy = prefs.getString(KEY_PASSWORD, "").orEmpty()
            if (legacy.isNotEmpty() && account.isNotEmpty()) {
                saveCredentials(context, account, legacy, true)
                return
            }
        }
        remembered = remember && password.isNotEmpty()
    }

    /** 写入成功后才启用重启恢复。已登录的应用内会话由服务端登录结果建立。 */
    fun saveCredentials(context: Context, account: String, password: String, remember: Boolean): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val vault = credentialsVault(context)
        val saved = runCatching {
            if (remember) vault.save(JSONObject().put(KEY_ACCOUNT, account).put(KEY_PASSWORD, password))
            else vault.clear()
            check(prefs.edit().putString(KEY_ACCOUNT, account).remove(KEY_PASSWORD)
                .putBoolean(KEY_REMEMBER, remember).commit()) { "YC 账号设置保存失败" }
        }.onFailure {
            Log.w("YcAccount", "无法保存 YC 登录设置", it)
            runCatching { vault.clear() }
            prefs.edit().putString(KEY_ACCOUNT, account).remove(KEY_PASSWORD).putBoolean(KEY_REMEMBER, false).apply()
        }.isSuccess
        this.account = account
        this.remembered = remember && saved
        this.password = if (this.remembered) password else ""
        return saved
    }
    fun saveHost(context: Context, address: String) {
        host = address
        applyAddress(address)
        context.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_HOST, address).apply()
    }

    private fun applyAddress(address: String) {
        val raw = address.trim()
        host = raw.substringBeforeLast(':')
        tcpPort = raw.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: 5000
    }

    // ---------------- 设备指纹 ----------------

    /**
     * Android 端设备指纹：API 23+ 的 MAC 恒为 02:00:00:00:00:00（所有设备相同，不能用），
     * 改用 Android ID（Settings.Secure）+ 机型作为唯一标识。
     */
    fun deviceFingerprint(context: Context): Triple<String, String, String> {
        val androidId = runCatching {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
        }.getOrNull().orEmpty()
        val board = (Build.BOARD ?: "").trim()
        val brand = (Build.BRAND ?: "").trim()
        val device = (Build.DEVICE ?: "").trim()
        val model = "$brand/$board/$device".trim('/').replace(" ", "")
        return Triple(androidId, model, "")
    }

    // ---------------- TCP 协议 ----------------

    /**
     * 执行一条命令（阻塞，禁止主线程调用）。
     * 注意：不能在读完响应前 close writer——半关闭（FIN）会让服务端当作
     * 客户端已断开而直接掐线，所以这里只 finally close socket。
     */
    fun command(cmd: String, timeoutMs: Int = 8000): YcTcpResponse {
        val s = Socket()
        try {
            s.connect(InetSocketAddress(host, tcpPort), timeoutMs)
            s.soTimeout = timeoutMs
            val w = OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8)
            w.write(cmd)
            w.write("\r\n")
            w.flush()
            val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
            // .NET 服务端 Encoding.UTF8 输出 BOM，行首可能粘连 \uFEFF
            val line = (r.readLine() ?: return YcTcpResponse("ERROR", "服务器无响应", ""))
                .trimStart('\uFEFF')
            val p = line.split("|", limit = 3)
            return YcTcpResponse(
                p.getOrElse(0) { "ERROR" }.trim(),
                p.getOrElse(1) { "" },
                p.getOrElse(2) { "" },
            )
        } finally {
            s.close()
        }
    }

    /**
     * VALIDATE_LOGIN 账号登录。
     * 段位：账号|密码|曲库版本|软件版本|MAC|主板|硬盘|平台
     * 返回完整用户信息；失败抛异常（message 为服务端原因）。
     */
    fun login(context: Context, account: String, password: String, dbVersion: String = "0"): YcUserInfo {
        val (androidId, model, disk) = deviceFingerprint(context)
        val resp = command(
            "VALIDATE_LOGIN|$account|$password|$dbVersion|${BuildConfig.VERSION_CODE}|$androidId|$model|$disk|android"
        )
        if (!resp.ok) throw IllegalStateException(resp.message.ifEmpty { "登录失败" })
        // data = {"User":{...},"Version":"..."}
        val u = JSONObject(resp.data).optJSONObject("User")
            ?: throw IllegalStateException("登录返回的用户无效")
        return parseUser(u, account)
    }

    /**
     * TCP 自助注册。
     * 段位：账号|密码|MAC|主板|硬盘|昵称|平台
     * 注册成功返回提示文案；失败抛异常（message 为服务端原因）。
     */
    fun register(context: Context, account: String, password: String, nickname: String = ""): String {
        val (androidId, model, disk) = deviceFingerprint(context)
        val resp = command("REGISTER|$account|$password|$androidId|$model|$disk|$nickname|android")
        if (!resp.ok) throw IllegalStateException(resp.message.ifEmpty { "注册失败" })
        return resp.message.ifEmpty { "注册成功" }
    }

    /** 拉最新用户信息；失败或解析异常返回 null。 */
    fun fetchUser(account: String): YcUserInfo? {
        val resp = command("GET_USER|$account")
        if (!resp.ok) return null
        return try {
            parseUser(JSONObject(resp.data), account)
        } catch (e: Exception) {
            null
        }
    }

    /** User JSON → YcUserInfo（登录与 GET_USER 共用） */
    private fun parseUser(u: JSONObject, account: String): YcUserInfo = YcUserInfo(
        id = u.optInt("Id", 0),
        account = account,
        nickname = u.optString("Nickname", "").trim(),
        userType = u.optInt("UserType", 1),
        points = u.optInt("Points", 0),
        vipExpireTime = u.optString("VipExpireTime", "").trim(),
    )

    // ---------------- 曲库接口 ----------------

    /** 是否已登录有效账号（服务端直链接口已强制鉴权） */
    val loggedIn: Boolean get() = userId > 0

    /** 曲库版本号（服务端当前版本；不含直链，公开） */
    fun songDbVersion(): String {
        val resp = command("GET_SONG_DB_VERSION")
        return if (resp.ok) resp.data.trim() else ""
    }

    /** 曲库索引缓存直链（song_index_{version}.cache）；必须已登录 */
    fun songIndexUrl(): String {
        val uid = userId
        if (uid <= 0) return ""
        val resp = command("GET_SONG_INDEX_URL|$uid")
        return if (resp.ok) resp.data.trim() else ""
    }

    /**
     * 取歌曲播放直链（必须已登录，服务端强制鉴权）。
     * data = {"originalPath":"http://.../10806921.yc","accompanimentPath":"..."}
     * 失败抛异常，message 为服务端原因（未登录 / 用户组无权限 / 点数不足等）。
     */
    fun songUrls(songId: Long): Pair<String, String> {
        val uid = userId
        if (uid <= 0) throw IllegalStateException("请先登录 YC 账号")
        val resp = command("GET_SONG_URLS|$songId|$uid")
        if (!resp.ok) throw IllegalStateException(resp.message.ifEmpty { "获取播放链接失败" })
        return try {
            val o = JSONObject(resp.data)
            o.optString("originalPath", "") to o.optString("accompanimentPath", "")
        } catch (e: Exception) {
            throw IllegalStateException("播放链接解析失败")
        }
    }

    /** 歌手图片包直链（zip）；必须已登录 */
    fun singerPictureUrl(): String {
        val uid = userId
        if (uid <= 0) return ""
        val resp = command("GET_SINGER_PIC_URL|$uid")
        return if (resp.ok) resp.data.trim() else ""
    }

    /** 已点歌曲 → 点歌账号映射（手机点歌时扣点记到点歌人头上） */
    val orderUserBySong = ConcurrentHashMap<String, Int>()
}
