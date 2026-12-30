package com.redblue.ai

import android.app.Activity
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import android.content.pm.PackageManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.speech.tts.UtteranceProgressListener
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore

/**
 * Serves the downloaded update APK to the Android package installer through a
 * content:// URI. A file:// URI in an install intent throws
 * FileUriExposedException on Android 7+ (targetSdk 34 here), which is exactly
 * the "exposed beyond app through Intent.getData()" failure this fixes.
 * No AndroidX dependency in this project, so this is a small hand-written
 * FileProvider equivalent: exported=false, per-URI read grant only, and it
 * serves ONLY .apk files directly inside the two Download folders below
 * (paths mirrored in res/xml/file_paths.xml).
 */
class ApkFileProvider : ContentProvider() {
    companion object { const val AUTHORITY = "com.redblue.ai.fileprovider" }

    private fun resolve(uri: Uri): File {
        val seg = uri.pathSegments
        if (seg.size != 2) throw FileNotFoundException("Bad update URI: $uri")
        val name = seg[1]
        if (name.contains('/') || name.contains('\\') || !name.endsWith(".apk", true))
            throw FileNotFoundException("Refused update file: $name")
        val ctx = context ?: throw FileNotFoundException("Provider not ready")
        val dir = when (seg[0]) {
            // New downloads: app-owned external files Download folder.
            "updates" -> ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            // Older downloads already sitting in the public Download folder.
            "public-downloads" ->
                @Suppress("DEPRECATION")
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            else -> throw FileNotFoundException("Unknown update folder: ${seg[0]}")
        } ?: throw FileNotFoundException("Download folder unavailable")
        // Robust update resolution: if the exact requested APK is missing
        // (interrupted download, renamed file, stale cached name), fall back to
        // the newest APK in the updates folder so the install popup always
        // offers the latest build and the "same version downloaded" error
        // cannot recur.
        var file = File(dir, name)
        if (seg[0] == "updates" && !file.exists()) {
            dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }
                ?.maxByOrNull { it.lastModified() }
                ?.let { file = it }
        }
        // Canonical check: the file must sit directly in the allowed folder.
        if (file.canonicalFile.parentFile?.canonicalPath != dir.canonicalPath)
            throw FileNotFoundException("Refused update path: $name")
        if (!file.isFile) throw FileNotFoundException("Update file not found: $name")
        return file
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" && mode != "rt") throw FileNotFoundException("Read-only provider")
        return ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor {
        val file = resolve(uri)
        val cols = projection?.toList()
            ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols.toTypedArray())
        cursor.addRow(cols.map { col ->
            when (col) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        })
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}

/**
 * RedBlue AI — chatbot running on the user's phone.
 * The user enters the API key; it is NOT hardcoded.
 * The key is encrypted with Android Keystore before saving.
 */
class MainActivity : Activity(), TextToSpeech.OnInitListener {

    private lateinit var web: WebView
    private var tts: TextToSpeech? = null
    private var unlocked = false
    private var pageReady = false
    private var authInProgress = false
    private var pendingEnableLock = false
    private var stoppedAt = 0L
    private var pendingSharePkg: String = ""
    private var pendingShareCaption: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.cacheMode = android.webkit.WebSettings.LOAD_NO_CACHE
        web.clearCache(true)
        web.clearHistory()
        web.clearFormData()
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                // Authenticate only after JS exists, so onUnlocked is never lost.
                if (!pageReady) { pageReady = true; authenticate(false) }
                else if (unlocked) js("window.onUnlocked()")
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { handleBackPress() }
        }
        web.addJavascriptInterface(Bridge(), "Android")
        registerDownloadReceiver()
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html?v=3.0")
        handleShare(intent)
    }

    /** Back from menu/panel/key box returns to the main window;
     *  only back on the main window exits the app. */

    // ---- Automatic update: download finished APK, open Android install screen ----
    private var downloadReceiver: android.content.BroadcastReceiver? = null
    private var installOpenedForId: Long = -1L
    private val downloadHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var downloadPoll: Runnable? = null
    private fun downloadReasonText(reason: Int): String = when (reason) {
        android.app.DownloadManager.ERROR_CANNOT_RESUME -> "download cannot resume"
        android.app.DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage device not found"
        android.app.DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "file already exists"
        android.app.DownloadManager.ERROR_FILE_ERROR -> "file/storage error"
        android.app.DownloadManager.ERROR_HTTP_DATA_ERROR -> "network data error"
        android.app.DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough storage space"
        android.app.DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "too many redirects"
        android.app.DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "server returned an error code"
        android.app.DownloadManager.ERROR_UNKNOWN -> "unknown download error"
        else -> "reason code $reason"
    }
    /** Poll download every 2s natively (WebView timers/broadcast can be missed
     *  when the app is backgrounded); open install screen the moment it completes. */
    private fun startDownloadPoll(downloadId: Long) {
        downloadPoll?.let { downloadHandler.removeCallbacks(it) }
        val started = System.currentTimeMillis()
        val r = object : Runnable {
            override fun run() {
                try {
                    val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                    val c = dm.query(android.app.DownloadManager.Query().setFilterById(downloadId))
                    var status = -1; var reason = 0; var done = 0L; var total = -1L
                    if (c != null && c.moveToFirst()) {
                        status = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
                        reason = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_REASON))
                        done = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        total = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    }
                    c?.close()
                    when (status) {
                        android.app.DownloadManager.STATUS_SUCCESSFUL -> { openInstallScreen(downloadId); return }
                        android.app.DownloadManager.STATUS_FAILED -> {
                            js("window.onUpdateDownload&&window.onUpdateDownload('failed','Download failed: ${downloadReasonText(reason)} (code $reason). Tap Retry download.')"); return
                        }
                        -1 -> { js("window.onUpdateDownload&&window.onUpdateDownload('failed','Download record not found. Tap Retry download.')"); return }
                        else -> {
                            val pct = if (total > 0) (done * 100 / total).toInt() else -1
                            js("window.onDownloadProgress&&window.onDownloadProgress($pct)")
                        }
                    }
                } catch (e: Exception) { }
                if (System.currentTimeMillis() - started < 10 * 60 * 1000L)
                    downloadHandler.postDelayed(this, 2000L)
                else
                    js("window.onUpdateDownload&&window.onUpdateDownload('failed','Download timed out after 10 minutes. Tap Retry download.')")
            }
        }
        downloadPoll = r
        downloadHandler.postDelayed(r, 2000L)
    }
    private fun registerDownloadReceiver() {
        if (downloadReceiver != null) return
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val id = intent.getLongExtra(android.app.DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
                val saved = getSharedPreferences("update", Context.MODE_PRIVATE).getLong("downloadId", -2L)
                if (id != saved) return
                openInstallScreen(id)
            }
        }
        downloadReceiver = r
        val f = android.content.IntentFilter(android.app.DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED)
            else registerReceiver(r, f)
        } catch (e: Exception) { }
    }
    /** content:// URI for the installer — never file:// (FileUriExposedException). */
    private fun installContentUri(file: File): Uri {
        val updatesDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        @Suppress("DEPRECATION")
        val publicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val parent = file.canonicalFile.parentFile?.canonicalPath
        val folder = when (parent) {
            updatesDir?.canonicalPath -> "updates"
            publicDir?.canonicalPath -> "public-downloads"
            else -> {
                // Unexpected location: copy into the app-owned updates folder
                // (if readable) so the provider can serve it safely.
                val dir = updatesDir ?: throw FileNotFoundException("Download folder unavailable")
                if (!dir.exists()) dir.mkdirs()
                val copy = File(dir, file.name)
                file.inputStream().use { input -> copy.outputStream().use { input.copyTo(it) } }
                return Uri.Builder().scheme("content").authority(ApkFileProvider.AUTHORITY)
                    .appendPath("updates").appendPath(copy.name).build()
            }
        }
        return Uri.Builder().scheme("content").authority(ApkFileProvider.AUTHORITY)
            .appendPath(folder).appendPath(file.name).build()
    }

    private fun openInstallScreen(downloadId: Long) {
        if (installOpenedForId == downloadId) return
        try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
            val c = dm.query(android.app.DownloadManager.Query().setFilterById(downloadId))
            var status = -1; var reason = 0
            if (c != null && c.moveToFirst()) {
                status = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
                reason = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_REASON))
            }
            c?.close()
            // Destination path was saved by us at enqueue time (downloadId -> path).
            // Never ask DownloadManager for the local filename: that column is
            // deprecated and throws on newer Android ("use openFileDescriptor").
            val prefs = getSharedPreferences("update", Context.MODE_PRIVATE)
            var file: File? = null
            val savedPath = prefs.getString("downloadPath_$downloadId", null)
                ?: prefs.getString("pendingInstallPath", null)
                ?: prefs.getString("downloadPath", null)
            if (savedPath != null && File(savedPath).isFile) file = File(savedPath)
            if (file == null) {
                // Old pending download (saved before paths were recorded):
                // newest .apk in the app-owned external Download folder.
                val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                file = dir?.listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }
                    ?.maxByOrNull { it.lastModified() }
            }
            val complete = status == android.app.DownloadManager.STATUS_SUCCESSFUL ||
                (status == -1 && file != null)
            if (!complete || file == null || !file!!.isFile) {
                js("window.onUpdateDownload&&window.onUpdateDownload('failed','Download did not complete: ${downloadReasonText(reason)} (status $status, code $reason). Tap Retry download.')")
                return
            }
            if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
                // Remember the finished download so onResume can reopen the
                // install screen automatically once permission is granted.
                getSharedPreferences("update", Context.MODE_PRIVATE).edit()
                    .putLong("pendingInstallId", downloadId)
                    .putString("pendingInstallPath", file!!.absolutePath)
                    .putBoolean("awaitingInstallPermission", true).apply()
                try { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    android.net.Uri.parse("package:$packageName"))) } catch (e: Exception) { }
                js("window.onUpdateDownload&&window.onUpdateDownload('permission','Allow Install unknown apps for RedBlue AI, then press Back. The install screen will reopen automatically.')")
                return
            }
            val contentUri = installContentUri(file!!)
            val i = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                // Grant + ClipData so the installer can read the content:// URI.
                clipData = ClipData.newRawUri("RedBlue AI update", contentUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            installOpenedForId = downloadId
            getSharedPreferences("update", Context.MODE_PRIVATE).edit()
                .remove("pendingInstallId").remove("pendingInstallPath").putBoolean("awaitingInstallPermission", false).apply()
            startActivity(i)
            js("window.onUpdateDownload&&window.onUpdateDownload('installing','Android installation screen opened')")
        } catch (e: Exception) {
            js("window.onUpdateDownload&&window.onUpdateDownload('failed','Could not open Android install screen: ${e.message}')")
        }
    }

    /** Returning from the "Install unknown apps" permission screen:
     *  if a finished download is pending and permission is now granted,
     *  reopen the Android install screen automatically. If permission is
     *  still missing, show a clear message with a button (JS side). */
    private fun checkPendingInstallOnResume() {
        try {
            val prefs = getSharedPreferences("update", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("awaitingInstallPermission", false)) return
            val pendingId = prefs.getLong("pendingInstallId", -1L)
            if (pendingId < 0) {
                prefs.edit().putBoolean("awaitingInstallPermission", false).apply(); return
            }
            val granted = Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()
            if (granted) {
                prefs.edit().putBoolean("awaitingInstallPermission", false).apply()
                if (installOpenedForId == pendingId) installOpenedForId = -1L
                // Small delay so the resume/lock flow settles first.
                downloadHandler.postDelayed({ openInstallScreen(pendingId) }, 500L)
            } else {
                js("window.onUpdateDownload&&window.onUpdateDownload('permission-needed','Install permission is still OFF for RedBlue AI. The downloaded update is ready — tap the button below, allow Install unknown apps, then press Back and the install screen will open automatically.')")
            }
        } catch (e: Exception) { }
    }

    private fun handleBackPress() {
        if (!pageReady) { finish(); return }
        web.evaluateJavascript("window.handleBack?window.handleBack():false") { value ->
            if (value != "true") finish()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { handleBackPress() }

    override fun onStop() { stoppedAt = System.currentTimeMillis(); super.onStop() }

    override fun onResume() {
        super.onResume()
        val lockOn = getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getBoolean("fingerprint_lock", true)
        if (lockOn && unlocked && pageReady && stoppedAt > 0 &&
            System.currentTimeMillis() - stoppedAt > 60_000) {
            unlocked = false
            js("window.onLocked&&window.onLocked()")
            authenticate(false)
        }
        stoppedAt = 0L
        checkPendingInstallOnResume()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(i: Intent?) {
        val text = i?.getStringExtra(Intent.EXTRA_TEXT) ?: return
        web.post {
            web.evaluateJavascript("window.onShared(${JSONObject.quote(text)})", null)
        }
    }

    /** Fingerprint / face / device PIN — pass once and the app opens.
     *  force=true is the in-app "Test Lock Now" / turning lock ON:
     *  it shows the prompt even when the saved setting is OFF. */
    private fun authenticate(force: Boolean) {
        if (authInProgress) return
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val lockOn = prefs.getBoolean("fingerprint_lock", true)
        if ((!lockOn && !force) || Build.VERSION.SDK_INT < 28) {
            unlocked = true
            if (pageReady) js("window.onUnlocked()")
            return
        }
        // If this phone has no fingerprint/PIN set up, a lock can never
        // pass — do not trap the user on the lock screen. Turn it OFF.
        if (Build.VERSION.SDK_INT >= 30) {
            val bm = getSystemService(android.hardware.biometrics.BiometricManager::class.java)
            val can = bm?.canAuthenticate(
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            if (can != android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS) {
                prefs.edit().putBoolean("fingerprint_lock", false).commit()
                pendingEnableLock = false
                unlocked = true
                Toast.makeText(this,
                    "No fingerprint/PIN is set up on this phone, so fingerprint lock is OFF. Set a phone lock first, then turn it ON.",
                    Toast.LENGTH_LONG).show()
                if (pageReady) js("window.onUnlocked();window.onFingerprintChanged&&window.onFingerprintChanged(false)")
                return
            }
        }
        authInProgress = true
        val builder = BiometricPrompt.Builder(this)
            .setTitle("RedBlue AI")
            .setSubtitle("Unlock with fingerprint")
        if (Build.VERSION.SDK_INT >= 30) {
            builder.setAllowedAuthenticators(
                android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_WEAK or
                android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL)
        } else {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        }
        builder.build().authenticate(CancellationSignal(), mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                    authInProgress = false
                    unlocked = true
                    if (pendingEnableLock) {
                        pendingEnableLock = false
                        Toast.makeText(this@MainActivity,
                            "Fingerprint lock ON — verified. The app will ask next time it opens.",
                            Toast.LENGTH_LONG).show()
                    }
                    js("window.onUnlocked();window.onFingerprintChanged&&window.onFingerprintChanged(${prefs.getBoolean("fingerprint_lock", true)})")
                }
                override fun onAuthenticationError(code: Int, msg: CharSequence?) {
                    authInProgress = false
                    // Turning ON but verification failed/cancelled: stay OFF,
                    // so the toggle never claims ON when it does not work.
                    if (pendingEnableLock) {
                        pendingEnableLock = false
                        prefs.edit().putBoolean("fingerprint_lock", false).commit()
                        unlocked = true
                        Toast.makeText(this@MainActivity,
                            "Fingerprint not verified, so lock stays OFF: $msg",
                            Toast.LENGTH_LONG).show()
                        js("window.onUnlocked();window.onFingerprintChanged&&window.onFingerprintChanged(false)")
                        return
                    }
                    if (code == BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS ||
                        code == BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT ||
                        code == BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL) {
                        prefs.edit().putBoolean("fingerprint_lock", false).commit()
                        unlocked = true
                        Toast.makeText(this@MainActivity,
                            "No fingerprint/PIN on this phone, so lock is OFF: $msg",
                            Toast.LENGTH_LONG).show()
                        js("window.onUnlocked();window.onFingerprintChanged&&window.onFingerprintChanged(false)")
                        return
                    }
                    if (!unlocked) js("window.onLocked&&window.onLocked()")
                    Toast.makeText(this@MainActivity, "Unlock failed: $msg", Toast.LENGTH_LONG).show()
                }
            })
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) { tts?.language = Locale("hi", "IN"); applyVoiceSettings()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { js("window.onSpeakDone&&window.onSpeakDone()") }
                @Deprecated("Deprecated") override fun onError(id: String?) {}
            }) }
    }

    // ---- Male/female voice: real selection, not just a label ----
    private fun voiceGenderOf(v: Voice): String {
        val n = v.name.lowercase()
        val f = try { v.features?.joinToString(" ")?.lowercase() ?: "" } catch (e: Exception) { "" }
        if ("female" in n || "female" in f) return "female"
        if ("male" in n || "male" in f) return "male"
        val femaleNames = listOf("kalpana","heera","swara","asha","veena","priya","zira","samantha","aria","jenny","sonia","neerja","kajal","ananya")
        val maleNames = listOf("arjun","rohan","kabir","david","daniel","james","rishi","hemant","prabhat","guy","christopher","eric")
        if (femaleNames.any { it in n }) return "female"
        if (maleNames.any { it in n }) return "male"
        // Google TTS variant codes, e.g. hi-in-x-hia-network / hi-in-x-hib-network
        val code = Regex("-x-([a-z]{2,4})(?:-|$)").find(n)?.groupValues?.get(1) ?: ""
        val femaleCodes = setOf("hia","hic","hie","ena","enc","ene","gba","gbc","gbe","sfg","tpc","iol","aub","fio")
        val maleCodes = setOf("hib","hid","hif","enb","end","enf","gbb","gbd","gbf","iom","tpd","iob","rjm")
        if (code in femaleCodes) return "female"
        if (code in maleCodes) return "male"
        return ""
    }
    private fun voiceBase(v: Voice): String =
        v.name.lowercase().replace("-network","").replace("-local","")
    private fun selectVoice(lang: String): Voice? {
        val voices = try { tts?.voices?.toList() ?: emptyList() } catch (e: Exception) { emptyList() }
        if (voices.isEmpty()) return null
        val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val gender = p.getString("voice_gender", "") ?: ""
        val chosenName = p.getString("voice_name", null)
        val candidates = voices.filter { it.locale?.language == lang }.ifEmpty { voices }
        fun best(list: List<Voice>) = list.maxWithOrNull(
            compareBy<Voice> { if (it.isNetworkConnectionRequired) 1 else 0 }.thenBy { it.quality })
        if (gender.isBlank()) {
            return candidates.firstOrNull { it.name == chosenName } ?: best(candidates)
        }
        val pool = candidates.filter { voiceGenderOf(it) == gender }
        if (pool.isNotEmpty()) return best(pool)
        // No labelled gender voice on this phone: still pick a DIFFERENT
        // voice per gender (distinct variant), plus pitch separation below.
        val distinct = candidates.groupBy { voiceBase(it) }.values.mapNotNull { best(it) }
            .sortedWith(compareByDescending<Voice> { if (it.isNetworkConnectionRequired) 1 else 0 }
                .thenByDescending { it.quality }.thenBy { it.name })
        if (distinct.isEmpty()) return null
        return if (gender == "male" && distinct.size > 1) distinct[1] else distinct[0]
    }
    private fun effectivePitch(): Float {
        val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val pitch = p.getFloat("voice_pitch", 1.0f)
        return when (p.getString("voice_gender", "")) {
            "female" -> pitch.coerceAtLeast(1.12f)
            "male" -> pitch.coerceAtMost(0.85f)
            else -> pitch
        }
    }
    private fun applyVoiceSettings() {
        val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
        tts?.setPitch(effectivePitch())
        tts?.setSpeechRate(p.getFloat("voice_rate", 0.95f))
        val chosenLang = tts?.voices?.firstOrNull { it.name == p.getString("voice_name", null) }
            ?.locale?.language ?: "en"
        selectVoice(chosenLang)?.let { tts?.voice = it }
    }

    override fun onDestroy() { tts?.shutdown(); try { downloadReceiver?.let { unregisterReceiver(it) } } catch (e: Exception) { }; super.onDestroy() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 55 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: Exception) { }
            val type = contentResolver.getType(uri) ?: "*/*"
            val i = Intent(Intent.ACTION_SEND).apply {
                this.type = type
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, pendingShareCaption)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                if (pendingSharePkg.isNotBlank()) setPackage(pendingSharePkg)
            }
            try {
                if (pendingSharePkg.isNotBlank()) startActivity(i)
                else startActivity(Intent.createChooser(i, "Share to…"))
            } catch (e: Exception) {
                try {
                    val any = Intent(Intent.ACTION_SEND).apply {
                        this.type = type; putExtra(Intent.EXTRA_STREAM, uri)
                        putExtra(Intent.EXTRA_TEXT, pendingShareCaption)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(any, "Share to…"))
                } catch (e2: Exception) { Toast.makeText(this, "Could not share this file", Toast.LENGTH_LONG).show() }
            }
            return
        }
        if (requestCode == 56 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            Thread {
                try {
                    var name = "attachment"; var size = 0L
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val ni = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            val si = c.getColumnIndex(android.provider.OpenableColumns.SIZE)
                            if (ni >= 0) name = c.getString(ni) ?: name
                            if (si >= 0) size = c.getLong(si)
                        }
                    }
                    val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    if (size == 0L) size = bytes.size.toLong()
                    val j = JSONObject().put("name", name).put("size", size).put("mime", mime)
                    when {
                        mime.startsWith("image/") -> {
                            if (bytes.size > 4_000_000) j.put("error", "Image is larger than 4 MB. Please choose a smaller image.")
                            else j.put("dataUrl", "data:$mime;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP))
                        }
                        mime.startsWith("text/") || mime == "application/json" -> {
                            if (bytes.size > 200_000) j.put("error", "Text file is larger than 200 KB. Please choose a smaller file.")
                            else j.put("textContent", String(bytes, Charsets.UTF_8))
                        }
                        else -> j.put("note", "This file type cannot be read by the AI model. Only its name, type and size will be sent.")
                    }
                    js("window.onAttachment(${JSONObject.quote(j.toString())})")
                } catch (e: Exception) {
                    js("window.onAttachment(${JSONObject.quote(JSONObject().put("error", "Could not read attachment: ${e.message}").toString())})")
                }
            }.start()
            return
        }
        if (requestCode == 42 && resultCode == RESULT_OK) {
            val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
            web.evaluateJavascript("window.onSpeech(${JSONObject.quote(said)})", null)
        }
    }

    inner class Bridge {

        @JavascriptInterface fun haptic() {
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    val vm = getSystemService(android.os.VibratorManager::class.java)
                    vm?.defaultVibrator?.vibrate(
                        android.os.VibrationEffect.createOneShot(18, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    val v = getSystemService(Context.VIBRATOR_SERVICE) as android.os.Vibrator
                    v.vibrate(android.os.VibrationEffect.createOneShot(18, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
                }
            } catch (e: Exception) { }
        }
        @JavascriptInterface fun isUnlocked(): Boolean = unlocked
        @JavascriptInterface fun isFingerprintLock(): Boolean =
            getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("fingerprint_lock", true)
        @JavascriptInterface fun setFingerprintLock(on: Boolean): String {
            // commit(), not apply(): the choice must survive the app closing
            // immediately after the toggle is tapped.
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("fingerprint_lock", on).commit()
            if (!on) {
                pendingEnableLock = false
                unlocked = true
                js("window.onUnlocked()")
                val msg = "Fingerprint lock OFF — the app will open directly."
                toast(msg); return msg
            }
            // Turning ON: verify fingerprint right now. If it fails or is
            // cancelled, authenticate() reverts the setting to OFF.
            pendingEnableLock = true
            runOnUiThread { authenticate(true) }
            return "Verify your fingerprint to turn the lock ON…"
        }
        @JavascriptInterface fun unlock() { runOnUiThread { authenticate(true) } }
        @JavascriptInterface fun hasKey(): Boolean = KeyVault.load(this@MainActivity) != null

        @JavascriptInterface fun getClipboard(): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.primaryClip?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString() ?: ""
            } catch (e: Exception) { "" }
        }

        /** Copy the full reply to the clipboard with one button. */
        @JavascriptInterface fun copyText(text: String): String {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("RedBlue AI", text))
                toast("Copied ✓")
                "OK"
            } catch (e: Exception) { "Copy failed: ${e.message}" }
        }

        @JavascriptInterface fun keyInfo(): String {
            val k = KeyVault.load(this@MainActivity) ?: return "No key saved"
            val masked = if (k.length > 8) k.take(4) + "…" + k.takeLast(4) else "****"
            return "Saved: $masked (${k.length} characters)"
        }

        @JavascriptInterface fun saveKey(key: String): String {
            // If the paste contains "Bearer ", quotes or extra text, extract the real token
            var clean = key.trim().trim('"', '\'')
            clean = clean.replace(Regex("(?i)^bearer\\s+"), "")
            val tokens = Regex("[A-Za-z0-9][A-Za-z0-9._\\-]{19,}").findAll(clean).map { it.value }.toList()
            if (tokens.isNotEmpty()) clean = tokens.maxByOrNull { it.length } ?: clean
            clean = clean.replace(Regex("\\s+"), "")
            if (clean.length < 10) return "Key is too short — please paste the full key."
            return try {
                KeyVault.save(this@MainActivity, clean)
                val back = KeyVault.load(this@MainActivity)
                if (back == clean) "OK:" + clean.length else "Save verification failed — please try again."
            } catch (e: Exception) { "Save error: ${e.message}" }
        }

        @JavascriptInterface fun testKey() {
            val key = KeyVault.load(this@MainActivity)
            if (key.isNullOrBlank()) { js("window.onKeyProblem(${JSONObject.quote("No key saved. Paste your key below and tap Save.")})"); return }
            Thread {
                val msg = try {
                    val conn = URL("https://router.bynara.id/v1/models").openConnection() as HttpURLConnection
                    conn.connectTimeout = 20000; conn.readTimeout = 30000
                    conn.setRequestProperty("Authorization", "Bearer $key")
                    conn.setRequestProperty("Accept", "application/json")
                    conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.let { BufferedReader(InputStreamReader(it)).readText() } ?: ""
                    when (code) {
                        in 200..299 -> "✅ Key is working (length ${key.length}). You can ask now."
                        401, 403 -> "❌ Key is wrong or expired (Error $code). Create a new key on the Nara website."
                        429 -> "⚠️ Key is valid but the limit is over (Error 429). Try again later."
                        else -> "Error $code: ${text.take(200)}"
                    }
                } catch (e: Exception) { "Network error: ${e.message} — please check your internet." }
                toast(msg); js("window.onSystem(${JSONObject.quote(msg)})")
            }.start()
        }

        @JavascriptInterface fun clearKey() {
            KeyVault.clear(this@MainActivity); toast("API key removed")
        }

        @JavascriptInterface fun hasGithubToken(): Boolean = GithubTokenVault.load(this@MainActivity) != null
        @JavascriptInterface fun githubTokenInfo(): String {
            val t = GithubTokenVault.load(this@MainActivity) ?: return "No GitHub token saved"
            return "GitHub token saved ✓ (${t.length} characters, encrypted on this phone)"
        }
        @JavascriptInterface fun saveGithubToken(token: String): String {
            val clean = token.trim().replace(Regex("\\s+"), "")
            if (clean.length < 20) return "Token is too short — paste the full GitHub token."
            return try {
                GithubTokenVault.save(this@MainActivity, clean)
                if (GithubTokenVault.load(this@MainActivity) == clean) "OK" else "Save verification failed — please try again."
            } catch (e: Exception) { "Save error: ${e.message}" }
        }
        @JavascriptInterface fun clearGithubToken() {
            GithubTokenVault.clear(this@MainActivity); toast("GitHub token removed")
        }

        /** Commit approved files + version bump to GitHub, dispatch workflow, poll run. Token never leaves Kotlin. */
        @JavascriptInterface fun githubCommitAndBuild(filesJson: String, versionName: String, versionCode: Int, message: String) {
            val token = GithubTokenVault.load(this@MainActivity)
            if (token.isNullOrBlank()) { js("window.onGithubBuild('error',${JSONObject.quote("No GitHub token saved. Add it once in Self-Upgrade — you never need to edit GitHub code manually.")})"); return }
            Thread {
                fun progress(m: String) = js("window.onGithubBuild('progress',${JSONObject.quote(m)})")
                fun fail(m: String) = js("window.onGithubBuild('error',${JSONObject.quote(m)})")
                try {
                    val repo = "srkr093-byte/redblue-ai"
                    fun api(method: String, path: String, body: String? = null): Pair<Int, String> {
                        val conn = URL("https://api.github.com/repos/$repo$path").openConnection() as HttpURLConnection
                        conn.requestMethod = method; conn.connectTimeout = 30000; conn.readTimeout = 60000
                        conn.setRequestProperty("Authorization", "Bearer $token")
                        conn.setRequestProperty("Accept", "application/vnd.github+json")
                        conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                        conn.setRequestProperty("User-Agent", "RedBlueAI-Android")
                        if (body != null) { conn.doOutput = true; conn.setRequestProperty("Content-Type", "application/json")
                            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) } }
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                        return code to text
                    }
                    fun getFile(path: String): Pair<String, String> {
                        val (code, text) = api("GET", "/contents/$path?ref=main")
                        if (code !in 200..299) throw Exception("GitHub read failed for $path (HTTP $code): ${text.take(250)}")
                        val j = JSONObject(text)
                        val content = String(Base64.decode(j.getString("content"), Base64.DEFAULT), Charsets.UTF_8)
                        return j.getString("sha") to content
                    }
                    fun putFile(path: String, content: String, sha: String) {
                        val body = JSONObject().put("message", message).put("branch", "main").put("sha", sha)
                            .put("content", Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)).toString()
                        val (code, text) = api("PUT", "/contents/$path", body)
                        if (code !in 200..299) throw Exception("GitHub commit failed for $path (HTTP $code): ${text.take(250)}")
                        progress("Committed $path to GitHub main.")
                    }
                    // Version bump FIRST (compute + validate) so a bump failure never
                    // leaves half-committed code on GitHub. Tolerant of every format:
                    // versionCode 27 | versionCode = 27 | versionCode="27" | versionCode '27'
                    // versionName "3.8" | versionName = '3.8' | android:versionCode='27' etc.
                    // Already at target values = success (idempotent retry), not failure.
                    fun versionLines(text: String): String =
                        text.lines().filter { it.contains("versionCode") || it.contains("versionName") }
                            .joinToString(" | ") { it.trim() }.ifBlank { "(no versionCode/versionName line found)" }
                    val (gSha, gradle) = getFile("app/build.gradle")
                    val gradleCodeRe = Regex("""versionCode\s*=?\s*["']?\d+["']?""")
                    val gradleNameRe = Regex("""versionName\s*=?\s*["'][^"']*["']""")
                    if (!gradleCodeRe.containsMatchIn(gradle) || !gradleNameRe.containsMatchIn(gradle))
                        throw Exception("Version bump failed in app/build.gradle — exact version line(s): " + versionLines(gradle))
                    val newGradle = gradle.replace(gradleCodeRe, "versionCode $versionCode")
                        .replace(gradleNameRe, "versionName \"$versionName\"")
                    val (mSha, manifest) = getFile("app/src/main/AndroidManifest.xml")
                    val manCodeRe = Regex("""android:versionCode\s*=\s*["']\d+["']""")
                    val manNameRe = Regex("""android:versionName\s*=\s*["'][^"']*["']""")
                    var newManifest = manifest.replace(manCodeRe, "android:versionCode=\"$versionCode\"")
                        .replace(manNameRe, "android:versionName=\"$versionName\"")
                    if (!manCodeRe.containsMatchIn(manifest) || !manNameRe.containsMatchIn(manifest)) {
                        // Attributes missing entirely: insert them into the <manifest ...> tag
                        val tag = Regex("""<manifest\b[^>]*>""").find(newManifest)
                            ?: throw Exception("Version bump failed in AndroidManifest.xml — exact version line(s): " + versionLines(manifest))
                        var t = tag.value
                        if (!manCodeRe.containsMatchIn(manifest)) t = t.dropLast(1) + " android:versionCode=\"$versionCode\">"
                        if (!manNameRe.containsMatchIn(manifest)) t = t.dropLast(1) + " android:versionName=\"$versionName\">"
                        newManifest = newManifest.replace(tag.value, t)
                    }
                    val files = JSONArray(filesJson)
                    val allowed = setOf("app/src/main/assets/index.html", "app/src/main/java/com/redblue/ai/MainActivity.kt")
                    for (i in 0 until files.length()) {
                        val f = files.getJSONObject(i); val path = f.getString("path"); val content = f.getString("content")
                        if (path !in allowed) throw Exception("Refused unexpected file path: $path")
                        if (content.length < 500) throw Exception("Refused incomplete file content for $path")
                        val (sha, _) = getFile(path); putFile(path, content, sha)
                    }
                    if (newGradle != gradle) putFile("app/build.gradle", newGradle, gSha)
                    else progress("app/build.gradle already at v$versionName ($versionCode) — bump OK.")
                    if (newManifest != manifest) putFile("app/src/main/AndroidManifest.xml", newManifest, mSha)
                    else progress("AndroidManifest.xml already at v$versionName ($versionCode) — bump OK.")
                    val dispatchAt = System.currentTimeMillis()
                    val (dCode, dText) = api("POST", "/actions/workflows/build-apk.yml/dispatches",
                        JSONObject().put("ref", "main").toString())
                    if (dCode !in 200..299) throw Exception("Workflow dispatch failed (HTTP $dCode): ${dText.take(250)}")
                    progress("GitHub build started automatically. Monitoring…")
                    var runId = -1L; var waited = 0
                    while (waited < 900) {
                        Thread.sleep(10000); waited += 10
                        val (rCode, rText) = if (runId > 0) api("GET", "/actions/runs/$runId")
                            else api("GET", "/actions/runs?event=workflow_dispatch&branch=main&per_page=5")
                        if (rCode !in 200..299) { progress("Build status check HTTP $rCode, retrying…"); continue }
                        val run = if (runId > 0) JSONObject(rText) else {
                            val arr = JSONObject(rText).optJSONArray("workflow_runs") ?: JSONArray()
                            var found: JSONObject? = null
                            for (i in 0 until arr.length()) { val r = arr.getJSONObject(i)
                                val created = try { java.time.Instant.parse(r.getString("created_at")).toEpochMilli() } catch (e: Exception) { 0L }
                                if (created >= dispatchAt - 120000) { found = r; break } }
                            found
                        }
                        if (run == null) { progress("Waiting for GitHub build run to appear…"); continue }
                        runId = run.optLong("id", runId)
                        val status = run.optString("status"); val conclusion = run.optString("conclusion")
                        progress("GitHub build: $status" + if (conclusion.isNotBlank() && conclusion != "null") " ($conclusion)" else "")
                        if (status == "completed") {
                            if (conclusion == "success") js("window.onGithubBuild('success',${JSONObject.quote("GitHub build succeeded. Downloading the new APK automatically.")})")
                            else fail("GitHub build failed with conclusion: $conclusion. Old installed version is safe and unchanged.")
                            return@Thread
                        }
                    }
                    fail("GitHub build monitoring timed out after 15 minutes. Old installed version is safe.")
                } catch (e: Exception) { fail("Automatic GitHub update failed: ${e.message}. Old installed version is safe and unchanged.") }
            }.start()
        }

        /** Builder: Nara generates code/project, reply goes to Builder panel. */
        @JavascriptInterface fun sendBuilderPrompt(system: String, prompt: String) {
            val hist = JSONArray().put(JSONObject().put("role", "user").put("content", prompt)).toString()
            sendPromptInternal(system, hist, "onBuilderReply")
        }

        /** Builder with a chosen free model first (Self-Upgrade retry rotation). */
        @JavascriptInterface fun sendBuilderPromptModel(system: String, prompt: String, model: String) {
            val hist = JSONArray().put(JSONObject().put("role", "user").put("content", prompt)).toString()
            sendPromptInternal(system, hist, "onBuilderReply", model)
        }

        /** Save generated code/project as a file in Downloads. */
        @JavascriptInterface fun saveTextFile(name: String, content: String): String {
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = android.content.ContentValues().apply {
                        put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                        put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                        put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return "Save failed. Use Copy Code instead."
                    contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
                    "Saved to Downloads: $name"
                } else {
                    val f = java.io.File(getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS), name)
                    f.writeText(content, Charsets.UTF_8)
                    "Saved: ${f.absolutePath}"
                }
            } catch (e: Exception) { "Save failed: ${e.message}. Use Copy Code instead." }
        }

        /** Nara chat — background thread, fallback models, clear errors. */
        @JavascriptInterface fun sendPrompt(system: String, historyJson: String) {
            sendPromptInternal(system, historyJson, "onReply")
        }
        private fun sendPromptInternal(system: String, historyJson: String, callback: String, firstModel: String? = null) {
            val key = KeyVault.load(this@MainActivity)
            if (key.isNullOrBlank()) { js("window.onKeyProblem(${JSONObject.quote("Please add your Nara API key first, then send your message.")})"); return }
            Thread {
                val allModels = listOf("glm-5.3-flash-free", "mistral-medium-free", "gpt-6-luna-free")
                val models = if (firstModel != null && firstModel in allModels) listOf(firstModel) + allModels.filter { it != firstModel } else allModels
                var lastError = ""
                for (model in models) {
                    try {
                        val messages = JSONArray()
                        messages.put(JSONObject().put("role", "system").put("content", system))
                        val hist = JSONArray(historyJson)
                        for (i in 0 until hist.length()) messages.put(hist.getJSONObject(i))
                        val body = JSONObject().put("model", model).put("messages", messages)
                            .put("stream", false).toString()
                        val conn = URL("https://router.bynara.id/v1/chat/completions")
                            .openConnection() as HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.connectTimeout = 20000; conn.readTimeout = 90000
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.setRequestProperty("Accept", "application/json")
                        conn.setRequestProperty("Authorization", "Bearer $key")
                        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36")
                        conn.doOutput = true
                        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                        val text = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: ""
                        if (code in 200..299) {
                            val msgObj = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message")
                            var reply = msgObj.optString("content", "")
                            val reasoning = msgObj.optString("reasoning_content", "")
                            if (reply.isBlank()) reply = reasoning
                            else if (reasoning.contains("\"replacements\"") && !reply.contains("\"replacements\""))
                                reply = reply + "\n" + reasoning
                            if (reply.isBlank()) reply = "The reply was empty. Please send again."
                            js("window.$callback(${JSONObject.quote(reply)})"); return@Thread
                        }
                        lastError = when (code) {
                            401 -> "❌ Key is wrong or expired (Error 401). Add a new key in ⚙ Key, then tap Test Key."
                            403 -> "⚠️ This model is not allowed on this key (Error 403, $model). Trying another model."
                            429 -> "⚠️ Limit over (Error 429). Try again later."
                            else -> "Error $code ($model): ${text.take(200)}"
                        }
                        if (code == 401) break
                    } catch (e: Exception) {
                        lastError = "Network error: ${e.message} — check your internet and send again."
                    }
                }
                js("window.$callback(${JSONObject.quote(lastError)})")
            }.start()
        }


        // ---- Social apps: connect/disconnect inside RedBlueAI + installed status ----
        @JavascriptInterface fun isAppInstalled(pkg: String): Boolean = try {
            packageManager.getPackageInfo(pkg, 0); true
        } catch (e: Exception) { false }
        @JavascriptInterface fun isSocialConnected(pkg: String): Boolean =
            getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("social_$pkg", true)
        @JavascriptInterface fun setSocialConnected(pkg: String, on: Boolean): String {
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putBoolean("social_$pkg", on).apply()
            val msg = if (on) "Connected — it will appear in the share buttons."
                      else "Removed — it will not appear in the share buttons."
            toast(msg); return msg
        }
        @JavascriptInterface fun openApp(pkg: String): String {
            val i = packageManager.getLaunchIntentForPackage(pkg)
            if (i == null) { toast("This app was not found on your phone"); return "NOTFOUND" }
            runOnUiThread { try { startActivity(i) } catch (e: Exception) { toast("Could not open this app") } }
            return "OK"
        }

        /** Open any installed app by its visible name (voice command). */
        @JavascriptInterface fun openAppByName(name: String): String {
            val want = name.lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
            if (want.isBlank()) return "NOTFOUND"
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = try { packageManager.queryIntentActivities(main, 0) } catch (e: Exception) { emptyList() }
            fun norm(x: String) = x.lowercase().replace(Regex("[^a-z0-9 ]"), "").trim()
            val hit = apps.firstOrNull { norm(it.loadLabel(packageManager).toString()) == want }
                ?: apps.firstOrNull { norm(it.loadLabel(packageManager).toString()).contains(want) }
                ?: apps.firstOrNull { it.activityInfo.packageName.lowercase().contains(want.replace(" ", "")) }
            if (hit == null) return "NOTFOUND"
            val pkg = hit.activityInfo.packageName
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: return "NOTFOUND"
            runOnUiThread { try { startActivity(launch) } catch (e: Exception) { toast("Could not open $name") } }
            return "OK:$pkg"
        }

        /** Open phone settings screens by voice command. */
        @JavascriptInterface fun openSettings(kind: String): String {
            val action = when (kind.lowercase()) {
                "wifi", "wifisettings" -> android.provider.Settings.ACTION_WIFI_SETTINGS
                "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                "sound" -> android.provider.Settings.ACTION_SOUND_SETTINGS
                "display", "brightness" -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                "notification", "notifications" -> android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS
                "battery" -> android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS
                "location" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
                "assistant" -> { openAssistantSettings(); return "OK" }
                "tts", "texttospeech" -> { openTtsSettings(); return "OK" }
                "app" -> { openAppSettings(); return "OK" }
                else -> android.provider.Settings.ACTION_SETTINGS
            }
            runOnUiThread {
                try {
                    val i = Intent(action)
                    if (action == android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, packageName)
                    startActivity(i)
                } catch (e: Exception) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    catch (e2: Exception) { toast("Could not open settings") }
                }
            }
            return "OK"
        }

        @JavascriptInterface fun openUrl(url: String): String {
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
                catch (e: Exception) { toast("Could not open link") }
            }
            return "OK"
        }
        @JavascriptInterface fun dialNumber(number: String): String {
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_DIAL, android.net.Uri.parse("tel:$number"))) }
                catch (e: Exception) { toast("Could not open dialer") }
            }
            return "OK"
        }
        @JavascriptInterface fun openMaps(query: String): String {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW,
                        android.net.Uri.parse("geo:0,0?q=" + android.net.Uri.encode(query))))
                } catch (e: Exception) {
                    try { startActivity(Intent(Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://www.google.com/maps/search/" + android.net.Uri.encode(query)))) }
                    catch (e2: Exception) { toast("Could not open maps") }
                }
            }
            return "OK"
        }
        @JavascriptInterface fun openCamera(): String {
            runOnUiThread {
                try { startActivity(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)) }
                catch (e: Exception) { toast("Could not open camera") }
            }
            return "OK"
        }

        // ---- Voice: male/female presets + real phone voices + speed ----
        @JavascriptInterface fun getVoices(): String {
            val arr = JSONArray()
            try {
                tts?.voices?.sortedBy { it.name }?.forEach { v: Voice ->
                    arr.put(JSONObject().put("name", v.name)
                        .put("locale", v.locale?.toLanguageTag() ?: "")
                        .put("quality", v.quality)
                        .put("network", v.isNetworkConnectionRequired)
                        .put("gender", voiceGenderOf(v)))
                }
            } catch (e: Exception) { }
            return arr.toString()
        }
        @JavascriptInterface fun voiceInfo(): String {
            val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
            return JSONObject()
                .put("name", p.getString("voice_name", "") ?: "")
                .put("pitch", p.getFloat("voice_pitch", 1.0f).toDouble())
                .put("rate", p.getFloat("voice_rate", 0.95f).toDouble())
                .put("gender", p.getString("voice_gender", "") ?: "")
                .put("effectiveName", tts?.voice?.name ?: "")
                .toString()
        }
        @JavascriptInterface fun setVoice(name: String, pitch: Double, rate: Double): String {
            val picked = tts?.voices?.firstOrNull { it.name == name }
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putString("voice_name", name)
                .putString("voice_gender", if (picked != null) voiceGenderOf(picked) else "")
                .putFloat("voice_pitch", pitch.toFloat())
                .putFloat("voice_rate", rate.toFloat()).apply()
            runOnUiThread { applyVoiceSettings() }
            return "Voice set"
        }
        /** Male/female: store gender, clear fixed voice so selection is
         *  per-language (Hindi reply = Hindi gender voice, English = English),
         *  with clearly separated pitch. Returns the selected voice name. */
        @JavascriptInterface fun setVoiceGender(gender: String, pitch: Double, rate: Double): String {
            val g = if (gender == "male") "male" else "female"
            val p = if (g == "female") pitch.coerceAtLeast(1.12) else pitch.coerceAtMost(0.85)
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putString("voice_gender", g)
                .putString("voice_name", "")
                .putFloat("voice_pitch", p.toFloat())
                .putFloat("voice_rate", rate.toFloat()).apply()
            runOnUiThread { applyVoiceSettings() }
            return selectVoice("hi")?.name ?: selectVoice("en")?.name ?: ""
        }
        @JavascriptInterface fun setVoicePitchRate(pitch: Double, rate: Double): String {
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putFloat("voice_pitch", pitch.toFloat())
                .putFloat("voice_rate", rate.toFloat()).apply()
            runOnUiThread { applyVoiceSettings() }
            return "Voice set"
        }
        @JavascriptInterface fun testVoice() { testVoiceLang("en") }
        @JavascriptInterface fun testVoiceLang(lang: String) {
            runOnUiThread {
                val l = if (lang == "hi") "hi" else "en"
                selectVoice(l)?.let { tts?.voice = it }
                tts?.language = if (l == "hi") Locale("hi", "IN") else Locale("en", "IN")
                tts?.setPitch(effectivePitch())
                val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
                tts?.setSpeechRate(p.getFloat("voice_rate", 0.95f))
                val sample = if (l == "hi")
                    "नमस्ते, मैं रेडब्लू एआई हूँ। यह मेरी आवाज़ है।"
                else "Hello, I am RedBlue AI. This is my voice."
                tts?.speak(sample, TextToSpeech.QUEUE_FLUSH, null, "test")
            }
        }
        @JavascriptInterface fun openTtsSettings() {
            runOnUiThread {
                try { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
                catch (e: Exception) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS)) }
                    catch (e2: Exception) { toast("Could not open Text-to-Speech settings") }
                }
            }
        }


        // ---- Permissions: status + request + phone settings ----
        @JavascriptInterface fun permissionStatus(): String {
            fun granted(p: String) = checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            return JSONObject()
                .put("mic", granted(android.Manifest.permission.RECORD_AUDIO))
                .put("notifications", if (Build.VERSION.SDK_INT >= 33)
                    granted(android.Manifest.permission.POST_NOTIFICATIONS) else true)
                .put("biometric", granted(android.Manifest.permission.USE_BIOMETRIC))
                .toString()
        }
        @JavascriptInterface fun requestPermission(name: String) {
            runOnUiThread {
                when (name) {
                    "mic" -> requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 11)
                    "notifications" -> if (Build.VERSION.SDK_INT >= 33)
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 12)
                }
            }
        }
        @JavascriptInterface fun openAppSettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(android.net.Uri.parse("package:$packageName")))
                } catch (e: Exception) { toast("Could not open settings") }
            }
        }


        // ---- Voice assistant settings + Search ----
        @JavascriptInterface fun openAssistantSettings() {
            runOnUiThread {
                val actions = listOf(
                    "android.settings.VOICE_INPUT_SETTINGS",
                    android.provider.Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                    android.provider.Settings.ACTION_SETTINGS)
                for (a in actions) {
                    try { startActivity(Intent(a)); return@runOnUiThread }
                    catch (e: Exception) { }
                }
                toast("Could not open assistant settings")
            }
        }
        @JavascriptInterface fun webSearch(query: String) {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_WEB_SEARCH)
                        .putExtra(android.app.SearchManager.QUERY, query))
                } catch (e: Exception) {
                    try {
                        val url = "https://www.google.com/search?q=" +
                            java.net.URLEncoder.encode(query, "UTF-8")
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    } catch (e2: Exception) { toast("Could not open search") }
                }
            }
        }

        @JavascriptInterface fun startListening(lang: String = "auto") {
            runOnUiThread { tts?.stop()
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 7)
                }
                val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, when(lang){"english"->"en-IN";"hindi"->"hi-IN";else->"hi-IN"})
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, when(lang){"english"->"en-IN";else->"hi-IN"})
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak now…")
                    if(lang.endsWith(":offline")) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
                try { startActivityForResult(i, 42) }
                catch (e: Exception) { toast("Voice input is not available on this phone") }
            }
        }

        @JavascriptInterface fun speak(text: String) {
            runOnUiThread {
                val clean = cleanForSpeech(text).take(1500)
                if (clean.isBlank()) return@runOnUiThread
                val hindi = clean.any { it in '\u0900'..'\u097F' } ||
                    Regex("\\b(hai|hain|karo|karna|bolo|nahi|aur|kya|yeh|mera|tum|aap|chahiye|ho gaya)\\b", RegexOption.IGNORE_CASE)
                        .containsMatchIn(clean)
                val lang = if (hindi) "hi" else "en"
                // Gender-aware: Hindi text uses the Hindi male/female voice,
                // English text the English male/female voice (selectVoice).
                selectVoice(lang)?.let { tts?.voice = it }
                tts?.language = if (hindi) Locale("hi", "IN") else Locale("en", "IN")
                applyVoiceSettingsRatePitch()
                val vol = getSharedPreferences("settings", Context.MODE_PRIVATE).getFloat("voice_volume", 1.0f)
                val params = android.os.Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol) }
                tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, params, "reply")
            }
        }
        @JavascriptInterface fun stopSpeaking() { tts?.stop() }
        @JavascriptInterface fun setVoiceVolume(v: Double) {
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putFloat("voice_volume", v.toFloat()).apply()
        }

        /** Attach image/file to chat (WhatsApp-style + button). */
        @JavascriptInterface fun pickAttachment() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "text/*", "application/pdf", "application/json"))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try { startActivityForResult(i, 56) }
                catch (e: Exception) { toast("File picker is not available on this phone") }
            }
        }

        /** Pick a video/file (no storage permission) and share it to a social app. */
        @JavascriptInterface fun pickFileAndShare(pkg: String, caption: String) {
            pendingSharePkg = pkg; pendingShareCaption = caption
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("video/*", "image/*", "audio/*", "application/pdf", "text/plain"))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                try { startActivityForResult(i, 55) }
                catch (e: Exception) { toast("File picker is not available on this phone") }
            }
        }

        /** Background reminder notification (not background auto-posting). */
        @JavascriptInterface fun setReminder(minutes: Int, title: String): String {
            return try {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 12) }
                }
                val am = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
                val pi = android.app.PendingIntent.getBroadcast(
                    this@MainActivity, 99,
                    Intent(this@MainActivity, ReminderReceiver::class.java).putExtra("title", title),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                val at = System.currentTimeMillis() + minutes.coerceAtLeast(1) * 60_000L
                am.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP, at, pi)
                "Reminder set for $minutes minute(s). Notification permission may be asked."
            } catch (e: Exception) { "Reminder failed: ${e.message}" }
        }


        @JavascriptInterface fun appVersion(): String = try {
            val pi = packageManager.getPackageInfo(packageName, 0)
            "v" + pi.versionName + " (" + (if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()) + ")"
        } catch (e: Exception) { "unknown" }

        @JavascriptInterface fun notifyProgress(title: String, msg: String) {
            try {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    runOnUiThread { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 12) }
                }
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
                    android.app.NotificationChannel("redblue_updates", "RedBlue AI Updates",
                        android.app.NotificationManager.IMPORTANCE_DEFAULT))
                val open = android.app.PendingIntent.getActivity(this@MainActivity, 7,
                    Intent(this@MainActivity, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
                val n = android.app.Notification.Builder(this@MainActivity, "redblue_updates")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setContentTitle(title).setContentText(msg)
                    .setStyle(android.app.Notification.BigTextStyle().bigText(msg))
                    .setContentIntent(open).setAutoCancel(true).build()
                nm.notify(77, n)
            } catch (e: Exception) { }
        }

        /** Download finished APK automatically; install screen opens on completion. */
        @JavascriptInterface fun downloadAndInstall(url: String): String {
            if (!url.startsWith("https://")) return "Download refused: only https APK URLs are allowed."
            return try {
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                val fileName = "RedBlueAI-update-" + System.currentTimeMillis() + ".apk"
                val destDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                if (destDir != null && !destDir.exists()) destDir.mkdirs()
                val destFile = if (destDir != null) File(destDir, fileName) else null
                val req = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                    .setTitle("RedBlue AI update")
                    .setDescription("Downloading updated RedBlue AI APK")
                    .setNotificationVisibility(android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setMimeType("application/vnd.android.package-archive")
                    .setAllowedOverMetered(true).setAllowedOverRoaming(true)
                    // App-owned external Download folder (Android/data/com.redblue.ai/files/Download):
                    // ApkFileProvider serves it to the installer as content://.
                    // Public Download + file:// intent was the exposed-file failure.
                    .setDestinationInExternalFilesDir(this@MainActivity, Environment.DIRECTORY_DOWNLOADS, fileName)
                val id = dm.enqueue(req)
                // Save downloadId -> destination path ourselves; install screen
                // reads this, never DownloadManager's deprecated filename column.
                val edit = getSharedPreferences("update", Context.MODE_PRIVATE).edit().putLong("downloadId", id)
                if (destFile != null) edit.putString("downloadPath_$id", destFile.absolutePath)
                    .putString("downloadPath", destFile.absolutePath)
                edit
                    .remove("pendingInstallId").remove("pendingInstallPath").putBoolean("awaitingInstallPermission", false).apply()
                installOpenedForId = -1L
                runOnUiThread { startDownloadPoll(id) }
                "Download started. Progress is checked every 2 seconds; Android install screen will open automatically when it finishes."
            } catch (e: Exception) { "Download could not start: ${e.message}" }
        }

        /** JS poll saw DONE (or user tapped retry-install): open install screen now. */
        @JavascriptInterface fun openDownloadedInstall(): String {
            val id = getSharedPreferences("update", Context.MODE_PRIVATE).getLong("downloadId", -1L)
            // No saved id (old pending): openInstallScreen falls back to the
            // newest .apk in the app Download folder.
            runOnUiThread { openInstallScreen(if (id < 0) -99L else id) }
            return "Opening Android install screen…"
        }

        @JavascriptInterface fun downloadProgress(): String {
            return try {
                val id = getSharedPreferences("update", Context.MODE_PRIVATE).getLong("downloadId", -1L)
                if (id < 0) return "FAILED: no download"
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as android.app.DownloadManager
                val c = dm.query(android.app.DownloadManager.Query().setFilterById(id))
                var out = "Downloading…"
                if (c != null && c.moveToFirst()) {
                    val status = c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_STATUS))
                    val done = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    out = when (status) {
                        android.app.DownloadManager.STATUS_SUCCESSFUL -> "DONE"
                        android.app.DownloadManager.STATUS_FAILED -> "FAILED: " + downloadReasonText(c.getInt(c.getColumnIndexOrThrow(android.app.DownloadManager.COLUMN_REASON)))
                        else -> if (total > 0) "Downloading update: " + (done * 100 / total) + "%" else "Downloading update…"
                    }
                }
                c?.close(); out
            } catch (e: Exception) { "FAILED: ${e.message}" }
        }

        /**
         * Social share — opens the installed app on the phone; the user taps Post.
         * This does NOT do background auto-posting (platform API permission required).
         * Empty pkg = system chooser (all apps).
         */
        @JavascriptInterface fun shareTo(pkg: String, text: String) {
            runOnUiThread {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    if (pkg.isNotBlank()) setPackage(pkg)
                }
                try {
                    if (pkg.isNotBlank()) startActivity(i)
                    else startActivity(Intent.createChooser(i, "Post to…"))
                } catch (e: Exception) {
                    try {
                        val any = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text)
                        }
                        startActivity(Intent.createChooser(any, "Post to…"))
                    } catch (e2: Exception) { toast("This app was not found on your phone") }
                }
            }
        }
    }

    private fun applyVoiceSettingsRatePitch() {
        val p = getSharedPreferences("settings", Context.MODE_PRIVATE)
        tts?.setPitch(effectivePitch())
        tts?.setSpeechRate(p.getFloat("voice_rate", 0.95f))
    }

    /**
     * Clean text for voice-over: symbols, emoji, markdown, links, code,
     * bullet/table markers and decorative words will NOT be spoken.
     * Only real words, numbers and sentence punctuation (. , ? !) remain.
     */
    private fun cleanForSpeech(text: String): String {
        var t = text
        // Skip code blocks / inline code completely
        t = t.replace(Regex("(?s)```.*?```"), " ")
        t = t.replace(Regex("`[^`]*`"), " ")
        // Skip URLs, emails, file paths
        t = t.replace(Regex("https?://\\S+|www\\.\\S+"), " ")
        t = t.replace(Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+"), " ")
        // Markdown images/links: keep only the label, not the address
        t = t.replace(Regex("!?\\[([^\\]]*)\\]\\([^)]*\\)"), "$1")
        // Skip HTML tags
        t = t.replace(Regex("<[^>]+>"), " ")
        // Line-start markers: heading #, quote >, bullet -, *, +, numbered list, checkbox
        t = t.replace(Regex("(?m)^\\s{0,3}#{1,6}\\s*"), "")
        t = t.replace(Regex("(?m)^\\s*>\\s?"), "")
        t = t.replace(Regex("(?m)^\\s*[-*+•·▪◦]\\s+"), "")
        t = t.replace(Regex("(?m)^\\s*\\d{1,3}[.)]\\s+"), "")
        t = t.replace(Regex("\\[[ xX]\\]"), " ")
        // Decorative lines --- === *** ___ ~~~
        t = t.replace(Regex("(?m)^\\s*[-=*_~]{3,}\\s*$"), " ")
        // Table pipes and separator row
        t = t.replace(Regex("(?m)^\\s*\\|[\\s:|-]+\\|\\s*$"), " ")
        t = t.replace("|", ", ")
        // Skip emoji / pictographs / dingbats / variation selectors / ZWJ
        t = t.replace(Regex("[\\u2600-\\u27BF\\u2300-\\u23FF\\u2B00-\\u2BFF\\u2190-\\u21FF\\u25A0-\\u25FF\\uFE0F\\u200D]"), " ")
        t = t.replace(Regex("[\\uD83C-\\uDBFF][\\uDC00-\\uDFFF]"), " ")
        // Say % and ₹ as words, not symbols
        t = t.replace("%", " percent ")
        t = t.replace("₹", " rupees ")
        // Skip remaining symbols: # * _ ~ ^ = + < > \\ / @ $ % & brackets braces
        // (the hashtag word and @name stay; only the symbol goes)
        t = t.replace(Regex("[#*_~^=+<>\\\\/@$%&{}\\[\\]()|]"), " ")
        // Decorative / UI words that should not be spoken
        t = t.replace(Regex("(?i)\\b(share|copy|speak|stop|muted|speaking)\\s*[:：]"), " ")
        // Decimal numbers: say "point", never a symbol
        t = t.replace(Regex("(\\d)\\.(\\d)"), "$1 point $2")
        // FINAL WHITELIST: only letters, marks, numbers, spaces and sentence
        // pauses (. , ? !) survive. Every other symbol/emoji/mark is removed,
        // so text-to-speech can never read a symbol aloud.
        t = t.replace(Regex("[^\\p{L}\\p{M}\\p{N}\\s.,?!]"), " ")
        // Collapse repeated punctuation, remove empty punctuation lines
        t = t.replace(Regex("([.!?,;:])\\1+"), "$1")
        t = t.replace(Regex("\\s+([,.!?;:])"), "$1")
        t = t.replace(Regex("[ \t]+"), " ")
        t = t.replace(Regex("\\n{2,}"), ". ")
        t = t.replace(Regex("\\s+"), " ").trim()
        t = t.trim('.', ',', ';', ':', '-', ' ')
        return t
    }

    private fun js(code: String) { runOnUiThread { web.evaluateJavascript(code, null) } }
    private fun toast(msg: String) { runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
}

/** API key encrypted with Android Keystore (AES-GCM) into SharedPreferences. */
object KeyVault {
    private const val ALIAS = "redblue_nara_key"
    private const val PREF = "vault"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun save(ctx: Context, plain: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(enc, Base64.NO_WRAP))
            .apply()
    }

    fun load(ctx: Context): String? {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val iv = p.getString("iv", null) ?: return null
        val data = p.getString("data", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) { null }
    }

    fun clear(ctx: Context) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply()
    }
}


/** GitHub token encrypted with Android Keystore (AES-GCM), separate from Nara key. */
object GithubTokenVault {
    private const val ALIAS = "redblue_github_token"
    private const val PREF = "github_vault"
    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun save(ctx: Context, plain: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val enc = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("data", Base64.encodeToString(enc, Base64.NO_WRAP)).apply()
    }
    fun load(ctx: Context): String? {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val iv = p.getString("iv", null) ?: return null
        val data = p.getString("data", null) ?: return null
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) { null }
    }
    fun clear(ctx: Context) { ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().clear().apply() }
}

/** Background reminder notification — opens the app; never auto-posts. */
class ReminderReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(android.app.NotificationChannel(
                "redblue_reminders", "RedBlue AI Reminders", android.app.NotificationManager.IMPORTANCE_HIGH))
        }
        val open = android.app.PendingIntent.getActivity(ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
        val n = android.app.Notification.Builder(ctx, "redblue_reminders")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(intent.getStringExtra("title") ?: "RedBlue AI reminder")
            .setContentText("Open RedBlue AI to post / check. Tap to open.")
            .setContentIntent(open).setAutoCancel(true).build()
        try { nm.notify(99, n) } catch (e: Exception) { }
    }
}
