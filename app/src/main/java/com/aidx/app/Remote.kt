package com.aidx.app

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** The player as the remote control sees it. Called on the main thread. */
internal interface RemotePlayer { fun state(): Map<String, Any?>; fun act(what: String, value: String): Boolean }

/** Remote control from a browser at home. Runs only while AIDX is open or plays. */
internal object Remote {
    private val main = Handler(Looper.getMainLooper())
    private val users = HashSet<Any>()
    private var server: RemoteServer? = null
    private var desk: RemoteDesk? = null
    var player: RemotePlayer? = null
    /** Address to type into a browser, empty while off. */
    var address by mutableStateOf(""); private set
    var problem by mutableStateOf(""); private set
    val code: String get() = desk?.code.orEmpty()
    val paired: Int get() = desk?.paired ?: 0

    private val leave = Runnable { if (users.isEmpty()) stop() }
    /** Screens the user can see. Android lets only those open another one. */
    private val seen = HashSet<Any>()
    fun hidden(user: Any) { seen -= user }
    fun hold(context: Context, user: Any) { main.removeCallbacks(leave); users += user; seen += user; refresh(context) }
    /** A moment of patience: moving from the list to the player must not stop it. */
    fun release(user: Any) { users -= user; seen -= user; if (users.isEmpty()) main.postDelayed(leave, 3_000) }

    fun refresh(context: Context) {
        val app = context.applicationContext
        if (!AppSettings(app).remote || users.isEmpty()) { stop(); return }
        if (server == null) runCatching {
            val d = desk ?: RemoteDesk(host(app), app.assets.open("remote.html").bufferedReader().use { it.readText() }).also { desk = it }
            server = RemoteServer(d); problem = ""
        }.onFailure { problem = "The remote control could not start: ${it.message}" }
        address = server?.let { s -> own()?.let { "http://$it:${s.port}" } }.orEmpty()
        if (server != null) problem = if (address.isEmpty()) "Connect the phone to Wi-Fi first." else ""
    }

    /** Explicit Quit closes the server immediately, without changing the user's setting. */
    fun quit() {
        main.removeCallbacks(leave)
        users.clear()
        seen.clear()
        player = null
        stop()
    }

    /** Also forgets every browser. */
    fun off(context: Context) { AppSettings(context).remote = false; stop(); desk = null }
    private fun stop() { server?.close(); server = null; address = "" }

    private fun own(): String? = runCatching {
        HttpRules.pickAddress(NetworkInterface.getNetworkInterfaces().asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { n -> n.inetAddresses.asSequence().filterIsInstance<Inet4Address>().map { n.name to it.hostAddress.orEmpty() } }.toList())
    }.getOrNull()

    private fun <T> onMain(fallback: T, work: () -> T): T {
        val task = FutureTask(work)
        main.post(task)
        return runCatching { task.get(3, TimeUnit.SECONDS) }.getOrDefault(fallback)
    }

    private fun host(app: Context) = object : RemoteHost {
        private fun videos(): List<LibraryVideo> {
            val library = VideoLibrary(app)
            if (!library.allowed()) return emptyList()
            return LibraryRules.visible(runCatching { library.load() }.getOrDefault(emptyList()), AppSettings(app).hiddenFolders).sortedByDescending { it.addedSec }
        }
        override fun state() = RemoteDesk.json(onMain(emptyMap()) { player?.state() ?: mapOf("open" to false) })
        override fun library() = RemoteDesk.json(videos().take(1000).map { mapOf("id" to it.uri, "title" to it.title, "folder" to it.folder, "ms" to it.durationMs) })
        override fun act(what: String, value: String): Boolean {
            if (what != "open") return onMain(false) { player?.act(what, value) ?: false }
            // Only videos from the list, never an address somebody made up.
            val all = videos()
            val v = all.firstOrNull { it.uri == value } ?: return false
            return onMain(false) {
                if (seen.isEmpty()) return@onMain false
                PlayQueue.set(all.filter { it.folder == v.folder }.map { RecentVideo(it.uri, it.title) })
                app.startActivity(PlayerActivity.intent(app, Uri.parse(v.uri)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            }
        }
    }
}
