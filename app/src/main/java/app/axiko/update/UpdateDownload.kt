package app.axiko.update

import app.axiko.store.StoreFormat
import okhttp3.Call
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** One APK transfer. The caller promotes the result only after checking its Android package and signer. */
internal class UpdateDownload(private val source: UpdateSource) {
    @Volatile private var cancelled = false
    @Volatile private var call: Call? = null
    @Volatile private var input: InputStream? = null

    fun cancel() {
        cancelled = true
        val active = call
        if (active != null) active.cancel() else runCatching { input?.close() }
    }

    private fun ensureActive() {
        if (cancelled) throw UpdateFailure("cancelled")
    }

    /** The partial file belongs to this asset's digest, so a process restart can resume the same bytes. */
    fun fetch(
        asset: UpdateAsset,
        partial: File,
        progress: (bytes: Long, bytesPerSecond: Long) -> Unit,
        verifying: () -> Unit,
    ) {
        try {
            ensureActive()
            if (partial.length() > asset.bytes && !partial.delete()) throw UpdateFailure("storage")
            val saved = partial.length()
            progress(saved, 0)
            if (saved < asset.bytes) transfer(asset, partial, saved, progress)
            ensureActive()
            verifying()
            // Re-read the complete file, including bytes left by a previous transfer.
            if (partial.length() != asset.bytes || StoreFormat.sha256(partial) != asset.sha256) {
                throw UpdateFailure("hash")
            }
            ensureActive()
        } catch (error: UpdateFailure) {
            if (error.code == "hash") partial.delete()
            if (error.code == "network") ensureActive()
            throw error
        } catch (error: IOException) {
            ensureActive()
            throw UpdateFailure("storage", error)
        } finally {
            input = null
            call = null
        }
    }

    private fun transfer(
        asset: UpdateAsset,
        partial: File,
        saved: Long,
        progress: (Long, Long) -> Unit,
    ) {
        val response = network {
            source.openApk(asset, saved) { next ->
                call = next
                ensureActive()
            }
        }
        response.input.use { incoming ->
            input = incoming
            ensureActive()
            val start = response.offset
            if (start != 0L && (start != saved || partial.length() != saved)) throw UpdateFailure("hash")
            FileOutputStream(partial, start > 0).use { output ->
                if (start != saved) progress(start, 0)
                val buffer = ByteArray(64 * 1024)
                var size = start
                var lastBytes = start
                var lastTime = System.nanoTime()
                while (true) {
                    ensureActive()
                    val count = network { incoming.read(buffer) }
                    if (count < 0) break
                    if (size + count > asset.bytes) throw UpdateFailure("hash")
                    output.write(buffer, 0, count)
                    size += count
                    val now = System.nanoTime()
                    val elapsed = now - lastTime
                    if (elapsed >= 250_000_000L || size == asset.bytes) {
                        val speed = (size - lastBytes) * 1_000_000_000L / elapsed.coerceAtLeast(1)
                        progress(size, speed)
                        lastBytes = size
                        lastTime = now
                    }
                }
                if (size < asset.bytes) throw UpdateFailure("network")
            }
        }
    }

    private inline fun <T> network(block: () -> T): T {
        ensureActive()
        return try {
            block()
        } catch (error: IOException) {
            throw UpdateFailure("network", error)
        }
    }
}
