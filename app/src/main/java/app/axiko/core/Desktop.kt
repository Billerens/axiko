package app.axiko.core

import android.net.LocalSocket
import android.net.LocalSocketAddress
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/**
 * A desktop of the Linux environment for the hub: XFCE on a virtual screen (TigerVNC's Xvnc),
 * shown in the browser by noVNC. The VNC server listens only on a Unix socket in the app's own
 * storage, so no other app on the phone can reach it; the hub passes the browser's WebSocket
 * through to that socket ([bridge]). The X server itself asks for a cookie, so a program of
 * another app cannot draw on it or type into it either.
 */
object Desktop {
    private const val NAME = "desktop"
    private const val PACKAGES = "xfce4 xfce4-terminal tigervnc-standalone-server xauth dbus-x11 fonts-dejavu-core adwaita-icon-theme"
    private const val SOCKET = "/tmp/.axiko-vnc"

    private val socket: File get() = File(Linux.rootfs, SOCKET.removePrefix("/"))

    /** Written inside Linux once apt has set every package up, not when the files are merely unpacked. */
    private const val MARKER = "/var/lib/axiko/desktop"

    val installed: Boolean
        get() = Linux.installed && !installing && File(Linux.rootfs, MARKER.removePrefix("/")).isFile &&
            File(Linux.rootfs, "usr/bin/Xtigervnc").isFile && File(Linux.rootfs, "usr/bin/startxfce4").isFile

    @Volatile
    var installing = false
        private set

    val running: Boolean get() = Linux.alive(NAME) && socket.exists()

    fun status(): JSONObject = JSONObject().put("linux", Linux.installed).put("supported", Linux.supported)
        .put("installed", installed).put("installing", installing).put("running", running)
        .put("starting", Linux.alive(NAME) && !socket.exists())

    private fun emit(data: JSONObject) = Pages.broadcast("linux.desktop", data.toString())

    /**
     * Installs XFCE and the VNC server with apt; what apt says goes to pages as "linux.desktop",
     * and the end as its "installed" or "error". Takes minutes: callers run it on a thread of their own.
     */
    fun install() {
        if (installed || installing) return
        installing = true
        try {
            emit(JSONObject().put("stage", "install"))
            // An install cut short before leaves packages unpacked but not set up: those first.
            val command = "dpkg --configure -a; apt-get update && apt-get install -y $PACKAGES && dbus-uuidgen --ensure && " +
                "mkdir -p ${MARKER.substringBeforeLast('/')} && touch $MARKER"
            val process = Linux.process(command).start()
            val tail = ArrayDeque<String>()
            var said = 0L
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    tail.addLast(line)
                    if (tail.size > 20) tail.removeFirst()
                    if (System.currentTimeMillis() - said > 300) {
                        said = System.currentTimeMillis()
                        emit(JSONObject().put("stage", "install").put("line", line.take(300)))
                    }
                }
            }
            val code = process.waitFor()
            installing = false
            if (code != 0 || !installed) error("Установка не удалась:\n" + tail.joinToString("\n"))
            emit(JSONObject().put("stage", "installed"))
        } catch (error: Exception) {
            emit(JSONObject().put("stage", "error").put("message", error.message ?: error.toString()))
            throw error
        } finally {
            installing = false
        }
    }

    /** Starts the desktop at the given size, or leaves a running one as it is. */
    fun start(width: Int, height: Int): JSONObject {
        if (!installed) error("Рабочий стол не установлен")
        if (Linux.alive(NAME)) return status()
        val w = width.coerceIn(640, 7680) and 0x7ffe
        val h = height.coerceIn(480, 4320) and 0x7ffe
        socket.delete()
        val script = """
            export DISPLAY=:1 XAUTHORITY=/root/.Xauthority
            rm -f /tmp/.X1-lock /tmp/.X11-unix/X1 $SOCKET
            mkdir -p /tmp/.X11-unix && chmod 1777 /tmp/.X11-unix
            rm -f /root/.Xauthority && touch /root/.Xauthority
            xauth add :1 . "${'$'}(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
            Xtigervnc :1 -geometry ${w}x$h -depth 24 -rfbunixpath $SOCKET -rfbunixmode 0600 \
              -SecurityTypes None -auth /root/.Xauthority -AlwaysShared -desktop Axiko &
            for i in $(seq 100); do [ -S $SOCKET ] && break; sleep 0.1; done
            exec dbus-launch --exit-with-session startxfce4
        """.trimIndent()
        Linux.spawn(NAME, script)
        // The page waits for the socket: a slow phone needs a few seconds.
        val until = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < until && Linux.alive(NAME) && !socket.exists()) Thread.sleep(100)
        if (!Linux.alive(NAME)) error("Рабочий стол не запустился:\n" + Linux.log(NAME, 15))
        emit(status())
        return status()
    }

    fun stop() {
        Linux.stop(NAME)
        socket.delete()
        emit(status())
    }

    fun log(): String = Linux.log(NAME, 60)

    /** Carries a browser's WebSocket to the VNC server and back until either side closes. */
    fun bridge(ws: WebSocket) {
        if (!running) {
            ws.close(1011)
            return
        }
        val vnc = LocalSocket()
        try {
            vnc.connect(LocalSocketAddress(socket.path, LocalSocketAddress.Namespace.FILESYSTEM))
        } catch (error: Exception) {
            runCatching { vnc.close() }
            ws.close(1011)
            return
        }
        val toVnc: OutputStream = vnc.outputStream
        val fromVnc: InputStream = vnc.inputStream
        val back = Thread({
            val buffer = ByteArray(64 * 1024)
            runCatching {
                while (true) {
                    val read = fromVnc.read(buffer)
                    if (read < 0) break
                    if (read > 0) ws.send(WebSocket.BINARY, buffer, 0, read)
                }
            }
            ws.close()
            runCatching { vnc.close() }
        }, "desktop-out").apply { isDaemon = true; start() }
        runCatching {
            while (true) {
                val frame = ws.read() ?: break
                if (frame.opcode == WebSocket.BINARY || frame.opcode == WebSocket.TEXT) {
                    toVnc.write(frame.payload)
                    toVnc.flush()
                }
            }
        }
        runCatching { vnc.shutdownInput() }
        runCatching { vnc.close() }
        back.join(2_000)
    }
}
