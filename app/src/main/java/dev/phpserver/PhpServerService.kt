package dev.phpserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PhpServerService : Service() {

    private val worker = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val isStopping = AtomicBoolean(false)
    private val consecutiveRestarts = AtomicInteger(0)

    @Volatile
    private var phpProcess: Process? = null

    @Volatile
    private var activeRootPath: String? = null

    @Volatile
    private var lastLanUrl: String? = null

    @Volatile
    private var lastStderrTail: List<String> = emptyList()

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerNetworkWatcher()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_EXIT -> {
                shutdownAndExit()
                return START_NOT_STICKY
            }
            ACTION_COPY_LAN -> {
                copyLanUrlToClipboard()
                return START_STICKY
            }
            ACTION_SHOW_STATUS -> {
                showStatusToast()
                return START_STICKY
            }
            ACTION_RESTORE_NOTIFICATION -> {
                if (!isStopping.get()) {
                    updateNotification()
                }
                return START_STICKY
            }
            ACTION_START, null -> {
                val root = intent?.getStringExtra(EXTRA_ROOT_DIR) ?: getSavedRootPath(this)
                if (root.isNullOrBlank() || !File(root).isDirectory) {
                    startingFlag.set(false)
                    showToast("Project folder not found")
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (runningFlag.get() && activeRootPath == root && currentPort > 0) {
                    broadcastReady(currentPort, alreadyRunning = true)
                    return START_STICKY
                }
                if (!startingFlag.compareAndSet(false, true) && !runningFlag.get()) {
                    return START_STICKY
                }
                saveRootPath(this, root)
                isStopping.set(false)
                acquireLocks()
                startForeground(NOTIFICATION_ID, buildNotification("Starting PHP Server..."))
                worker.execute { launchServer(root) }
                return START_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isStopping.set(true)
        unregisterNetworkWatcher()
        stopPhpProcess()
        releaseLocks()
        currentPort = 0
        runningFlag.set(false)
        startingFlag.set(false)
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun launchServer(rootPath: String) {
        val docRoot = File(rootPath)
        if (!docRoot.isDirectory) {
            handleError("Selected folder does not exist: $rootPath")
            return
        }

        val existing = phpProcess
        if (existing != null && existing.isAlive && activeRootPath == rootPath && currentPort > 0) {
            startingFlag.set(false)
            runningFlag.set(true)
            refreshLanUrl()
            updateNotification()
            broadcastReady(currentPort, alreadyRunning = true)
            return
        }

        stopPhpProcess()
        if (isStopping.get()) {
            startingFlag.set(false)
            return
        }

        activeRootPath = rootPath
        val tmpDir = File(cacheDir, "php_tmp").apply { mkdirs() }
        val internalIni = createInternalPhpIni(tmpDir)
        val routerFile = extractRouterScript(tmpDir)

        val chosenPort = chooseAvailablePort(DEFAULT_PORT)
        val phpBinary = File(applicationInfo.nativeLibraryDir, "libphp.so")
        if (!phpBinary.exists()) {
            handleError("PHP binary not found at ${phpBinary.absolutePath}")
            return
        }

        val cmd = listOf(
            phpBinary.absolutePath,
            "-n",
            "-c", internalIni.absolutePath,
            "-S", "0.0.0.0:$chosenPort",
            "-t", docRoot.absolutePath,
            routerFile.absolutePath
        )

        val pb = ProcessBuilder(cmd).directory(docRoot)
        pb.environment().apply {
            put("TMPDIR", tmpDir.absolutePath)
            put("TEMP", tmpDir.absolutePath)
            put("TMP", tmpDir.absolutePath)
            put("LD_LIBRARY_PATH", applicationInfo.nativeLibraryDir)
            put("PHP_CLI_SERVER_WORKERS", WORKERS_COUNT.toString())
        }
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.PIPE)

        val startedAt = System.currentTimeMillis()
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            handleError("Failed to start PHP process: ${e.message}")
            return
        }

        phpProcess = proc
        currentPort = chosenPort
        drainOutputAsync(proc)

        val probeError = waitForServerReady(proc, chosenPort, 6000L)
        if (probeError != null) {
            stopPhpProcess()
            val tail = lastStderrTail.joinToString("\n")
            val msg = if (tail.isNotBlank()) {
                "PHP failed to start on port $chosenPort ($probeError)\n$tail"
            } else {
                "PHP failed to start on port $chosenPort ($probeError)"
            }
            handleError(msg)
            return
        }

        startingFlag.set(false)
        runningFlag.set(true)
        refreshLanUrl()

        updateNotification()
        broadcastReady(chosenPort, alreadyRunning = false)
        watchProcessExit(proc, rootPath, startedAt)
    }

    private fun createInternalPhpIni(tmpDir: File): File {
        val iniFile = File(tmpDir, "php.ini")
        val caBundle = extractCaBundle(tmpDir)
        val content = buildString {
            appendLine("upload_max_filesize = 64M")
            appendLine("post_max_size = 65M")
            appendLine("sys_temp_dir = \"${tmpDir.absolutePath}\"")
            appendLine("upload_tmp_dir = \"${tmpDir.absolutePath}\"")
            appendLine("session.save_path = \"${tmpDir.absolutePath}\"")
            appendLine("display_errors = On")
            appendLine("display_startup_errors = On")
            appendLine("log_errors = Off")
            appendLine("opcache.enable = 0")
            appendLine("opcache.enable_cli = 0")
            appendLine("opcache.lockfile_path = \"${tmpDir.absolutePath}\"")
            appendLine("extension_dir = \"${applicationInfo.nativeLibraryDir}\"")
            appendLine("extension = libphp_gd.so")
            if (caBundle != null) {
                appendLine("openssl.cafile = \"${caBundle.absolutePath}\"")
                appendLine("curl.cainfo = \"${caBundle.absolutePath}\"")
            }
        }
        iniFile.writeText(content, Charsets.UTF_8)
        return iniFile
    }

    private fun extractRouterScript(tmpDir: File): File {
        val out = File(tmpDir, "router.php")
        val script = runCatching {
            assets.open("router.php").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrElse {
            """
            <?php
            http_response_code(404);
            header('Content-Type: text/plain; charset=utf-8');
            echo "404 Not Found";
            """.trimIndent()
        }
        out.writeText(script, Charsets.UTF_8)
        return out
    }

    private fun extractCaBundle(tmpDir: File): File? {
        val out = File(tmpDir, "cert.pem")
        if (out.isFile && out.length() > 0L) return out
        return runCatching {
            assets.open("cert.pem").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
            if (out.isFile && out.length() > 0L) out else null
        }.getOrNull()
    }

    private fun drainOutputAsync(proc: Process) {
        val ring = ArrayDeque<String>()
        lastStderrTail = emptyList()
        Thread {
            try {
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        synchronized(ring) {
                            if (ring.size >= 15) ring.removeFirst()
                            ring.addLast(line)
                            lastStderrTail = ring.toList()
                        }
                        line = reader.readLine()
                    }
                }
            } catch (_: Exception) {
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun watchProcessExit(proc: Process, rootPath: String, startedAt: Long) {
        Thread {
            val exitCode = try {
                proc.waitFor()
            } catch (_: InterruptedException) {
                return@Thread
            }
            if (isStopping.get() || phpProcess !== proc) return@Thread

            runningFlag.set(false)
            val livedMs = System.currentTimeMillis() - startedAt
            if (livedMs > 15_000L) {
                consecutiveRestarts.set(0)
            }
            val attempt = consecutiveRestarts.incrementAndGet()
            if (attempt <= MAX_AUTO_RESTARTS) {
                try {
                    Thread.sleep(700L * attempt)
                } catch (_: InterruptedException) {
                    return@Thread
                }
                if (!isStopping.get() && phpProcess === proc) {
                    worker.execute { launchServer(rootPath) }
                }
            } else {
                handleError("PHP process exited unexpectedly (code=$exitCode)")
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun waitForServerReady(proc: Process, port: Int, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastReason = "timeout"
        while (System.currentTimeMillis() < deadline) {
            if (isStopping.get()) return "stopping"
            if (!proc.isAlive) {
                val code = runCatching { proc.exitValue() }.getOrDefault(-1)
                return "exit=$code"
            }
            try {
                Socket("127.0.0.1", port).use { sock ->
                    sock.soTimeout = 1000
                    val req = "HEAD / HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(req.toByteArray(Charsets.US_ASCII))
                    sock.getOutputStream().flush()
                    val buf = ByteArray(16)
                    val read = sock.getInputStream().read(buf)
                    if (read > 0 && proc.isAlive) {
                        return null
                    }
                }
            } catch (e: Exception) {
                lastReason = e.javaClass.simpleName
            }
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return "interrupted"
            }
        }
        return lastReason
    }

    private fun chooseAvailablePort(startPort: Int): Int {
        for (port in startPort..(startPort + 100)) {
            val free = runCatching {
                ServerSocket(port).use { true }
            }.getOrDefault(false)
            if (free) return port
        }
        return runCatching {
            ServerSocket(0).use { it.localPort }
        }.getOrDefault(startPort)
    }

    private fun refreshLanUrl() {
        val port = currentPort
        val lanIp = if (port > 0) findLanIpv4() else null
        lastLanUrl = if (!lanIp.isNullOrBlank() && port > 0) "http://$lanIp:$port" else null
    }

    private fun findLanIpv4(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress
                        if (!ip.isNullOrBlank()) return ip
                    }
                }
            }
            null
        }.getOrNull()
    }

    private fun registerNetworkWatcher() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                onNetworkChanged()
            }

            override fun onLost(network: Network) {
                onNetworkChanged()
            }
        }
        runCatching {
            cm.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching { cm.unregisterNetworkCallback(cb) }
    }

    private fun onNetworkChanged() {
        if (isStopping.get() || !runningFlag.get()) return
        mainHandler.postDelayed({
            if (isStopping.get() || !runningFlag.get()) return@postDelayed
            val prev = lastLanUrl
            refreshLanUrl()
            if (prev != lastLanUrl) {
                updateNotification()
            }
        }, 800L)
    }

    private fun stopPhpProcess() {
        val proc = phpProcess
        phpProcess = null
        if (proc != null) {
            val masterPid = extractPid(proc)
            val childPids = if (masterPid > 0) findChildPids(masterPid) else emptyList()

            runCatching { proc.destroy() }
            val start = System.currentTimeMillis()
            while (proc.isAlive && System.currentTimeMillis() - start < 900) {
                try {
                    Thread.sleep(50)
                } catch (_: InterruptedException) {
                    break
                }
            }
            if (proc.isAlive) {
                runCatching { proc.destroyForcibly() }
            }

            for (pid in childPids) {
                runCatching { android.os.Process.killProcess(pid) }
            }
            if (masterPid > 0) {
                for (pid in findChildPids(masterPid)) {
                    runCatching { android.os.Process.killProcess(pid) }
                }
            }
        }
    }

    private fun extractPid(proc: Process): Int {
        return runCatching {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            field.getInt(proc)
        }.getOrDefault(-1)
    }

    private fun findChildPids(parentPid: Int): List<Int> {
        val result = mutableListOf<Int>()
        val entries = File("/proc").listFiles() ?: return result
        for (entry in entries) {
            val pid = entry.name.toIntOrNull() ?: continue
            if (pid == parentPid) continue
            val stat = runCatching { File(entry, "stat").readText() }.getOrNull() ?: continue
            val rparen = stat.lastIndexOf(')')
            if (rparen <= 0 || rparen + 2 >= stat.length) continue
            val fields = stat.substring(rparen + 2).trim().split(' ')
            val ppid = fields.getOrNull(1)?.toIntOrNull() ?: continue
            if (ppid == parentPid) result.add(pid)
        }
        return result
    }

    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null) {
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "PhpServer::ServerWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) {
                runCatching { wakeLock?.acquire() }
            }
        }

        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm != null) {
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "PhpServer::ServerWifiLock").apply {
                    setReferenceCounted(false)
                }
            }
            if (wifiLock?.isHeld != true) {
                runCatching { wifiLock?.acquire() }
            }
        }
    }

    private fun releaseLocks() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        runCatching {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        }
    }

    private fun copyLanUrlToClipboard() {
        refreshLanUrl()
        val lanUrl = lastLanUrl
        if (lanUrl.isNullOrBlank()) {
            showToast("LAN IP address is unavailable")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(ClipData.newPlainText("PHP Server LAN URL", lanUrl))
        showToast("Copied: $lanUrl")
    }

    private fun showStatusToast() {
        val port = currentPort
        val msg = if (runningFlag.get() && port > 0) {
            "PHP Server is already running on port $port"
        } else {
            "PHP Server is starting..."
        }
        showToast(msg)
    }

    private fun shutdownAndExit() {
        isStopping.set(true)
        runningFlag.set(false)
        startingFlag.set(false)
        stopPhpProcess()
        releaseLocks()
        currentPort = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun broadcastReady(port: Int, alreadyRunning: Boolean) {
        val intent = Intent(ACTION_SERVER_READY)
            .setPackage(packageName)
            .putExtra(EXTRA_PORT, port)
            .putExtra(EXTRA_ALREADY_RUNNING, alreadyRunning)
        sendBroadcast(intent)
    }

    private fun handleError(message: String) {
        startingFlag.set(false)
        runningFlag.set(false)
        val shortLine = message.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: "Server error"
        updateNotification(overrideText = shortLine)
        showToast(shortLine)
        sendBroadcast(
            Intent(ACTION_SERVER_ERROR)
                .setPackage(packageName)
                .putExtra(EXTRA_ERROR, shortLine)
        )
    }

    private fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(applicationContext, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PHP Server",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Background local PHP HTTP server"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(overrideText: String? = null) {
        if (isStopping.get()) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val text = overrideText ?: buildString {
            val port = currentPort
            if (port > 0) {
                append("http://127.0.0.1:$port")
                val lan = lastLanUrl
                if (!lan.isNullOrBlank()) {
                    append(" • ")
                    append(lan)
                }
            } else {
                append("Starting...")
            }
        }
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(contentText: String): Notification {
        val statusIntent = Intent(this, PhpServerService::class.java).setAction(ACTION_SHOW_STATUS)
        val contentPi = PendingIntent.getService(
            this,
            1,
            statusIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val exitIntent = Intent(this, PhpServerService::class.java).setAction(ACTION_EXIT)
        val exitPi = PendingIntent.getService(
            this,
            2,
            exitIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val restoreIntent = Intent(this, PhpServerService::class.java)
            .setAction(ACTION_RESTORE_NOTIFICATION)
        val deletePi = PendingIntent.getService(
            this,
            3,
            restoreIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("PHP Server")
            .setContentText(contentText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(contentText))
            .setContentIntent(contentPi)
            .setDeleteIntent(deletePi)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Exit", exitPi)

        if (!lastLanUrl.isNullOrBlank()) {
            val copyIntent = Intent(this, PhpServerService::class.java).setAction(ACTION_COPY_LAN)
            val copyPi = PendingIntent.getService(
                this,
                4,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, "Copy LAN URL", copyPi)
        }

        return builder.build()
    }

    companion object {
        const val ACTION_START = "dev.phpserver.ACTION_START"
        const val ACTION_EXIT = "dev.phpserver.ACTION_EXIT"
        const val ACTION_COPY_LAN = "dev.phpserver.ACTION_COPY_LAN"
        const val ACTION_SHOW_STATUS = "dev.phpserver.ACTION_SHOW_STATUS"
        const val ACTION_RESTORE_NOTIFICATION = "dev.phpserver.ACTION_RESTORE_NOTIFICATION"

        const val ACTION_SERVER_READY = "dev.phpserver.ACTION_SERVER_READY"
        const val ACTION_SERVER_ERROR = "dev.phpserver.ACTION_SERVER_ERROR"

        const val EXTRA_ROOT_DIR = "extra_root_dir"
        const val EXTRA_PORT = "extra_port"
        const val EXTRA_ERROR = "extra_error"
        const val EXTRA_ALREADY_RUNNING = "extra_already_running"

        private const val CHANNEL_ID = "php_server_channel"
        private const val NOTIFICATION_ID = 1001
        private const val DEFAULT_PORT = 8080
        private const val WORKERS_COUNT = 5
        private const val MAX_AUTO_RESTARTS = 3
        private const val PREFS_NAME = "php_server_prefs"
        private const val KEY_ROOT_PATH = "root_path"

        private val runningFlag = AtomicBoolean(false)
        private val startingFlag = AtomicBoolean(false)

        @Volatile
        private var currentPort: Int = 0

        fun isServerRunningOrStarting(): Boolean = runningFlag.get() || startingFlag.get()

        fun getActivePort(): Int = currentPort

        fun getSavedRootPath(context: Context): String? {
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_ROOT_PATH, null)
        }

        fun saveRootPath(context: Context, path: String) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_ROOT_PATH, path)
                .apply()
        }
    }
}
