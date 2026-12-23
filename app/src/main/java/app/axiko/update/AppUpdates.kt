package app.axiko.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import app.axiko.MainActivity
import app.axiko.R
import app.axiko.core.Pages
import app.axiko.store.StoreFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** Checks releases and prepares verified APKs. Installation belongs to the foreground shell. */
internal class AppUpdates(
    context: Context,
    private val source: UpdateSource,
    private val expectedSignerSha256: String,
    private val now: () -> Long = System::currentTimeMillis,
    supportedPackage: String = "app.axiko",
    private val publish: (JSONObject) -> Unit = { Pages.broadcast("update.changed", it.toString()) },
) {
    private val app = context.applicationContext
    private val daemon = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "axiko-app-update").apply { isDaemon = true }
    }
    private val lock = Any()
    private val prefs = app.getSharedPreferences("axiko.app-updates", Context.MODE_PRIVATE)
    private val downloadDir = File(app.cacheDir, "app-updates")
    @Suppress("DEPRECATION")
    private val installed = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
    private val installedVersion = installed.versionName.orEmpty()
    private val abis = Build.SUPPORTED_ABIS.toList()
    private val restriction = when {
        installed.packageName != supportedPackage -> "package"
        UpdateVersion.parse(installedVersion) == null -> "version"
        !hasExpectedSigner(installed) -> "signer"
        else -> null
    }
    private var lastAttempt = prefs.getLong("lastAttempt", 0)
    private var failure = prefs.getString("failure", null)
    private var lastSuccess = prefs.getLong("lastSuccess", if (failure == null) lastAttempt else 0)
    private var retryAt = prefs.getLong("retryAt", 0)
    private var retryCount = prefs.getInt("retryCount", 0)
    private var retryCheck: ScheduledFuture<*>? = null
    private var online: Network? = null
    private var wifi: Network? = null
    private var reconnectDuringCheck = false
    private var inspection = prefs.getString("release", null)?.let { saved ->
        runCatching { UpdateProtocol.inspect(if (saved.isEmpty()) null else JSONObject(saved), installedVersion, abis, restriction) }.getOrNull()
    } ?: when (restriction) {
        "package", "version", "signer" -> UpdateInspection("unavailable", restriction)
        else -> UpdateInspection("idle")
    }
    private val checkListeners = mutableListOf<(JSONObject) -> Unit>()
    private var checking = false
    private var installStage: String? = null
    private var downloadFailure: String? = null
    private var preview: JSONArray? = null
    private var previewError = false
    private val historyLock = Any()
    private var cachedHistory: Pair<UpdateRelease, JSONArray>? = null

    private class Transfer(val request: UpdateDownload, val network: Network?) {
        var stage = "downloading"
        var received = 0L
        var speed = 0L
    }

    private var transfer: Transfer? = null

    private fun fileFor(offer: UpdateOffer) = File(downloadDir, "${offer.asset.sha256}.apk")
    private fun partial(offer: UpdateOffer) = File(downloadDir, "${offer.asset.sha256}.part.apk")
    private fun cached(offer: UpdateOffer) = fileFor(offer).length() == offer.asset.bytes
    private fun skipped(version: String) = prefs.getString("skip", null) == version
    private fun paused(offer: UpdateOffer) = prefs.getString("paused", null) == offer.asset.sha256
    private fun remindAt(version: String) =
        if (prefs.getString("snoozed", null) == version) prefs.getLong("remindAt", 0) else 0L

    fun state(): JSONObject = synchronized(lock) {
        val offer = inspection.offer
        val active = transfer
        val stage = active?.stage ?: installStage
        val status = when {
            checking -> "checking"
            stage != null -> "downloading"
            failure != null -> "error"
            else -> inspection.status
        }
        val downloaded = offer != null && cached(offer)
        JSONObject().put("status", status).put("installedVersion", installedVersion)
            .put("canInstall", offer != null && !checking && stage == null)
            .put("downloaded", downloaded).put("autoDownload", prefs.getBoolean("wifi", false))
            .put("code", failure ?: inspection.code).put("downloadError", downloadFailure)
            .put("stage", stage).put("automatic", active?.network != null)
            .apply {
                if (lastAttempt > 0) put("checkedAt", lastAttempt)
                if (lastSuccess > 0) put("lastSuccessAt", lastSuccess)
                if (failure == "network" && retryAt > 0) put("retryAt", retryAt)
                inspection.release?.let {
                    put("version", it.version).put("notes", it.notes).put("url", it.url)
                    put("skipped", skipped(it.version))
                    val next = remindAt(it.version)
                    if (next > now()) put("remindAt", next)
                }
                if (offer != null) {
                    put("bytes", offer.asset.bytes)
                    put("receivedBytes", when {
                        downloaded -> offer.asset.bytes
                        active != null -> active.received
                        else -> partial(offer).length().coerceAtMost(offer.asset.bytes)
                    })
                    put("bytesPerSecond", active?.speed ?: 0L)
                    put("paused", !downloaded && active == null && paused(offer))
                    put("agentBusy", UpdateInstaller.agentBusy())
                    if (downloaded) put("affected", preview).put("previewError", previewError)
                }
            }
    }

    /** Fetch optional notes on demand, off the UI thread, independently of the trusted APK offer. */
    fun history(version: String): JSONArray = synchronized(historyLock) {
        val release = synchronized(lock) { inspection.release }?.takeIf { it.version == version }
            ?: return@synchronized JSONArray()
        // A successful check creates a new release, even if an earlier history lookup failed offline.
        cachedHistory?.takeIf { it.first === release }?.second ?: UpdateHistory.load(installedVersion, release)
            .also { cachedHistory = release to it }
    }

    fun remind(version: String, mode: String): Boolean {
        synchronized(lock) {
            if (inspection.offer?.release?.version != version) return false
            val change = prefs.edit().remove("skip").remove("snoozed").remove("remindAt")
            when (mode) {
                "skip" -> change.putString("skip", version)
                "tomorrow" -> change.putString("snoozed", version).putLong("remindAt", now() + DAY_MS)
                "clear" -> Unit
                else -> return false
            }
            change.apply()
            if (mode == "skip") stopAutomatic()
        }
        announce()
        if (mode == "clear") prepareIfNeeded()
        return true
    }

    fun autoDownload(enabled: Boolean): Boolean {
        synchronized(lock) {
            prefs.edit().putBoolean("wifi", enabled).apply()
            if (!enabled) stopAutomatic()
        }
        announce()
        if (enabled) check(manual = false)
        return true
    }

    private fun stopAutomatic() {
        transfer?.takeIf { it.network != null && it.stage == "downloading" }?.let {
            it.request.cancel()
        }
    }

    /** Only transitions to a validated default network trigger recovery. */
    fun networkChanged(network: Network, caps: NetworkCapabilities?) {
        val valid = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val wifiOnly = valid && caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val retry = synchronized(lock) {
            if (!valid && online != network) return
            val previous = online
            val priorWifi = wifi
            online = network.takeIf { valid }
            wifi = network.takeIf { wifiOnly }
            if (previous == online && priorWifi == wifi) return
            if (transfer?.network != wifi) stopAutomatic()
            if (wifiOnly && downloadFailure == "network") downloadFailure = null
            val restored = valid && previous != online
            if (restored && checking) reconnectDuringCheck = true
            restored && failure == "network"
        }
        if (retry) check(manual = false, reconnected = true)
        else if (wifiOnly && prefs.getBoolean("wifi", false)) check(manual = false)
    }

    fun check(manual: Boolean, reconnected: Boolean = false, onComplete: ((JSONObject) -> Unit)? = null) {
        val started = synchronized(lock) {
            if (checking) {
                if (onComplete != null) checkListeners.add(onComplete)
                return
            }
            val current = now()
            val due = dueAfterCheck(failure, lastSuccess, lastAttempt, retryAt, current, reconnected)
            if (transfer != null || installStage != null || restriction == "package" || restriction == "version" ||
                (!manual && !due)
            ) false else {
                checking = true
                reconnectDuringCheck = false
                retryCheck?.cancel(false)
                if (onComplete != null) checkListeners.add(onComplete)
                lastAttempt = current
                prefs.edit().putLong("lastSuccess", lastSuccess).putLong("lastAttempt", current).apply()
                true
            }
        }
        if (!started) {
            onComplete?.invoke(state())
            prepareIfNeeded()
            return
        }
        announce()
        daemon.execute {
            val result = runCatching {
                val release = source.latest()
                UpdateProtocol.inspect(release, installedVersion, abis, restriction) to release?.toString().orEmpty()
            }
            val listeners = synchronized(lock) {
                result.fold(
                    onSuccess = { (answer, release) ->
                        if (inspection.offer != answer.offer) {
                            preview = null
                            previewError = false
                        }
                        inspection = answer
                        downloadFailure = null
                        failure = null
                        lastSuccess = now()
                        retryCount = 0
                        retryAt = 0
                        prefs.edit().putString("release", release).remove("failure").putLong("lastSuccess", lastSuccess)
                            .remove("retryCount").remove("retryAt").apply()
                    },
                    onFailure = { error ->
                        failure = (error as? UpdateFailure)?.code ?: "network"
                        if (failure == "network") {
                            val pause = if (reconnectDuringCheck && online != null) 0L else retryDelay(retryCount)
                            retryCount = (retryCount + 1).coerceAtMost(4)
                            retryAt = now() + pause
                            scheduleCheck(pause)
                        }
                        prefs.edit().putString("failure", failure).putLong("retryAt", retryAt)
                            .putInt("retryCount", retryCount).putLong("lastSuccess", lastSuccess).apply()
                    },
                )
                checking = false
                checkListeners.toList().also { checkListeners.clear() }
            }
            val snapshot = state()
            announce(snapshot)
            listeners.forEach { listener -> runCatching { listener(snapshot) } }
            if (!manual && listeners.isEmpty()) MainActivity.current?.let { activity ->
                activity.runOnUiThread { activity.offerAppUpdate() }
            }
            if (result.isSuccess) prepareIfNeeded()
        }
    }

    private fun scheduleCheck(delay: Long) {
        retryCheck?.cancel(false)
        retryCheck = daemon.schedule({
            if (synchronized(lock) { failure == "network" && online != null }) check(manual = false)
        }, delay, TimeUnit.MILLISECONDS)
    }

    /** Restore the report for a verified cache, or prefetch over a bound Wi-Fi connection. */
    private fun prepareIfNeeded() {
        synchronized(lock) {
            val offer = inspection.offer ?: return
            if (checking || transfer != null || installStage != null || downloadFailure != null) return
            if (cached(offer)) {
                if (preview == null && !previewError) start(offer, null, cachedOnly = true)
            } else if (failure == null && prefs.getBoolean("wifi", false) && !skipped(offer.release.version) && !paused(offer)) {
                wifi?.let { start(offer, it) }
            }
        }
    }

    fun cancel(version: String): Boolean {
        synchronized(lock) {
            val active = transfer ?: return false
            val offer = inspection.offer ?: return false
            if (offer.release.version != version || active.stage != "downloading") return false
            prefs.edit().putString("paused", offer.asset.sha256).apply()
            active.request.cancel()
        }
        return true
    }

    fun installStage(value: String?) {
        synchronized(lock) {
            if (installStage == value) return
            installStage = value
        }
        announce()
    }

    fun prepare(version: String, onComplete: ((Result<File>) -> Unit)? = null): Boolean = synchronized(lock) {
        val offer = inspection.offer ?: return false
        if (checking || transfer != null || (installStage != null && onComplete == null) || offer.release.version != version) return false
        prefs.edit().remove("paused").apply()
        start(offer, null, onComplete = onComplete)
        true
    }

    /** Called with lock held. One transfer owns the digest-specific partial and cached files. */
    private fun start(offer: UpdateOffer, network: Network?, cachedOnly: Boolean = false, onComplete: ((Result<File>) -> Unit)? = null) {
        val request = UpdateDownload(if (network == null) source else source.onNetwork(network))
        val active = Transfer(request, network)
        if (cached(offer)) active.stage = "verifying"
        active.received = partial(offer).length()
        transfer = active
        downloadFailure = null
        daemon.execute {
            announce()
            val result = runCatching { download(offer, active, cachedOnly) }.recoverCatching { error ->
                throw if (error is UpdateFailure) error else UpdateFailure("storage", error)
            }
            val restart = synchronized(lock) {
                val code = (result.exceptionOrNull() as? UpdateFailure)?.code
                transfer = null
                downloadFailure = code?.takeUnless { it == "cancelled" }
                code == "cancelled" && active.network != null
            }
            announce()
            onComplete?.invoke(result)
            if (restart) prepareIfNeeded()
        }
    }

    private fun announce(snapshot: JSONObject = state()) {
        runCatching { publish(snapshot) }
    }

    private fun download(offer: UpdateOffer, active: Transfer, cachedOnly: Boolean): File {
        if (!downloadDir.isDirectory && !downloadDir.mkdirs()) throw UpdateFailure("storage")
        val asset = offer.asset
        val cached = fileFor(offer)
        val temp = partial(offer)
        val useCache = cached.isFile
        if (useCache && (cached.length() != asset.bytes || StoreFormat.sha256(cached) != asset.sha256)) {
            cached.delete()
            throw UpdateFailure("hash")
        }
        if (!useCache) {
            if (cachedOnly) throw UpdateFailure("cancelled")
            active.request.fetch(asset, temp, progress = { received, speed ->
                synchronized(lock) {
                    active.received = received
                    active.speed = speed
                }
            }, verifying = {
                synchronized(lock) { active.stage = "verifying"; active.speed = 0 }
                announce()
            })
        }
        val candidate = if (useCache) cached else temp
        try {
            verifyApk(candidate, offer)
        } catch (error: Exception) {
            candidate.delete()
            throw error
        }
        if (candidate == temp && !temp.renameTo(cached)) throw UpdateFailure("storage")
        synchronized(lock) { active.stage = "preview" }
        announce()
        val report = runCatching { UpdatePreflight.inspect(app, cached) }
        synchronized(lock) {
            preview = report.getOrNull()
            previewError = report.isFailure
        }
        downloadDir.listFiles()?.filter { it != cached }?.forEach(File::delete)
        return cached
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(file: File, offer: UpdateOffer) {
        val info = app.packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw UpdateFailure("apk")
        if (info.packageName != installed.packageName) throw UpdateFailure("package")
        if (!hasExpectedSigner(info)) throw UpdateFailure("signer")
        if (info.versionName != offer.release.version || info.longVersionCode <= installed.longVersionCode ||
            (info.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) > Build.VERSION.SDK_INT
        ) throw UpdateFailure("version")
        val packagedAbis = ZipFile(file).use { apk ->
            apk.entries().asSequence().mapNotNull { entry ->
                entry.name.takeIf { it.startsWith("lib/") && it.endsWith(".so") }
                    ?.substringAfter("lib/")?.substringBefore('/')
            }.toSet()
        }
        if (abis.none { it in packagedAbis } || offer.asset.abi?.let { it !in packagedAbis } == true) {
            throw UpdateFailure("abi")
        }
    }

    private fun hasExpectedSigner(info: PackageInfo): Boolean =
        info.signingInfo?.apkContentsSigners?.singleOrNull()?.let { signer ->
            StoreFormat.sha256(signer.toByteArray()) == expectedSignerSha256
        } == true

    companion object {
        @Volatile private var instance: AppUpdates? = null
        private const val DAY_MS = 24 * 60 * 60 * 1000L

        fun get(context: Context): AppUpdates = instance ?: synchronized(this) {
            instance ?: AppUpdates(context, GitHubUpdateSource(), context.getString(R.string.update_signer_sha256))
                .also { instance = it }
        }

        internal fun retryDelay(failures: Int): Long =
            longArrayOf(60_000L, 300_000L, 900_000L, 3_600_000L)[failures.coerceIn(0, 3)]

        internal fun dueAfterCheck(
            failure: String?, lastSuccess: Long, lastAttempt: Long, retryAt: Long, now: Long, reconnected: Boolean,
        ): Boolean = when (failure) {
            "network" -> reconnected || now >= retryAt || now < lastAttempt
            null -> checkDue(lastSuccess, now)
            else -> checkDue(lastAttempt, now)
        }

        internal fun checkDue(lastAttempt: Long, now: Long): Boolean =
            lastAttempt <= 0 || now < lastAttempt || now - lastAttempt >= DAY_MS
    }
}
