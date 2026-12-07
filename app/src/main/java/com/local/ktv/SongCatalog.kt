package com.local.ktv

import java.io.File

/**
 * 曲库抽象：i歌霸目录（SQLite）与 YC 目录（全量内存索引）共用同一套调用契约。
 *
 * 设计要点：调用方（SongLibrary / MainActivity）只依赖本接口，
 * 切换曲库 = 换一个实现，92 处 `library.muse.xxx()` 调用零改动。
 *
 * 实现约定：
 *  - [IgebaCatalog]：i歌霸目录缓存（SQLite）
 *  - [YcIndexCatalog]：YC 服务端全量索引（内存倒排表）
 */
interface SongCatalog {

    /** 打开曲库（建立索引/打开数据库）。返回 false 表示不可用。 */
    fun open(): Boolean

    /** 释放资源 */
    fun close()

    /** 曲库是否已就绪 */
    fun isAvailable(): Boolean

    /** 曲库本地文件（缓存库文件 / 索引缓存），用于展示与清理 */
    fun dbFile(): File

    /** 歌曲总数 */
    fun songCount(): Int

    /** 歌手总数 */
    fun singerCount(): Int

    // ---------------- 搜索 ----------------

    /** 关键词搜索（歌名/歌手/拼音/编号），返回一页 */
    fun searchSongs(keyword: String?, offset: Int, limit: Int, language: String? = null): MutableList<Song>

    /** 关键词搜索命中总数（分页用） */
    fun searchSongCount(keyword: String?, language: String? = null): Int

    /** 按歌手名搜索（手机点歌端用） */
    fun searchSongsBySingerKeyword(keyword: String?, offset: Int, limit: Int): MutableList<Song>

    /** 按歌手名搜索命中总数 */
    fun searchSongsBySingerKeywordCount(keyword: String?): Int

    /** 手机点歌搜索：singerOnly 表示只搜歌手 */
    fun phoneSearchSongs(keyword: String, singerOnly: Boolean, offset: Int, limit: Int,
                         localNumbers: Set<String>, localOnly: Boolean): MutableList<Song>

    /** 高清歌曲 */
    fun hdSongs(offset: Int, limit: Int): MutableList<Song>

    /** 快捷推荐 */
    fun quickSongs(limit: Int): MutableList<Song>

    /** 热歌榜 */
    fun hotSongs(offset: Int, limit: Int, localNumbers: Set<String> = emptySet()): MutableList<Song>

    // ---------------- 语种 / 字数 ----------------

    /** 按语种取歌 */
    fun songsByLanguage(language: String?, offset: Int, limit: Int): MutableList<Song>

    /** 按语种计数 */
    fun countByLanguage(language: String?): Int

    /** 按歌名字数取歌 */
    fun songsByWordCount(wordCount: Int, offset: Int, limit: Int): MutableList<Song>

    /** 按歌名字数计数 */
    fun countByWordCount(wordCount: Int): Int

    /** 库中出现的语种列表 */
    fun languages(): MutableList<String>

    // ---------------- 歌手 ----------------

    /** 歌手列表（area=地区, type=性别/组合） */
    fun singers(area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>>

    /** 歌手搜索 */
    fun searchSingers(keyword: String?, area: String?, type: String?, offset: Int, limit: Int): MutableList<Array<String?>>

    /** 歌手计数（不带关键词） */
    fun singerCount(area: String?, type: String?): Int

    /** 歌手搜索计数 */
    fun searchSingerCount(keyword: String?, area: String?, type: String?): Int

    /** 按歌手 ID 取歌 */
    fun songsBySinger(singerId: String, offset: Int, limit: Int): MutableList<Song>

    /** 按歌手 ID 计数 */
    fun countSongsBySinger(singerId: String): Int

    /** 按歌手 ID + 关键词取歌 */
    fun searchSongsBySinger(singerId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song>

    /** 按歌手 ID + 关键词计数 */
    fun countSearchSongsBySinger(singerId: String, keyword: String?): Int

    /** 按歌手名取歌 */
    fun songsBySingerName(singerName: String, offset: Int, limit: Int): MutableList<Song>

    /** 按歌手名计数 */
    fun countSongsBySingerName(singerName: String): Int

    // ---------------- 歌单 / 榜单 ----------------

    /** 歌单列表（分类歌单） */
    fun playlists(offset: Int, limit: Int): MutableList<Array<String?>>

    /** 分类歌单（按关键词过滤） */
    fun categoryPlaylists(keyword: String?, offset: Int, limit: Int): MutableList<Array<String?>>

    /** 分类歌单计数 */
    fun categoryPlaylistCount(keyword: String?): Int

    /** 排行榜歌单 */
    fun rankPlaylists(): MutableList<Array<String?>>

    /** 榜单歌曲 */
    fun rankSongs(playlistId: String, offset: Int, limit: Int): MutableList<Song>

    /** 榜单歌曲计数 */
    fun rankSongCount(playlistId: String): Int

    /** 歌单歌曲数 */
    fun playlistSongCount(playlistId: String): Int

    /** 歌单歌曲 */
    fun songsInPlaylist(playlistId: String, offset: Int, limit: Int): MutableList<Song>

    /** 歌单搜索 */
    fun searchSongsInPlaylist(playlistId: String, keyword: String?, offset: Int, limit: Int): MutableList<Song>

    /** 歌单搜索计数 */
    fun countSearchSongsInPlaylist(playlistId: String, keyword: String?): Int

    // ---------------- 单曲 / 本地文件 ----------------

    /** 按 ID 取歌 */
    fun songById(songId: String?): Song?

    /** 按旧格式记录匹配歌曲（迁移用） */
    fun matchLegacySong(legacy: Song): Song?

    /** 按文件名批量匹配（本地文件扫描用） */
    fun songsByFilenames(filenames: Collection<String>): MutableList<Song>

    /** 按编号批量匹配 */
    fun songsByNumbers(numbers: Collection<String>): MutableList<Song>

    /** 本地路径对应的歌（远端曲库返回空） */
    fun localPathSongs(): MutableList<Song>
}
