package dev.phpserver

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private var waitingForStorage = false
    private var waitingForBattery = false
    private var pendingRootPath: String? = null
    private var receiverRegistered = false

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        checkStorageAndProceed()
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
            val resolved = resolveTreeUriToPath(treeUri)
            if (!resolved.isNullOrBlank() && File(resolved).isDirectory) {
                PhpServerService.saveRootPath(this, resolved)
                checkBatteryAndStart(resolved)
            } else {
                showToastAndFinish("Failed to resolve folder: $treeUri")
            }
        } else {
            showToastAndFinish("Folder selection is required")
        }
    }

    private val serverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                PhpServerService.ACTION_SERVER_READY -> {
                    val port = intent.getIntExtra(PhpServerService.EXTRA_PORT, 0)
                    val alreadyRunning = intent.getBooleanExtra(
                        PhpServerService.EXTRA_ALREADY_RUNNING,
                        false
                    )
                    if (port > 0) {
                        if (alreadyRunning) {
                            Toast.makeText(
                                this@MainActivity,
                                "PHP Server is already running on port $port",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            openInDefaultBrowser("http://127.0.0.1:$port")
                        }
                    }
                    finish()
                }
                PhpServerService.ACTION_SERVER_ERROR -> {
                    val err = intent.getStringExtra(PhpServerService.EXTRA_ERROR)
                        ?: "Failed to start PHP Server"
                    showToastAndFinish(err)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (PhpServerService.isServerRunningOrStarting()) {
            val port = PhpServerService.getActivePort()
            val msg = if (port > 0) {
                "PHP Server is already running on port $port"
            } else {
                "PHP Server is starting..."
            }
            showToastAndFinish(msg)
            return
        }

        registerServerReceiver()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            checkStorageAndProceed()
        }
    }

    override fun onResume() {
        super.onResume()
        if (waitingForStorage) {
            waitingForStorage = false
            if (hasStorageAccess()) {
                checkFolderAndProceed()
            } else {
                showToastAndFinish("Storage permission is required")
            }
            return
        }
        if (waitingForBattery) {
            waitingForBattery = false
            val root = pendingRootPath ?: PhpServerService.getSavedRootPath(this)
            pendingRootPath = null
            if (!root.isNullOrBlank() && File(root).isDirectory) {
                startPhpService(root)
            } else {
                showToastAndFinish("Project folder not found")
            }
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            runCatching { unregisterReceiver(serverReceiver) }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun registerServerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(PhpServerService.ACTION_SERVER_READY)
            addAction(PhpServerService.ACTION_SERVER_ERROR)
        }
        ContextCompat.registerReceiver(
            this,
            serverReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkStorageAndProceed() {
        if (!hasStorageAccess()) {
            waitingForStorage = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    1001
                )
            }
            return
        }
        checkFolderAndProceed()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001) {
            waitingForStorage = false
            if (hasStorageAccess()) {
                checkFolderAndProceed()
            } else {
                showToastAndFinish("Storage permission is required")
            }
        }
    }

    private fun checkFolderAndProceed() {
        val saved = PhpServerService.getSavedRootPath(this)
        if (saved.isNullOrBlank() || !File(saved).isDirectory) {
            folderPickerLauncher.launch(null)
        } else {
            checkBatteryAndStart(saved)
        }
    }

    private fun checkBatteryAndStart(rootPath: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm != null && !pm.isIgnoringBatteryOptimizations(packageName)) {
                waitingForBattery = true
                pendingRootPath = rootPath
                val started = runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                    )
                    true
                }.getOrDefault(false)
                if (started) return
                waitingForBattery = false
                pendingRootPath = null
            }
        }
        startPhpService(rootPath)
    }

    private fun startPhpService(rootPath: String) {
        val intent = Intent(this, PhpServerService::class.java).apply {
            action = PhpServerService.ACTION_START
            putExtra(PhpServerService.EXTRA_ROOT_DIR, rootPath)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun openInDefaultBrowser(url: String) {
        val uri = Uri.parse(url)
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val resolvedBrowser = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = resolvedBrowser?.activityInfo?.packageName

        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!pkg.isNullOrBlank() && pkg != packageName && pkg != "android") {
                setPackage(pkg)
            }
        }
        runCatching {
            startActivity(viewIntent)
        }.onFailure {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
            }
        }
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            ?: return null
        val parts = docId.split(":", limit = 2)
        val volume = parts.getOrNull(0) ?: return null
        val rel = parts.getOrNull(1)?.trimStart('/') ?: ""
        return if (volume.equals("primary", ignoreCase = true)) {
            val base = Environment.getExternalStorageDirectory().absolutePath
            if (rel.isEmpty()) base else "$base/$rel"
        } else {
            File("/storage/$volume", rel).absolutePath
        }
    }

    private fun showToastAndFinish(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
