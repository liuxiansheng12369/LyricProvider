/*
 * Copyright 2026 Proify, Tomakino
 * Licensed under the Apache License, Version 2.0
 * http://www.apache.org/licenses/LICENSE-2.0
 */

@file:Suppress("unused")

package io.github.proify.lyricon.qqmusicprovider.xposed

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.util.Base64
import com.highcapable.kavaref.extension.classOf
import com.highcapable.yukihookapi.extension.kavaref.toClass
import com.highcapable.yukihookapi.extension.kavaref.toClassOrNull
import com.highcapable.yukihookapi.hook.entity.YukiBaseHooker
import com.highcapable.yukihookapi.hook.log.YLog
import io.github.proify.lrckit.LrcParser
import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import io.github.proify.lyricon.provider.LyriconFactory
import io.github.proify.lyricon.provider.LyriconProvider
import io.github.proify.lyricon.provider.ProviderLogo
import io.github.proify.qrckit.decrypt.QrcDecrypter
import io.github.proify.qrckit.parser.QrcParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds

/**
 * QQ 音乐简洁版（[Constants.MUSIC_PACKAGE_NAME]）歌词提供者。
 *
 * 歌词直接取 App 自己的缓存：`cache/QPlayEdge/lyric/<hash>` 是 4 字节头 +
 * UTF-16LE JSON，`song_lyric` 即明文 LRC。
 */
object QQMusic : YukiBaseHooker() {

    const val TAG = "QQMusicProvider"

    private const val LYRIC_DIR = "QPlayEdge/lyric"

    /** MediaStyle 通知里保存会话令牌的键（Notification.EXTRA_MEDIA_SESSION）。 */
    private const val EXTRA_MEDIA_SESSION = "android.mediaSession"

    /** 通知样式键（Notification.EXTRA_TEMPLATE）。 */
    private const val EXTRA_TEMPLATE = "android.template"

    /** 媒体样式模板类名。 */
    private const val TEMPLATE_MEDIA_STYLE = "android.app.Notification\\$MediaStyle"

    /**
     * 从这个版本起，简洁版自己创建 framework 媒体会话
     * （`QQMusicConfigNew.createFwkMediaSession`），通知里自带 `android.mediaSession`
     * 令牌。此后的版本本模块不再补令牌，免得两套令牌抢同一张通知的会话绑定。
     */
    private const val VERSION_WITH_OWN_SESSION = "1.1.5"

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var provider: LyriconProvider? = null
    private var application: Application? = null

    /**
     * 简洁版自己的媒体会话令牌。
     *
     * 系统（HyperOS 音乐岛 / 媒体卡片）靠 MediaStyle 通知里的
     * `android.mediaSession` 令牌把通知与会话绑在一起；简洁版发的通知虽然是
     * MediaStyle，但 extras 里不带这个令牌，于是系统只当成普通常驻通知，不建音乐岛。
     * 这里在会话创建 / 更新播放状态时抓一份令牌，发通知时补进去。
     */
    @Volatile
    private var sessionToken: MediaSession.Token? = null

    /** 补令牌日志节流（毫秒）。 */
    @Volatile
    private var lastPatchedAt = 0L

    @Volatile
    private var currentTitle: String? = null

    @Volatile
    private var currentArtist: String? = null

    @Volatile
    private var lastTrackKey: String? = null

    @Volatile
    private var pendingSnapshot: Map<String, Long>? = null

    @Volatile
    private var lastPushedKey: String? = null

    @Volatile
    private var pendingPauseJob: kotlinx.coroutines.Job? = null

    /** 缓存文件名（key 哈希）到曲目 ID 的映射。 */
    private val fileNameToSongId = ConcurrentHashMap<Int, String>()

    override fun onHook() {
        YLog.info(tag = TAG, msg = "attached: $packageName / $processName")

        registerAppLifecycle(true) {
            onCreate { application = this }
        }

        hookMediaSession()
        hookTrackChange()
        hookLyricRequest()

        if (shouldPatchMediaSessionToken()) {
            hookMediaNotification()
        } else {
            YLog.info(
                tag = TAG,
                msg = "App " + appVersionName() + " 自带媒体会话，跳过通知令牌补丁"
            )
        }
    }

    /** 简洁版当前安装的 versionName，取不到时返回空串。 */
    private fun appVersionName(): String {
        val context = application ?: hostApplication ?: return ""

        return runCatching {
            context.packageManager
                .getPackageInfo(Constants.MUSIC_PACKAGE_NAME, 0)
                .versionName
                .orEmpty()
        }.getOrDefault("")
    }

    /**
     * 只有 App 还没自带 framework 媒体会话时才补令牌。
     *
     * 版本号按段逐位比较：低于 1.1.5 返回 true（补丁生效，老版本靠它出岛），
     * 1.1.5 及以上返回 false（让 App 自己走）。拿不到版本号按老行为处理。
     */
    private fun shouldPatchMediaSessionToken(): Boolean {
        val current = appVersionName()
            .split('.')
            .mapNotNull { it.toIntOrNull() }

        if (current.isEmpty()) return true

        val gate = VERSION_WITH_OWN_SESSION.split('.').map { it.toInt() }

        for (index in 0 until maxOf(current.size, gate.size)) {
            val left = current.getOrElse(index) { 0 }
            val right = gate.getOrElse(index) { 0 }

            if (left != right) return left < right
        }

        return false
    }

    private fun ensureProvider(): LyriconProvider? {
        provider?.let { return it }

        val context = application ?: hostApplication ?: return null
        val created = LyriconFactory.createProvider(
            context = context,
            providerPackageName = Constants.PROVIDER_PACKAGE_NAME,
            playerPackageName = Constants.MUSIC_PACKAGE_NAME,
            logo = ProviderLogo.fromSvg(Constants.ICON),
            processName = processName
        )
        created.player.setDisplayTranslation(true)
        created.register()
        provider = created

        YLog.info(tag = TAG, msg = "provider registered in process=$processName")
        return created
    }

    private fun hookMediaSession() {
        val sessionClass = "android.media.session.MediaSession".toClass()

        // 会话一构造出来就把令牌存下（这时 App 通常还没发通知）
        sessionClass.declaredConstructors.forEach { constructor ->
            constructor.hook {
                after {
                    captureSessionToken(instanceOrNull)
                }
            }
        }

        val playbackState = sessionClass.declaredMethods.firstOrNull {
            it.name == "setPlaybackState" &&
                    it.parameterTypes.size == 1 &&
                    it.parameterTypes[0] == classOf<PlaybackState>()
        }

        if (playbackState == null) {
            YLog.error(tag = TAG, msg = "setPlaybackState not found")
            return
        }

        playbackState.hook {
            after {
                val state = args[0] as? PlaybackState ?: return@after

                // 只认正在播放的那个会话的令牌，避免闲置会话（state=null）把令牌抢走
                if (state.state == PlaybackState.STATE_PLAYING) {
                    captureSessionToken(instanceOrNull)
                }

                runCatching {
                    if (state.state == PlaybackState.STATE_PLAYING) {
                        pendingPauseJob?.cancel()
                        pendingPauseJob = null

                        deliverPlaybackState(state)
                    } else {
                        pendingPauseJob?.cancel()
                        pendingPauseJob = scope.launch {
                            delay(400.milliseconds)

                            withContext(Dispatchers.Main) {
                                deliverPlaybackState(state)
                            }
                        }
                    }
                }.onFailure {
                    YLog.error(tag = TAG, msg = "setPlaybackState failed", e = it)
                }
            }
        }
    }

    /** 抓取并缓存当前媒体会话令牌，可重复调用。 */
    private fun captureSessionToken(sessionInstance: Any?) {
        val session = sessionInstance ?: return

        val token = runCatching {
            val getter = session.javaClass.methods.firstOrNull {
                it.name == "getSessionToken" && it.parameterCount == 0
            } ?: return
            getter.invoke(session) as? MediaSession.Token
        }.getOrNull() ?: return

        if (sessionToken == null) {
            YLog.info(tag = TAG, msg = "session token captured: " + session.javaClass.name)
        }
        sessionToken = token
    }

    /**
     * 给简洁版自己发的 MediaStyle 通知补上媒体会话令牌。
     *
     * 简洁版是前台服务放媒体通知，实际走的是 `Service.startForeground(...)`，
     * 不一定经过 NotificationManager.notify，所以两条路都要接。
     * 通知是 MediaStyle 且 extras 里没有 android.mediaSession 时，把缓存的令牌塞进去；
     * 令牌还没抓到（会话尚未创建）时原样放过，等下一次通知更新再补。
     */
    private fun hookMediaNotification() {
        val notifyMethods = "android.app.NotificationManager".toClass()
            .declaredMethods
            .filter { method ->
                method.parameterTypes.isNotEmpty() &&
                        method.parameterTypes.last() == Notification::class.java &&
                        (method.name == "notify" || method.name == "notifyAsPackage")
            }

        val foregroundMethods = "android.app.Service".toClass()
            .declaredMethods
            .filter { method ->
                method.name == "startForeground" &&
                        method.parameterTypes.isNotEmpty() &&
                        method.parameterTypes.last() != Notification::class.java &&
                        method.parameterTypes.any { it == Notification::class.java }
            }

        if (notifyMethods.isEmpty() && foregroundMethods.isEmpty()) {
            YLog.error(tag = TAG, msg = "media notification hook target not found")
            return
        }

        (notifyMethods + foregroundMethods).forEach { method ->
            method.hook {
                before {
                    val notification = args.firstOrNull { it is Notification } as? Notification
                        ?: return@before
                    patchMediaSessionToken(notification)
                }
            }
        }

        YLog.info(
            tag = TAG,
            msg = "media notification hooked: notify=" + notifyMethods.size +
                    ", startForeground=" + foregroundMethods.size
        )
    }

    /** 把会话令牌补进 MediaStyle 通知的 extras（已有令牌的绝不覆盖）。 */
    private fun patchMediaSessionToken(notification: Notification) {
        val token = sessionToken ?: return

        val extras: Bundle = notification.extras ?: return
        if (extras.containsKey(EXTRA_MEDIA_SESSION)) return
        if (extras.getString(EXTRA_TEMPLATE) != TEMPLATE_MEDIA_STYLE) return

        runCatching {
            extras.putParcelable(EXTRA_MEDIA_SESSION, token)
        }.onSuccess {
            val now = System.currentTimeMillis()
            if (now - lastPatchedAt > 2000L) {
                lastPatchedAt = now
                YLog.info(tag = TAG, msg = "patched mediaSession token into MediaStyle notification")
            }
        }.onFailure {
            YLog.error(tag = TAG, msg = "patch mediaSession token failed", e = it)
        }
    }

    private fun deliverPlaybackState(state: PlaybackState) {
        ensureProvider()?.player?.setPlaybackState(state)
    }

    private fun hookTrackChange() {
        val sessionClass = "cn.wenyu.bodian.HostMediaSession".toClassOrNull()

        if (sessionClass == null) {
            YLog.error(tag = TAG, msg = "HostMediaSession not found")
            return
        }

        // 兼容两种参数布局，避免 App 升级调整签名后整条取词链路直接失效：
        //   A（1.1.0 及更早）：(long songId, String title, String artist)
        //   B（1.1.5 起）：    (String title, String artist, long songId)
        // 只按"3 个参数 + 恰好 2 个 String + 1 个 Long"识别，不锁死参数位次。
        val trackMethods = sessionClass.declaredMethods.filter { method ->
            val types = method.parameterTypes

            !method.isSynthetic &&
                    types.size == 3 &&
                    types.count { it == classOf<String>() } == 2 &&
                    types.count { it == classOf<Long>() } == 1
        }

        if (trackMethods.isEmpty()) {
            YLog.error(tag = TAG, msg = "HostMediaSession track method not found")
            return
        }

        trackMethods.forEach { trackMethod ->
            // Long 在首位是旧布局，其余为新布局
            val idLeading = trackMethod.parameterTypes[0] == classOf<Long>()
            val layout = if (idLeading) "id-first" else "id-last"

            trackMethod.hook {
                before {
                    pendingSnapshot = snapshotLyricDir()
                }
                after {
                    val title = (if (idLeading) args[1] else args[0]) as? String
                        ?: return@after
                    val artist = (if (idLeading) args[2] else args[1]) as? String

                    val key = title + "|" + (artist ?: "")

                    if (key == lastTrackKey) return@after

                    lastTrackKey = key
                    currentTitle = title
                    currentArtist = artist

                    YLog.info(
                        tag = TAG,
                        msg = "track($layout): " + title + " / " + artist
                    )

                    loadCachedLyric(pendingSnapshot)
                }
            }

            YLog.info(
                tag = TAG,
                msg = "track change hooked: " + trackMethod.name + " (" + layout + ")"
            )
        }
    }

    /**
     * Base64(hex) 形式的密文字段解密。
     */
    private fun decodeEncoded(value: String?): String? {
        if (value.isNullOrBlank()) return null

        return runCatching {
            val hex = String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
            QrcDecrypter.decrypt(hex)
        }.getOrNull()
    }

    /**
     * 记录歌词请求的曲目 ID，供缓存文件名换算。
     */
    private fun hookLyricRequest() {
        val requestClass = "com.tencent.qqmusic.qplayer.openapi.network.song.GetSongLyricApiReq"
            .toClassOrNull()

        if (requestClass == null) {
            YLog.error(tag = TAG, msg = "GetSongLyricApiReq not found")
            return
        }

        val constructors = requestClass.declaredConstructors.filter {
            it.parameterTypes.size >= 3 &&
                    it.parameterTypes[0] == classOf<Long>() &&
                    it.parameterTypes[1] == classOf<String>()
        }

        if (constructors.isEmpty()) {
            YLog.error(tag = TAG, msg = "GetSongLyricApiReq constructor not found")
            return
        }

        constructors.forEach { constructor ->
            constructor.hook {
                after {
                    val songId = args[0] as? Long ?: return@after
                    val songMid = args[1] as? String ?: return@after

                    if (songId <= 0L) return@after

                    val key = songId.toString() + "_" + songMid

                    if (fileNameToSongId.size > 256) fileNameToSongId.clear()

                    fileNameToSongId[key.hashCode()] = songId.toString()
                }
            }
        }

        YLog.info(tag = TAG, msg = "lyric request hooked: " + constructors.size)
    }

    /**
     * 等待 App 写入当前曲目的歌词缓存后读取。
     */
    private fun snapshotLyricDir(): Map<String, Long>? {
        val dir = File(application?.cacheDir, LYRIC_DIR)

        if (!dir.isDirectory) {
            YLog.warn(tag = TAG, msg = "lyric dir missing: " + dir.absolutePath)
            return null
        }

        return dir.listFiles()
            ?.filter { it.isFile }
            ?.associate { it.name to it.lastModified() }
    }

    private fun loadCachedLyric(snapshot: Map<String, Long>?) {
        val dir = File(application?.cacheDir, LYRIC_DIR)

        if (!dir.isDirectory) return

        val before = snapshot ?: emptyMap()

        scope.launch {
            var target: File? = null
            var attempt = 0

            while (attempt < 20 && target == null) {
                delay(200.milliseconds)

                target = dir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 }
                    ?.filter { before[it.name] != it.lastModified() }
                    ?.maxByOrNull { it.lastModified() }

                attempt++
            }

            val file = target
                ?: dir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 }
                    ?.maxByOrNull { it.lastModified() }

            if (file == null) {
                YLog.warn(tag = TAG, msg = "no lyric file for $currentTitle")
                return@launch
            }

            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return@launch
            if (bytes.size <= 4) return@launch

            val json = runCatching {
                String(bytes, 4, bytes.size - 4, Charsets.UTF_16LE)
            }.getOrNull() ?: return@launch

            val payload = runCatching { JSONObject(json) }.getOrNull() ?: return@launch

            val qrcPlain = decodeEncoded(payload.optString("song_qrc_enc_lyric"))

            val translationLines = runCatching {
                val raw = decodeEncoded(payload.optString("song_translate_enc_lyric"))
                    ?: return@runCatching emptyList()

                LrcParser.parse(raw, 0L).lines
                    .ifEmpty { QrcParser.parseLyric(raw).second }
                    .filter { !it.text.isNullOrBlank() }
            }.getOrNull().orEmpty()

            val qrcLines = runCatching {
                qrcPlain?.let { QrcParser.parseLyric(it).second }
            }.getOrNull()?.takeIf { it.isNotEmpty() }

            val lines = if (qrcLines != null) {
                qrcLines.map { line ->
                    RichLyricLine(
                        begin = line.begin,
                        end = line.end,
                        duration = line.duration,
                        text = line.text,
                        words = line.words
                    )
                }
            } else {
                val raw =
                    payload.optString("song_lyric").takeIf { it.isNotBlank() } ?: return@launch

                runCatching {
                    LrcParser.parse(raw, 0L).lines
                        .filter { !it.text.isNullOrBlank() }
                        .map { line ->
                            RichLyricLine(
                                begin = line.begin,
                                end = line.end,
                                duration = line.duration,
                                text = line.text
                            )
                        }
                }.getOrNull().orEmpty()
            }

            if (lines.isEmpty()) {
                YLog.warn(tag = TAG, msg = "empty lyric in " + file.name)
                return@launch
            }

            val title = currentTitle

            val mergedLines = lines.map { line ->
                val translation = translationLines
                    .minByOrNull { kotlin.math.abs(it.begin - line.begin) }
                    ?.takeIf { kotlin.math.abs(it.begin - line.begin) <= 500 }
                    ?.text
                    .takeUnless {
                        it?.trim() == "//"
                    }

                RichLyricLine(
                    begin = line.begin,
                    end = line.end,
                    duration = line.duration,
                    text = line.text,
                    words = line.words,
                    translation = translation
                )
            }

            val realId = file.name.toIntOrNull()?.let { fileNameToSongId[it] }

            val song = Song(
                id = realId ?: file.name,
                name = title,
                artist = currentArtist,
                duration = mergedLines.lastOrNull()?.end ?: 0L,
                lyrics = mergedLines
            )

            val pushKey = song.id + "|" + mergedLines.size + "|" +
                    (mergedLines.firstOrNull()?.text ?: "")

            if (pushKey == lastPushedKey) {
                YLog.debug(tag = TAG, msg = "skip duplicate push: " + pushKey)
                return@launch
            }

            lastPushedKey = pushKey

            withContext(Dispatchers.Main) {
                ensureProvider()?.player?.setSong(song)
            }

            YLog.info(
                tag = TAG,
                msg = "lyrics pushed: " + title + " (" + mergedLines.size + " lines, wordwise=" +
                        mergedLines.any { !it.words.isNullOrEmpty() } + ", translation=" +
                        mergedLines.any { !it.translation.isNullOrBlank() } + "), id=" +
                        (realId ?: file.name) + ", file=" + file.name
            )
        }
    }
}