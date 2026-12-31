// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.hongguotv.core.AccountSession
import com.hongguotv.core.BackupProgress
import com.hongguotv.core.CloudFavoriteOp
import com.hongguotv.core.CloudFavoritesState
import com.hongguotv.core.CloudHistoryClient
import com.hongguotv.core.CloudHistoryState
import com.hongguotv.core.CloudMetadataUnavailableException
import com.hongguotv.core.CloudClockException
import com.hongguotv.core.CloudIdentityException
import com.hongguotv.core.CloudSyncDiagnostics
import com.hongguotv.core.CloudPending
import com.hongguotv.core.PassportDevice
import com.hongguotv.core.PhoneLoginClient
import com.hongguotv.core.QrChallenge
import com.hongguotv.core.QrLoginClient
import com.hongguotv.core.QrLoginResult
import com.hongguotv.core.RequestScope
import com.hongguotv.core.Series
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Account-scoped history, favorites, and durable pull-before-upload queues. */
class OfficialAccountManager(
    context: Context,
    private val library: Library,
    private val changed: () -> Unit,
    private val historyChanged: () -> Unit,
) : AccountHistoryEvents, AccountFavoriteEvents {
    interface QrEvents {
        fun challenge(value: QrChallenge)
        fun state(value: QrLoginResult)
        fun failed(message: String)
        fun signedIn(name: String)
    }
    interface PhoneEvents {
        fun codeSent(maskedMobile: String, retrySeconds: Int)
        fun signedIn(name: String)
        fun failed(message: String, canRetryCode: Boolean = false)
    }
    data class Status(
        val signedIn: Boolean,
        val name: String,
        val syncing: Boolean,
        val pending: Int,
        val message: String,
        val favoritesCount: Int = 0,
        val historyCount: Int = 0,
        val folders: List<String> = emptyList(),
        val hasUnfiledFavorites: Boolean = false,
    )
    private data class Persisted(
        val key: String,
        val json: String,
        val pending: List<CloudPending>,
        val favoritesJson: String?,
        val favoritesPending: List<CloudFavoriteOp>,
    )

    private companion object {
        // A replacement Activity waits behind the previous Activity's last queued commit.
        val disk = Executors.newSingleThreadExecutor(TvStyle.bgThreadFactory("hongguotv-account-store"))
    }
    private val app = context.applicationContext
    private val vault = AccountVault(app)
    private val prefs = app.getSharedPreferences("official-history-v1", Context.MODE_PRIVATE)
    private val favPrefs = app.getSharedPreferences("official-favorites-v1", Context.MODE_PRIVATE)
    private val passportPrefs = app.getSharedPreferences("official-passport-v1", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor(TvStyle.bgThreadFactory("hongguotv-account-sync"))
    private val qrWorker = Executors.newSingleThreadExecutor(TvStyle.bgThreadFactory("hongguotv-account-qr"))
    private val phoneWorker = Executors.newSingleThreadExecutor(TvStyle.bgThreadFactory("hongguotv-account-phone"))
    private val lock = Any()
    private var session: AccountSession? = null
    private var history: CloudHistoryState? = null
    private var favorites: CloudFavoritesState? = null
    @Volatile private var signedInSnapshot = false
    @Volatile private var favoriteFoldersSnapshot: Map<String, String> = emptyMap()
    @Volatile var deferPeriodicSync = false
    private var generation = 0L
    private var historyRevision = 0L
    private var favoritesRevision = 0L
    private var qrGeneration = 0L
    private var phoneGeneration = 0L
    private var syncScope: RequestScope? = null
    private var qrScope: RequestScope? = null
    private var qrFuture: Future<*>? = null
    private var phoneClient: PhoneLoginClient? = null
    private var phoneScope: RequestScope? = null
    private var phoneFuture: Future<*>? = null
    private var syncing = false
    private var syncAgain = false
    private var closing = false
    private var closed = false
    private var message = "未登录"
    private var delayedPending = false
    private val delayedSync = Runnable { delayedPending = false; requestSync() }
    private val periodic = object : Runnable {
        override fun run() {
            if (synchronized(lock) { closed }) return
            if (!deferPeriodicSync) requestSync()
            main.postDelayed(this, 90_000)
        }
    }

    private fun refreshFavoriteFoldersSnapshotLocked() {
        signedInSnapshot = session != null
        val favState = if (signedInSnapshot) favorites else null
        if (favState == null) {
            favoriteFoldersSnapshot = emptyMap()
            return
        }
        val list = favState.series()
        val map = HashMap<String, String>(list.size * 2)
        for (i in list.indices) {
            val id = list[i].id
            val folder = favState.folderOf(id)
            if (folder.isNotEmpty()) map[id] = folder
        }
        favoriteFoldersSnapshot = map
    }

    private fun key(uid: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(uid.toByteArray(Charsets.UTF_8))
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(out)
    }
    private fun notifyChanged() { main.post { if (!synchronized(lock) { closed }) changed() } }
    fun status(): Status = synchronized(lock) {
        val pendingCount = (history?.pending()?.size ?: 0) + (favorites?.pending()?.size ?: 0)
        Status(
            signedIn = session != null,
            name = session?.displayName.orEmpty(),
            syncing = syncing,
            pending = pendingCount,
            message = message,
            favoritesCount = favorites?.series()?.size ?: 0,
            historyCount = history?.history()?.size ?: 0,
            folders = favorites?.folders().orEmpty(),
            hasUnfiledFavorites = favorites?.hasUnfiled() ?: false,
        )
    }
    fun favoritesForFolder(folder: String?): List<Series> = synchronized(lock) {
        favorites?.seriesForFolder(folder) ?: emptyList()
    }
    fun favoriteFolder(seriesId: String): String =
        if (!signedInSnapshot) "" else favoriteFoldersSnapshot[seriesId].orEmpty()

    fun restore(done: () -> Unit) {
        disk.execute {
            val loaded = runCatching {
                val account = vault.load()
                val state = account?.let { value -> prefs.getString(key(value.userId), null)?.let { CloudHistoryState.decode(value.userId, it) } ?: CloudHistoryState(value.userId) }
                val favState = account?.let { value -> favPrefs.getString(key(value.userId), null)?.let { CloudFavoritesState.decode(value.userId, it) } ?: CloudFavoritesState(value.userId) }
                Triple(account, state, favState)
            }
            main.post {
                if (synchronized(lock) { closed }) return@post
                loaded.onSuccess { (account, state, favState) ->
                    synchronized(lock) {
                        session = account; history = state; favorites = favState; generation++; historyRevision++; favoritesRevision++
                        refreshFavoriteFoldersSnapshotLocked()
                        message = if (account == null) "未登录" else "正在核验账号并同步"
                    }
                    if (state != null && favState != null) {
                        library.useAccountHistory(state.history(), state.watched(), this)
                        library.useAccountFavorites(favState.series(), this)
                        historyChanged()
                    }
                }.onFailure { synchronized(lock) { message = "账号资料读取失败，请检查设备安全存储" } }
                changed(); done()
                if (loaded.getOrNull()?.first != null) requestSync()
            }
        }
        main.removeCallbacks(periodic); main.postDelayed(periodic, 90_000)
    }

    private fun capture(expected: Long, includeFavorites: Boolean = true): Persisted? = synchronized(lock) {
        if (closed || generation != expected) return@synchronized null
        val account = session ?: return@synchronized null
        val state = history ?: return@synchronized null
        val favState = favorites ?: return@synchronized null
        Persisted(
            key = key(account.userId),
            json = state.encode(),
            pending = state.pending(),
            favoritesJson = if (includeFavorites) favState.encode() else null,
            favoritesPending = favState.pending(),
        )
    }
    private fun commit(value: Persisted): Boolean =
        prefs.edit().putString(value.key, value.json).commit() &&
            (value.favoritesJson == null || favPrefs.edit().putString(value.key, value.favoritesJson).commit())
    private fun persistAsync(sync: Boolean, prompt: Boolean = false, includeFavorites: Boolean = false) {
        val expected = synchronized(lock) {
            if (closed || session == null) return
            generation
        }
        // Defer JSON serialization + SHA-256 onto the serial disk thread so playback checkpoints take ~0ms on UI thread.
        disk.execute {
            val snapshot = capture(expected, includeFavorites = includeFavorites) ?: return@execute
            val ok = runCatching { commit(snapshot) }.getOrDefault(false)
            if (!ok) synchronized(lock) { if (!closed && generation == expected) message = "本机记录保存失败，稍后重试" }
            notifyChanged()
            if (ok && sync) main.post {
                if (synchronized(lock) { !closed && generation == expected }) {
                    if (prompt) {
                        main.removeCallbacks(delayedSync)
                        delayedPending = false
                        requestSync()
                    } else if (!delayedPending) {
                        delayedPending = true
                        main.postDelayed(delayedSync, 30_000)
                    }
                }
            }
        }
    }
    private fun persistBlocking(expected: Long): Persisted =
        disk.submit<Persisted> {
            val snapshot = capture(expected, includeFavorites = true) ?: throw java.io.IOException("账号已切换")
            if (!commit(snapshot)) throw java.io.IOException("本机记录保存失败")
            snapshot
        }.get(30, TimeUnit.SECONDS)
    private fun publishHistory(expected: Long) {
        val snapshot = synchronized(lock) {
            if (closed || generation != expected) return
            val state = history ?: return
            Triple(historyRevision, state.history(), state.watched())
        }
        main.post {
            val valid = synchronized(lock) { !closed && generation == expected && historyRevision == snapshot.first }
            if (valid) { library.useAccountHistory(snapshot.second, snapshot.third, this); historyChanged(); changed() }
        }
    }

    private fun publishFavorites(expected: Long) {
        val snapshot = synchronized(lock) {
            if (closed || generation != expected) return
            val state = favorites ?: return
            favoritesRevision to state.series()
        }
        main.post {
            val valid = synchronized(lock) { !closed && generation == expected && favoritesRevision == snapshot.first }
            if (valid) { library.useAccountFavorites(snapshot.second, this); historyChanged(); changed() }
        }
    }

    override fun checkpoint(progress: WatchProgress) {
        val updated = synchronized(lock) {
            val state = history ?: return
            if (!state.checkpoint(progress)) false else { historyRevision++; true }
        }
        if (updated) persistAsync(true)
    }
    override fun remove(id: String) {
        synchronized(lock) { history?.remove(id) ?: return; historyRevision++ }
        persistAsync(false)
    }
    override fun clear() {
        synchronized(lock) { history?.clear() ?: return; historyRevision++ }
        persistAsync(false)
    }
    override fun setWatched(id: String, value: Boolean) {
        synchronized(lock) { history?.setWatched(id, value) ?: return; historyRevision++ }
        persistAsync(false)
    }
    override fun setFavorite(series: Series, add: Boolean) {
        val updated = synchronized(lock) {
            val state = favorites ?: return
            if (!state.setFavorite(series, add)) false else { favoritesRevision++; refreshFavoriteFoldersSnapshotLocked(); true }
        }
        if (updated) persistAsync(sync = true, prompt = true, includeFavorites = true)
    }
    fun importGuest(): Int {
        val guestHistory = library.snapshot().history
        val guestFavs = library.guestFavorites()
        var historyMerged = 0
        var favMerged = 0
        val expected = synchronized(lock) {
            historyMerged = history?.importLocal(guestHistory)?.also { if (it > 0) historyRevision++ } ?: 0
            favMerged = favorites?.importLocal(guestFavs)?.also { if (it > 0) { favoritesRevision++; refreshFavoriteFoldersSnapshotLocked() } } ?: 0
            generation
        }
        if (historyMerged > 0) publishHistory(expected)
        if (favMerged > 0) publishFavorites(expected)
        val total = historyMerged + favMerged
        if (total > 0) persistAsync(sync = true, prompt = favMerged > 0, includeFavorites = favMerged > 0)
        return total
    }

    fun requestSync() {
        val request = synchronized(lock) {
            if (closed || closing || session == null || history == null || favorites == null) return
            if (syncing) { syncAgain = true; return }
            syncing = true; syncAgain = false; message = "正在同步收藏与观看记录"
            val scope = RequestScope(); syncScope = scope
            Triple(generation, session!!, scope)
        }
        notifyChanged()
        worker.execute {
            val (expected, account, scope) = request
            var ok = false
            var stage = "登录状态核验"
            var historyFailure: Throwable? = null
            var favoritesFailure: Throwable? = null
            var deferredHistoryCount = 0
            try {
                scope.run {
                    val api = CloudHistoryClient(account)
                    api.verifyIdentity()
                    var committed = persistBlocking(expected)
                    try {
                        stage = "云端记录读取"
                        val remote = api.readHistory()
                        synchronized(lock) {
                            if (closed || generation != expected) throw java.io.IOException("账号已切换")
                            history!!.mergeRemote(remote); historyRevision++
                        }
                        stage = "本机记录保存"
                        committed = persistBlocking(expected)
                        publishHistory(expected)
                        val deferred = mutableSetOf<Long>()
                        while (true) {
                            RequestScope.ensureActive()
                            val pending = committed.pending.firstOrNull { it.sequence !in deferred } ?: break
                            val current = synchronized(lock) { if (closed || generation != expected) null else history?.pending()?.firstOrNull { it.sequence == pending.sequence } }
                            if (current != null) {
                                try {
                                    stage = "观看进度上传"
                                    api.upload(current.progress)
                                    synchronized(lock) {
                                        if (closed || generation != expected) throw java.io.IOException("账号已切换")
                                        history!!.acknowledge(current.sequence); historyRevision++
                                    }
                                } catch (_: CloudMetadataUnavailableException) {
                                    deferred += current.sequence
                                }
                            }
                            stage = "本机记录保存"
                            committed = persistBlocking(expected)
                        }
                        deferredHistoryCount = deferred.size
                    } catch (error: Exception) {
                        RequestScope.ensureActive()
                        if (error is CloudClockException || error is CloudIdentityException) throw error
                        historyFailure = error
                    }
                    try {
                        for (pendingFav in committed.favoritesPending) {
                            RequestScope.ensureActive()
                            val currentFav = synchronized(lock) {
                                if (closed || generation != expected) null
                                else favorites?.pending()?.firstOrNull { it.sequence == pendingFav.sequence }
                            } ?: continue
                            stage = "云端收藏更新"
                            api.setFavorite(currentFav.series.id, currentFav.add)
                            synchronized(lock) {
                                if (closed || generation != expected) throw java.io.IOException("账号已切换")
                                favorites!!.acknowledge(currentFav.sequence); favoritesRevision++
                            }
                            stage = "本机收藏保存"
                            committed = persistBlocking(expected)
                        }
                        stage = "云端收藏读取"
                        val remoteFavorites = api.readFavorites()
                        synchronized(lock) {
                            if (closed || generation != expected) throw java.io.IOException("账号已切换")
                            favorites!!.replaceRemote(remoteFavorites); favoritesRevision++
                            refreshFavoriteFoldersSnapshotLocked()
                        }
                        stage = "本机收藏保存"
                        persistBlocking(expected)
                        publishFavorites(expected)
                    } catch (error: Exception) {
                        RequestScope.ensureActive()
                        if (error is CloudClockException || error is CloudIdentityException) throw error
                        favoritesFailure = error
                    }
                    ok = true
                }
            } catch (_: CloudClockException) {
                synchronized(lock) { if (!closed && generation == expected) message = "电视时间不准确，请校准后重试" }
            } catch (_: CloudIdentityException) {
                synchronized(lock) { if (!closed && generation == expected) message = "红果云端账号验证未通过，记录已保留" }
            } catch (error: Exception) {
                val detail = CloudSyncDiagnostics.describe(error)
                synchronized(lock) { if (!closed && generation == expected) message = "$stage 未完成（$detail），进度已保留" }
            } finally {
                val (again, scheduleBackoff) = synchronized(lock) {
                    if (closed || generation != expected) (false to false) else {
                        syncing = false; syncScope = null
                        val hasPending = !(history?.pending().isNullOrEmpty() && favorites?.pending().isNullOrEmpty())
                        if (ok) {
                            message = when {
                                historyFailure == null && favoritesFailure == null ->
                                    when {
                                        deferredHistoryCount > 0 -> "部分进度等待确认剧集资料"
                                        hasPending && syncAgain -> "正在继续同步最新变更"
                                        else -> "已同步收藏与观看记录"
                                    }
                                historyFailure == null && favoritesFailure != null ->
                                    "观看记录已同步 · 收藏同步未完成（${CloudSyncDiagnostics.describe(favoritesFailure!!)}）"
                                historyFailure != null && favoritesFailure == null ->
                                    "收藏已同步 · 观看记录同步未完成（${CloudSyncDiagnostics.describe(historyFailure!!)}）"
                                else ->
                                    "同步未完成（${CloudSyncDiagnostics.describe(historyFailure!!)}），记录已保留"
                            }
                        }
                        val hadSyncAgain = syncAgain
                        syncAgain = false
                        val immediate = ok && hadSyncAgain
                        val backoff = !immediate && !closing && session != null &&
                            (hadSyncAgain || (!ok && hasPending) || (historyFailure != null || favoritesFailure != null) && hasPending)
                        immediate to backoff
                    }
                }
                notifyChanged()
                if (again) {
                    main.post { requestSync() }
                } else if (scheduleBackoff) {
                    main.post {
                        synchronized(lock) {
                            if (!closed && !closing && session != null && !syncing && !delayedPending) {
                                delayedPending = true
                                main.postDelayed(delayedSync, 30_000)
                            }
                        }
                    }
                }
            }
        }
    }

    fun startQr(events: QrEvents) {
        cancelPhoneLogin()
        cancelQr()
        val attempt = synchronized(lock) {
            if (closed || closing || session != null) {
                main.post { events.failed("当前状态暂不可扫码登录") }
                return
            }
            val scope = RequestScope(); qrScope = scope
            ++qrGeneration to scope
        }
        val submitted = try {
            qrWorker.submit {
                val (number, scope) = attempt
                val client = QrLoginClient()
                fun current() = synchronized(lock) { !closed && !closing && session == null && qrGeneration == number }
                fun ui(action: () -> Unit) { main.post { if (current()) action() } }
                try {
                    scope.run {
                        val challenge = client.start()
                        ui { events.challenge(challenge) }
                        while (current()) {
                            Thread.sleep(1800)
                            val result = try { client.poll() } catch (error: java.io.IOException) {
                                RequestScope.ensureActive()
                                if (System.currentTimeMillis() >= challenge.expiresAt) throw error
                                ui { events.failed("连接暂时中断，正在重试") }
                                continue
                            }
                            when (result.state) {
                                QrLoginResult.WAITING, QrLoginResult.SCANNED -> ui { events.state(result.state) }
                                QrLoginResult.SIGNED_IN -> {
                                    val account = checkNotNull(result.session)
                                    disk.execute {
                                        val success = runCatching {
                                            synchronized(lock) {
                                                check(!closed && !closing && session == null && qrGeneration == number)
                                                val state = prefs.getString(key(account.userId), null)?.let { CloudHistoryState.decode(account.userId, it) }
                                                    ?: CloudHistoryState(account.userId)
                                                val favState = favPrefs.getString(key(account.userId), null)?.let { CloudFavoritesState.decode(account.userId, it) }
                                                    ?: CloudFavoritesState(account.userId)
                                                vault.save(account)
                                                session = account; history = state; favorites = favState
                                                generation++; historyRevision++; favoritesRevision++; qrScope = null
                                                refreshFavoriteFoldersSnapshotLocked()
                                                message = "正在同步收藏与观看记录"
                                            }
                                        }.isSuccess
                                        if (success) {
                                            val expected = synchronized(lock) { generation }
                                            publishHistory(expected)
                                            publishFavorites(expected)
                                            main.post { if (!synchronized(lock) { closed }) { events.signedIn(account.displayName); changed(); requestSync() } }
                                        } else ui { events.failed("账号保存失败，请重试") }
                                    }
                                    break
                                }
                                QrLoginResult.EXPIRED, QrLoginResult.CANCELLED -> { ui { events.state(result.state) }; break }
                            }
                        }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (_: Exception) {
                    ui { events.failed("扫码登录暂不可用，请重新获取二维码") }
                } finally { client.cancel() }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            main.post { events.failed("扫码登录暂不可用，请重试") }
            return
        }
        synchronized(lock) {
            if (closed || closing || session != null || qrGeneration != attempt.first) {
                submitted.cancel(true)
            } else {
                qrFuture = submitted
            }
        }
    }
    fun cancelQr() {
        val oldScope: RequestScope?
        val oldFuture: java.util.concurrent.Future<*>?
        synchronized(lock) {
            qrGeneration++
            oldScope = qrScope; qrScope = null
            oldFuture = qrFuture; qrFuture = null
        }
        oldScope?.cancel()
        oldFuture?.cancel(true)
    }

    fun sendPhoneCode(countryCode: String, number: String, events: PhoneEvents) {
        cancelQr()
        val oldScope: RequestScope?
        val oldFuture: java.util.concurrent.Future<*>?
        val attempt = synchronized(lock) {
            if (closed || closing || session != null) {
                main.post { events.failed("当前状态暂不可发送验证码", canRetryCode = false) }
                return
            }
            oldScope = phoneScope
            oldFuture = phoneFuture
            val scope = RequestScope()
            phoneScope = scope
            phoneFuture = null
            Triple(++phoneGeneration, scope, phoneClient)
        }
        oldScope?.cancel()
        oldFuture?.cancel(true)
        val submitted = try {
            phoneWorker.submit {
                val (numberGen, scope, existingClient) = attempt
                fun current() = synchronized(lock) { !closed && !closing && session == null && phoneGeneration == numberGen }
                fun ui(action: () -> Unit) { main.post { if (current()) action() } }
                try {
                    val client = existingClient ?: run {
                        val savedDevice = passportPrefs.getString("intl_device", null)?.let(PassportDevice::decode)
                        val created = PhoneLoginClient(
                            intlDevice = savedDevice,
                            onIntlDevice = { dev -> passportPrefs.edit().putString("intl_device", dev.encode()).apply() },
                        )
                        synchronized(lock) {
                            if (closed || closing || session != null || phoneGeneration != numberGen) {
                                created.cancel()
                                return@submit
                            }
                            phoneClient ?: created.also { phoneClient = it }
                        }
                    }
                    val sent = scope.run { client.sendCode(countryCode, number) }
                    ui { events.codeSent(sent.maskedMobile, sent.retrySeconds) }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (error: IllegalArgumentException) {
                    ui { events.failed(error.message ?: "手机号或区号格式有误", canRetryCode = false) }
                } catch (error: PhoneLoginClient.Failure) {
                    ui { events.failed(error.message ?: "验证码发送失败，请稍后重试", canRetryCode = error.canRetryCode) }
                } catch (_: Exception) {
                    ui { events.failed("验证码发送失败，请检查网络或改用扫码登录", canRetryCode = false) }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            main.post { events.failed("验证码发送失败，请稍后重试", canRetryCode = false) }
            return
        }
        synchronized(lock) {
            if (closed || closing || session != null || phoneGeneration != attempt.first) {
                submitted.cancel(true)
            } else {
                phoneFuture = submitted
            }
        }
    }

    fun verifyPhoneCode(code: String, events: PhoneEvents) {
        val oldScope: RequestScope?
        val oldFuture: java.util.concurrent.Future<*>?
        val attempt = synchronized(lock) {
            if (closed || closing || session != null) {
                main.post { events.failed("当前状态暂不可验证登录", canRetryCode = false) }
                return
            }
            val client = phoneClient
            if (client == null) {
                main.post { events.failed("请先获取短信验证码", canRetryCode = false) }
                return
            }
            oldScope = phoneScope
            oldFuture = phoneFuture
            val scope = RequestScope()
            phoneScope = scope
            phoneFuture = null
            Triple(++phoneGeneration, scope, client)
        }
        oldScope?.cancel()
        oldFuture?.cancel(true)
        val submitted = try {
            phoneWorker.submit {
                val (numberGen, scope, client) = attempt
                fun current() = synchronized(lock) { !closed && !closing && session == null && phoneGeneration == numberGen }
                fun ui(action: () -> Unit) { main.post { if (current()) action() } }
                try {
                    val account = scope.run { client.verifyCode(code) }
                    disk.execute {
                        val success = runCatching {
                            synchronized(lock) {
                                check(!closed && !closing && session == null && phoneGeneration == numberGen)
                                val state = prefs.getString(key(account.userId), null)?.let { CloudHistoryState.decode(account.userId, it) }
                                    ?: CloudHistoryState(account.userId)
                                val favState = favPrefs.getString(key(account.userId), null)?.let { CloudFavoritesState.decode(account.userId, it) }
                                    ?: CloudFavoritesState(account.userId)
                                vault.save(account)
                                session = account; history = state; favorites = favState
                                generation++; historyRevision++; favoritesRevision++; phoneScope = null; phoneClient = null
                                refreshFavoriteFoldersSnapshotLocked()
                                message = "正在同步收藏与观看记录"
                            }
                        }.isSuccess
                        if (success) {
                            val expected = synchronized(lock) { generation }
                            publishHistory(expected)
                            publishFavorites(expected)
                            main.post { if (!synchronized(lock) { closed }) { events.signedIn(account.displayName); changed(); requestSync() } }
                        } else ui { events.failed("账号保存失败，请重试", canRetryCode = false) }
                    }
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } catch (error: PhoneLoginClient.Failure) {
                    ui { events.failed(error.message ?: "验证码验证失败，请重试", canRetryCode = error.canRetryCode) }
                } catch (_: Exception) {
                    ui { events.failed("登录未完成，请检查网络后重试", canRetryCode = true) }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            main.post { events.failed("登录未完成，请重试", canRetryCode = false) }
            return
        }
        synchronized(lock) {
            if (closed || closing || session != null || phoneGeneration != attempt.first) {
                submitted.cancel(true)
            } else {
                phoneFuture = submitted
            }
        }
    }

    fun cancelPhoneLogin() {
        val oldScope: RequestScope?
        val oldFuture: java.util.concurrent.Future<*>?
        val oldClient: PhoneLoginClient?
        synchronized(lock) {
            phoneGeneration++
            oldScope = phoneScope; phoneScope = null
            oldFuture = phoneFuture; phoneFuture = null
            oldClient = phoneClient; phoneClient = null
        }
        oldScope?.cancel()
        oldFuture?.cancel(true)
        oldClient?.cancel()
    }

    fun logout(done: (Boolean) -> Unit) {
        cancelQr()
        cancelPhoneLogin()
        main.removeCallbacks(delayedSync)
        synchronized(lock) {
            if (closed || closing) {
                main.post { done(false) }
                return
            }
            val account = session
            val state = history
            val favState = favorites
            if (account == null || state == null || favState == null) {
                main.post { done(true) }
                return
            }
            closing = true; delayedPending = false; generation++; syncScope?.cancel(); syncScope = null; syncing = false; syncAgain = false
            message = "正在退出账号"
            val accountKey = key(account.userId)
            val historyJson = state.encode()
            val favJson = favState.encode()
            disk.execute {
                val ok = runCatching {
                    check(prefs.edit().putString(accountKey, historyJson).commit())
                    check(favPrefs.edit().putString(accountKey, favJson).commit())
                    vault.clear()
                }.isSuccess
                main.post {
                    synchronized(lock) {
                        if (closed) return@post
                        closing = false
                        if (ok) {
                            session = null; history = null; favorites = null
                            historyRevision++; favoritesRevision++; refreshFavoriteFoldersSnapshotLocked(); message = "未登录"
                        } else {
                            message = "退出未完成，请重试"
                            val hasPending = !(history?.pending().isNullOrEmpty() && favorites?.pending().isNullOrEmpty())
                            if (session != null && !syncing && hasPending && !delayedPending) {
                                delayedPending = true
                                main.postDelayed(delayedSync, 30_000)
                            }
                        }
                    }
                    if (ok) { library.useGuestHistory(); library.useGuestFavorites(); historyChanged() }
                    changed(); done(ok)
                }
            }
        }
        notifyChanged()
    }

    fun close() {
        cancelQr()
        cancelPhoneLogin()
        synchronized(lock) {
            capture(generation)?.let { snapshot -> disk.execute { runCatching { commit(snapshot) } } }
            closed = true; generation++; syncScope?.cancel(); syncScope = null
        }
        main.removeCallbacks(delayedSync); main.removeCallbacks(periodic)
        delayedPending = false
        worker.shutdownNow(); qrWorker.shutdownNow(); phoneWorker.shutdownNow()
    }
}
