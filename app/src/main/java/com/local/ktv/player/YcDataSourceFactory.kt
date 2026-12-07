package com.local.ktv.player

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.TransferListener

/*
 * 麦动 KTV（https://gitee.com/yangyachao-X/maidong-ktv）衍生贡献
 * YC 曲库 / YC 在线解密播放模块 —— 由 by耗子 提供
 * 原作者：麦动开发者（抖音@杨家三郎）
 * 本衍生版本遵循仓库根目录《麦动 App 软件许可及非商用协议》。
 */

/**
 * 按链接类型分流的数据源工厂。
 *
 *  - http(s) + YC 加密（路径以 .yc 结尾）-> [YcDataSource]（内层走 HTTP Range，读到的字节实时解密）
 *  - 其余 http(s) / file:// -> DefaultDataSource（与本项目原有行为一致）
 *
 * YC 直链必须显式设置播放器型 UA：不设置会落到 HttpURLConnection 默认的 Dalvik/...，
 * 百度网盘 CDN 对 Dalvik/浏览器型 UA 直接返回 403（播放器型 UA 才放行）。
 */
@UnstableApi
class YcDataSourceFactory(
    private val context: Context,
    /** 无法从扩展名判断的加密直链（例如网盘签发的不带后缀的直链）置 true */
    private val forceYc: Boolean = false,
) : DataSource.Factory {

    companion object {
        /** 播放器型 UA */
        const val USER_AGENT = "KtvPlayer/1.0"
    }

    private val ycHttpFactory: DataSource.Factory = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(15_000)
        .setReadTimeoutMs(30_000)
        .setAllowCrossProtocolRedirects(true)
        .setUserAgent(USER_AGENT)

    private val plainFactory: DataSource.Factory = DefaultDataSource.Factory(context)

    override fun createDataSource(): DataSource = Dispatcher()

    private inner class Dispatcher : DataSource {

        private val listeners = ArrayList<TransferListener>()
        private var impl: DataSource? = null

        override fun addTransferListener(transferListener: TransferListener) {
            listeners.add(transferListener)
            impl?.addTransferListener(transferListener)
        }

        override fun open(dataSpec: DataSpec): Long {
            val scheme = dataSpec.uri.scheme?.lowercase()
            val isHttp = scheme == "http" || scheme == "https"
            val isYc = isHttp && (forceYc || isYcPath(dataSpec.uri))
            val ds: DataSource = if (isYc) YcDataSource(ycHttpFactory) else plainFactory.createDataSource()
            listeners.forEach { ds.addTransferListener(it) }
            impl = ds
            return ds.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            impl?.read(buffer, offset, length) ?: throw IllegalStateException("数据源未打开")

        override fun getUri(): Uri? = impl?.getUri()

        override fun getResponseHeaders(): Map<String, List<String>> =
            impl?.getResponseHeaders() ?: emptyMap()

        override fun close() {
            try {
                impl?.close()
            } finally {
                impl = null
            }
        }
    }
}

/** 链接路径是否以 .yc 结尾（YC 云端加密直链） */
fun isYcPath(uri: Uri): Boolean = uri.path?.endsWith(".yc", ignoreCase = true) == true
