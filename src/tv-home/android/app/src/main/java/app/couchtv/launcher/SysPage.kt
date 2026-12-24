package app.couchtv.launcher

import android.app.ActivityManager
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Quiddre TV OS 6.0: files, apps, storage, power. Registered on the page as TVSYS.
 *
 * The page is the eyes; every decision that cannot be undone (a delete, a shutdown) is taken
 * here. The page's timers die with the page, so the shutdown countdown lives in this class.
 */
class SysPage(private val act: MainActivity, private val web: WebView?) {

    private val ui = Handler(Looper.getMainLooper())
    private val prefs = act.getSharedPreferences("quiddre", Context.MODE_PRIVATE)
    private val pm: PackageManager = act.packageManager
    private val icons = HashMap<String, String>()

    private fun push(code: String) {
        ui.post { try { web?.evaluateJavascript(code, null) } catch (e: Exception) {} }
    }

    // ------------------------------------------------------------------ shell

    @Volatile private var rootChecked = false
    @Volatile private var rootOk = false

    private fun hasRoot(): Boolean {
        if (rootChecked) return rootOk
        rootOk = try {
            val p = ProcessBuilder("su", "0", "id").redirectErrorStream(true).start()
            val s = p.inputStream.bufferedReader().readText()
            p.waitFor()
            s.contains("uid=0")
        } catch (e: Exception) { false }
        rootChecked = true
        return rootOk
    }

    private fun sh(cmd: String, root: Boolean): String = try {
        // 本机 toybox su 不支持 -c，用法是 su <uid> <cmd>
        val pb = if (root) ProcessBuilder("su", "0", "sh", "-c", cmd) else ProcessBuilder("sh", "-c", cmd)
        pb.redirectErrorStream(true)
        val p = pb.start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (e: Exception) { "" }

    // 6.0 文件管理需要读外置存储；电视没有可点的权限弹窗入口，这里用系统运行时弹窗申请一次
    @Volatile private var permDone = false

    private fun ensurePerm() {
        if (permDone) return
        try {
            val need = ArrayList<String>()
            if (act.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                need.add(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            if (act.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                need.add(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
            if (need.isEmpty()) { permDone = true; return }
            permDone = true
            ui.post { try { act.requestPermissions(need.toTypedArray(), 1001) } catch (e: Exception) {} }
        } catch (e: Exception) {}
    }

    // ------------------------------------------------------------------ files

    private fun usbRoots(): List<File> {
        val seen = LinkedHashMap<String, File>()
        val cands = ArrayList<File>()
        for (base in arrayOf("/storage", "/mnt/media_rw", "/mnt/usb_storage")) {
            File(base).listFiles()?.let { cands.addAll(it) }
        }
        for (f in cands) {
            val n = f.name
            if (n == "emulated" || n == "self" || n == "sdcard0" || n == "enc_emulated" || n == "sdcard") continue
            if (!f.isDirectory) continue
            if (!f.canRead()) continue
            val key = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
            seen[key] = f
        }
        return seen.values.toList()
    }

    private fun kindOf(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (e) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp" -> "img"
            "mp4", "m4v", "mkv", "avi", "ts", "m2ts", "mov", "wmv", "flv", "3gp" -> "vid"
            "mp3", "flac", "wav", "aac", "m4a", "ogg", "ape" -> "aud"
            "apk" -> "apk"
            "" -> "other"
            else -> "other"
        }
    }

    @JavascriptInterface
    fun fmRoots(): String {
        ensurePerm()
        val out = JSONArray()
        try {
            val ext = Environment.getExternalStorageDirectory()
            out.put(JSONObject()
                .put("id", "sdcard")
                .put("name", "本机存储")
                .put("path", ext.absolutePath)
                .put("kind", "internal")
                .put("writable", ext.canWrite()))
            var n = 1
            for (f in usbRoots()) {
                out.put(JSONObject()
                    .put("id", "usb" + n)
                    .put("name", "U 盘 " + n)
                    .put("path", f.absolutePath)
                    .put("kind", "usb")
                    .put("writable", f.canWrite()))
                n++
            }
        } catch (e: Exception) {}
        return out.toString()
    }

    @JavascriptInterface
    fun fmList(path: String): String {
        ensurePerm()
        val o = JSONObject()
        val arr = JSONArray()
        try {
            val dir = File(path)
            o.put("path", dir.absolutePath)
            if (!dir.exists()) { o.put("items", arr); o.put("err", "目录不存在"); return o.toString() }
            if (!dir.isDirectory) { o.put("items", arr); o.put("err", "不是文件夹"); return o.toString() }
            if (!dir.canRead()) { o.put("items", arr); o.put("err", "没有读取权限"); return o.toString() }

            val kids = dir.listFiles() ?: arrayOf<File>()
            val dirs = ArrayList<File>()
            val files = ArrayList<File>()
            for (f in kids) {
                if (f.name.startsWith(".")) continue
                if (f.isDirectory) dirs.add(f) else files.add(f)
            }
            dirs.sortBy { it.name.lowercase(Locale.US) }
            files.sortBy { it.name.lowercase(Locale.US) }

            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US)
            var cut = false
            var shown = 0
            for (f in dirs) {
                if (shown >= 2000) { cut = true; break }
                arr.put(JSONObject()
                    .put("n", f.name)
                    .put("dir", true)
                    .put("size", 0L)
                    .put("time", f.lastModified())
                    .put("t", fmt.format(Date(f.lastModified())))
                    .put("k", "dir"))
                shown++
            }
            for (f in files) {
                if (shown >= 2000) { cut = true; break }
                val k = kindOf(f.name)
                arr.put(JSONObject()
                    .put("n", f.name)
                    .put("dir", false)
                    .put("size", f.length())
                    .put("time", f.lastModified())
                    .put("t", fmt.format(Date(f.lastModified())))
                    .put("k", k))
                shown++
            }
            o.put("items", arr)
            o.put("cut", cut)
            o.put("writable", dir.canWrite())
        } catch (e: Exception) {
            o.put("items", arr)
            o.put("err", "读取失败")
        }
        return o.toString()
    }

    private fun thumbCacheDir(): File {
        val d = File(act.cacheDir, "fmthumbs")
        if (!d.isDirectory) d.mkdirs()
        return d
    }

    /** 200x112 centre-cropped JPEG of a picture or a video's first frame, as a data URL. */
    @JavascriptInterface
    fun fmThumb(path: String): String {
        val f = File(path)
        if (!f.isFile) return ""
        val key = (f.absolutePath + "|" + f.length() + "|" + f.lastModified()).hashCode().toString()
        val out = File(thumbCacheDir(), key + ".jpg")
        if (out.isFile && out.length() > 0) return dataUrl(out.readBytes())

        val tw = 200
        val th = 112
        val bmp: Bitmap = try {
            if (kindOf(f.name) == "vid") videoFrame(f) ?: return ""
            else {
                val b = BitmapFactory.Options()
                b.inJustDecodeBounds = true
                BitmapFactory.decodeFile(f.absolutePath, b)
                if (b.outWidth <= 0 || b.outHeight <= 0) return ""
                var sample = 1
                while (b.outWidth / (sample * 2) >= tw && b.outHeight / (sample * 2) >= th) sample *= 2
                val o2 = BitmapFactory.Options()
                o2.inSampleSize = sample
                BitmapFactory.decodeFile(f.absolutePath, o2) ?: return ""
            }
        } catch (e: Throwable) { return "" }

        val result = try {
            val scale = maxOf(tw.toFloat() / bmp.width, th.toFloat() / bmp.height)
            val nw = Math.max(tw, (bmp.width * scale).toInt())
            val nh = Math.max(th, (bmp.height * scale).toInt())
            val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
            Bitmap.createBitmap(scaled, (nw - tw) / 2, (nh - th) / 2, tw, th)
        } catch (e: Throwable) { null }
        if (result == null) return ""
        return try {
            val bo = ByteArrayOutputStream()
            result.compress(Bitmap.CompressFormat.JPEG, 70, bo)
            val bytes = bo.toByteArray()
            out.writeBytes(bytes)
            trimThumbs()
            dataUrl(bytes)
        } catch (e: Throwable) { "" }
    }

    private fun videoFrame(f: File): Bitmap? = try {
        val mmr = android.media.MediaMetadataRetriever()
        mmr.setDataSource(f.absolutePath)
        val b = mmr.getFrameAtTime(0)
        try { mmr.release() } catch (e: Exception) {}
        b
    } catch (e: Throwable) { null }

    private fun trimThumbs() {
        try {
            val d = thumbCacheDir()
            val all = d.listFiles() ?: return
            if (all.size <= 400) return
            all.sortBy { it.lastModified() }
            for (i in 0 until all.size - 320) all[i].delete()
        } catch (e: Exception) {}
    }

    /** The whole picture, fitted into 1280x720, for the built-in viewer. */
    @JavascriptInterface
    fun fmImage(path: String): String {
        return try {
            val f = File(path)
            if (!f.isFile) return ""
            val b = BitmapFactory.Options()
            b.inJustDecodeBounds = true
            BitmapFactory.decodeFile(f.absolutePath, b)
            if (b.outWidth <= 0) return ""
            var sample = 1
            while (b.outWidth / (sample * 2) >= 1280 && b.outHeight / (sample * 2) >= 720) sample *= 2
            val o = BitmapFactory.Options()
            o.inSampleSize = sample
            val bmp = BitmapFactory.decodeFile(f.absolutePath, o) ?: return ""
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, bo)
            dataUrl(bo.toByteArray())
        } catch (e: Throwable) { "" }
    }

    private fun dataUrl(bytes: ByteArray): String =
        "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)

    private fun contentUri(f: File): Uri =
        Uri.parse("content://" + QFileProvider.AUTHORITY + "/" + Uri.encode(f.absolutePath))

    @JavascriptInterface
    fun fmOpen(path: String): Boolean {
        val f = File(path)
        if (!f.isFile) return false
        if (kindOf(f.name) == "apk") return installApk(f)
        val mime = mimeOfName(f.name)
        val i = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri(f), mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            if (pm.resolveActivity(i, 0) == null) false else { act.startActivity(i); true }
        } catch (e: Exception) { false }
    }

    @JavascriptInterface
    fun fmInstall(path: String): Boolean {
        val f = File(path)
        if (!f.isFile) return false
        return installApk(f)
    }

    private fun installApk(f: File): Boolean {
        val uri = contentUri(f)
        val first = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
            data = uri
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        try { act.startActivity(first); return true } catch (e: Exception) {}
        val second = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try { act.startActivity(second); true } catch (e: Exception) { false }
    }

    @JavascriptInterface
    fun fmDelete(path: String): String {
        val o = JSONObject()
        try {
            val f = File(path)
            if (!f.exists()) { o.put("ok", false); o.put("err", "文件不存在"); return o.toString() }
            val ok = if (f.isDirectory) delTree(f) else f.delete()
            o.put("ok", ok)
            if (!ok) o.put("err", "删不掉，可能没有权限")
        } catch (e: Exception) {
            o.put("ok", false); o.put("err", "删不掉")
        }
        return o.toString()
    }

    private fun delTree(f: File): Boolean {
        if (f.isDirectory) {
            val kids = f.listFiles() ?: return false
            for (k in kids) delTree(k)
        }
        return f.delete()
    }

    @JavascriptInterface
    fun fmRename(path: String, newName: String): String {
        val o = JSONObject()
        try {
            val name = newName.trim()
            if (name.isEmpty() || name.contains("/")) { o.put("ok", false); o.put("err", "名字不对"); return o.toString() }
            val f = File(path)
            if (!f.exists()) { o.put("ok", false); o.put("err", "文件不存在"); return o.toString() }
            val to = File(f.parentFile, name)
            if (to.exists()) { o.put("ok", false); o.put("err", "已经有同名的了"); return o.toString() }
            val ok = f.renameTo(to)
            o.put("ok", ok)
            if (ok) o.put("path", to.absolutePath) else o.put("err", "改不了，可能没有权限")
        } catch (e: Exception) {
            o.put("ok", false); o.put("err", "改不了")
        }
        return o.toString()
    }

    // ------------------------------------------------------------------ apps

    private fun launcherApps(): List<ApplicationInfo> {
        val pkgs = LinkedHashSet<String>()
        for (cat in arrayOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER)) {
            val q = Intent(Intent.ACTION_MAIN).addCategory(cat)
            for (ri in pm.queryIntentActivities(q, 0)) pkgs.add(ri.activityInfo.packageName)
        }
        val out = ArrayList<ApplicationInfo>()
        for (p in pkgs) {
            try { out.add(pm.getApplicationInfo(p, 0)) } catch (e: Exception) {}
        }
        return out
    }

    private fun apkSize(ai: ApplicationInfo): Long = try {
        var n = File(ai.sourceDir).length()
        ai.splitSourceDirs?.forEach { n += File(it).length() }
        n
    } catch (e: Exception) { 0L }

    @JavascriptInterface
    fun appManager(): String {
        val arr = JSONArray()
        try {
            val list = launcherApps().sortedByDescending { apkSize(it) }
            for (ai in list) {
                val label = try { pm.getApplicationLabel(ai).toString() } catch (e: Exception) { ai.packageName }
                arr.put(JSONObject()
                    .put("pkg", ai.packageName)
                    .put("label", label)
                    .put("system", (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0)
                    .put("size", apkSize(ai))
                    .put("self", ai.packageName == act.packageName))
            }
        } catch (e: Exception) {}
        return arr.toString()
    }

    /** Icon per package as PNG base64, drawn at 96px. Cached: this is asked once. */
    @JavascriptInterface
    fun appIconMap(): String {
        val o = JSONObject()
        try {
            for (ai in launcherApps()) {
                if (o.has(ai.packageName)) continue
                o.put(ai.packageName, iconB64(ai))
            }
        } catch (e: Exception) {}
        return o.toString()
    }

    private fun iconB64(ai: ApplicationInfo): String {
        icons[ai.packageName]?.let { return it }
        return try {
            val d = pm.getApplicationIcon(ai)
            val size = 96
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            if (d is BitmapDrawable) d.setBounds(0, 0, size, size) else d.setBounds(0, 0, size, size)
            d.draw(c)
            val bo = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 90, bo)
            val s = Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP)
            icons[ai.packageName] = s
            s
        } catch (e: Throwable) { "" }
    }

    /** Cache of one app, in bytes. Root: /data/data/<pkg>/cache; else the app's own cache only. */
    private fun cacheOf(pkg: String): Long {
        var n = 0L
        if (pkg == act.packageName) n += dirSize(act.cacheDir)
        if (hasRoot()) {
            val o = sh("du -sk /data/data/" + pkg + "/cache 2>/dev/null", true)
            n += (o.trim().split("\t", " ").firstOrNull()?.toLongOrNull() ?: 0L) * 1024
        }
        val ext = File("/storage/emulated/0/Android/data/" + pkg + "/cache")
        n += dirSize(ext)
        return n
    }

    private fun dirSize(d: File): Long {
        if (!d.exists()) return 0L
        if (d.isFile) return d.length()
        var n = 0L
        val kids = d.listFiles() ?: return 0L
        for (k in kids) n += if (k.isDirectory) dirSize(k) else k.length()
        return n
    }

    @JavascriptInterface
    fun appCacheSize(pkg: String): String = try { cacheOf(pkg).toString() } catch (e: Exception) { "0" }

    @JavascriptInterface
    fun appCacheClear(pkg: String): String {
        val o = JSONObject()
        try {
            val before = cacheOf(pkg)
            if (hasRoot()) {
                sh("rm -rf /data/data/" + pkg + "/cache/* /data/data/" + pkg + "/cache/.[!.]* 2>/dev/null", true)
                sh("rm -rf /storage/emulated/0/Android/data/" + pkg + "/cache/* 2>/dev/null", false)
            } else if (pkg == act.packageName) {
                delTree(act.cacheDir)
            }
            val after = cacheOf(pkg)
            o.put("ok", true)
            o.put("freed", Math.max(0L, before - after))
        } catch (e: Exception) {
            o.put("ok", false)
            o.put("err", "清不掉")
        }
        return o.toString()
    }

    @JavascriptInterface
    fun appStop(pkg: String): Boolean {
        if (pkg.isBlank() || pkg == act.packageName) return false
        // FORCE_STOP_PACKAGES is a privileged permission: this app is a priv-app, so it holds it.
        try {
            val am = act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val m = Class.forName("android.app.ActivityManager").getMethod("forceStopPackage", String::class.java)
            m.invoke(am, pkg)
            return true
        } catch (e: Throwable) {}
        return try {
            sh("am force-stop " + pkg, true)
            true
        } catch (e: Exception) { false }
    }

    // ------------------------------------------------------------------ storage

    @Volatile private var cleanBusy = false
    @Volatile private var cleanJson = "{\"busy\":false}"

    @JavascriptInterface
    fun cleanScan(): Boolean {
        if (cleanBusy) return false
        cleanBusy = true
        cleanJson = "{\"busy\":true}"
        Thread {
            val o = JSONObject()
            try {
                val c = cacheSize()
                val a = scanApks()
                val t = tmpSize()
                o.put("busy", false)
                o.put("root", hasRoot())
                o.put("cache", c.first)
                o.put("cacheApps", c.second)
                o.put("apk", a.first)
                o.put("apkN", a.second)
                o.put("tmp", t)
                o.put("total", diskTotal())
                o.put("free", diskFree())
            } catch (e: Exception) {
                o.put("busy", false)
                o.put("err", "扫描失败")
            }
            cleanJson = o.toString()
            cleanBusy = false
        }.start()
        return true
    }

    @JavascriptInterface
    fun cleanState(): String = cleanJson

    @JavascriptInterface
    fun cleanRun(which: String): Boolean {
        if (cleanBusy) return false
        cleanBusy = true
        cleanJson = "{\"busy\":true}"
        Thread {
            val o = JSONObject()
            try {
                val parts = which.split(",").map { it.trim() }
                var before = 0L
                if (parts.contains("cache")) before += cacheSize().first
                if (parts.contains("apk")) before += scanApks().first
                if (parts.contains("tmp")) before += tmpSize()

                if (parts.contains("cache")) {
                    sh("for d in /data/data/*/cache /data/data/*/code_cache /storage/emulated/0/Android/data/*/cache; " +
                        "do [ -d \"\$d\" ] && find \"\$d\" -mindepth 1 -exec rm -rf {} + 2>/dev/null; done; echo ok", true)
                    delTree(act.cacheDir)
                }
                if (parts.contains("apk")) {
                    sh("find /storage/emulated/0 -name '*.apk' -mtime +7 -not -path '*/Android/*' -exec rm -f {} + 2>/dev/null; echo ok", true)
                }
                if (parts.contains("tmp")) {
                    sh("rm -rf /data/local/tmp/* 2>/dev/null; " +
                        "rm -rf /storage/emulated/0/.thumbnails/* /storage/emulated/0/DCIM/.thumbnails/* 2>/dev/null; echo ok", true)
                }

                var after = 0L
                if (parts.contains("cache")) after += cacheSize().first
                if (parts.contains("apk")) after += scanApks().first
                if (parts.contains("tmp")) after += tmpSize()

                o.put("busy", false)
                o.put("done", true)
                o.put("freed", Math.max(0L, before - after))
                o.put("total", diskTotal())
                o.put("free", diskFree())
            } catch (e: Exception) {
                o.put("busy", false)
                o.put("done", true)
                o.put("err", "清理失败")
            }
            cleanJson = o.toString()
            cleanBusy = false
        }.start()
        return true
    }

    private fun cacheSize(): Pair<Long, Int> {
        if (!hasRoot()) {
            // Without root only the apps' own external caches can be read.
            var n = 0L
            var c = 0
            val base = File("/storage/emulated/0/Android/data")
            val kids = base.listFiles()
            if (kids != null) for (k in kids) {
                val s = dirSize(File(k, "cache"))
                if (s > 0) { n += s; c++ }
            }
            return n to c
        }
        val out = sh("du -sk /data/data/*/cache /storage/emulated/0/Android/data/*/cache 2>/dev/null", true)
        var kb = 0L
        var c = 0
        for (line in out.lineSequence()) {
            val first = line.trim().split("\t", " ").firstOrNull() ?: continue
            val v = first.toLongOrNull() ?: continue
            if (v > 0) { kb += v; c++ }
        }
        return kb * 1024 to c
    }

    private fun scanApks(): Pair<Long, Int> {
        var total = 0L
        var n = 0
        val now = System.currentTimeMillis()
        fun walk(d: File, depth: Int) {
            if (depth > 6) return
            val kids = d.listFiles() ?: return
            for (f in kids) {
                if (f.isDirectory) {
                    if (f.name == "Android" && depth == 0) continue
                    walk(f, depth + 1)
                } else if (f.name.endsWith(".apk", true)) {
                    if (now - f.lastModified() > 7L * 24 * 3600 * 1000) { total += f.length(); n++ }
                }
            }
        }
        try { walk(Environment.getExternalStorageDirectory(), 0) } catch (e: Exception) {}
        return total to n
    }

    private fun tmpSize(): Long {
        var n = 0L
        if (hasRoot()) {
            val o = sh("du -sk /data/local/tmp 2>/dev/null", true)
            n += (o.trim().split("\t", " ").firstOrNull()?.toLongOrNull() ?: 0L) * 1024
        }
        n += dirSize(File("/storage/emulated/0/.thumbnails"))
        n += dirSize(File("/storage/emulated/0/DCIM/.thumbnails"))
        n += dirSize(act.cacheDir)
        return n
    }

    private fun diskTotal(): Long = try {
        val st = StatFs(Environment.getDataDirectory().path)
        st.blockCountLong * st.blockSizeLong
    } catch (e: Exception) { 0L }

    private fun diskFree(): Long = try {
        val st = StatFs(Environment.getDataDirectory().path)
        st.availableBlocksLong * st.blockSizeLong
    } catch (e: Exception) { 0L }

    // ------------------------------------------------------------------ power

    private var lastPoke = System.currentTimeMillis()
    private var countdownLeft = 0
    private var countdownTick: Runnable? = null
    private var dailyFiredDay = -1

    /** The page tells us someone pressed something. */
    @JavascriptInterface
    fun poke() {
        lastPoke = System.currentTimeMillis()
    }

    @JavascriptInterface
    fun powerGet(): String {
        val o = JSONObject()
        o.put("idle", prefs.getInt("p_idle", 0))
        o.put("daily", prefs.getBoolean("p_daily", false))
        o.put("when", prefs.getInt("p_when", 23 * 60))
        o.put("nap", prefs.getBoolean("p_nap", false))
        o.put("pending", countdownLeft)
        o.put("root", hasRoot())
        return o.toString()
    }

    @JavascriptInterface
    fun powerSet(json: String): Boolean {
        return try {
            val o = JSONObject(json)
            val e = prefs.edit()
            if (o.has("idle")) e.putInt("p_idle", o.optInt("idle", 0))
            if (o.has("daily")) e.putBoolean("p_daily", o.optBoolean("daily", false))
            if (o.has("when")) e.putInt("p_when", o.optInt("when", 23 * 60))
            if (o.has("nap")) e.putBoolean("p_nap", o.optBoolean("nap", false))
            e.apply()
            if (o.has("idle")) lastPoke = System.currentTimeMillis()
            startPowerWatch()
            true
        } catch (e: Exception) { false }
    }

    @JavascriptInterface
    fun powerCancel(): Boolean {
        countdownTick?.let { ui.removeCallbacks(it) }
        countdownTick = null
        countdownLeft = 0
        lastPoke = System.currentTimeMillis()
        push("window.tv && tv.pdone && tv.pdone()")
        return true
    }

    @JavascriptInterface
    fun powerOffNow(): Boolean {
        fire()
        return true
    }

    private var watching = false

    private fun startPowerWatch() {
        if (watching) return
        watching = true
        val r = object : Runnable {
            override fun run() {
                try { powerTick() } catch (e: Exception) {}
                ui.postDelayed(this, 20000)
            }
        }
        ui.postDelayed(r, 20000)
    }

    private fun powerTick() {
        if (countdownLeft > 0) return
        val now = System.currentTimeMillis()
        val idle = prefs.getInt("p_idle", 0)
        if (!homeInFront()) {
            // Watching something else: that time is not idle, it is use.
            lastPoke = now
        } else if (idle > 0 && now - lastPoke >= idle * 60000L) {
            startCountdown(60)
            return
        }
        if (prefs.getBoolean("p_daily", false)) {
            val c = Calendar.getInstance()
            val m = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
            val day = c.get(Calendar.DAY_OF_YEAR)
            if (m == prefs.getInt("p_when", 23 * 60) && dailyFiredDay != day) {
                dailyFiredDay = day
                startCountdown(60)
            }
        }
    }

    private fun homeInFront(): Boolean {
        return try {
            if (!act.hasWindowFocus()) return false
            val am = act.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val procs = am.runningAppProcesses ?: return true
            for (p in procs) {
                if (p.processName == act.packageName) {
                    return p.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                }
            }
            true
        } catch (e: Exception) { true }
    }

    private fun startCountdown(seconds: Int) {
        if (countdownLeft > 0) return
        countdownLeft = seconds
        push("window.tv && tv.pcount && tv.pcount(" + seconds + ")")
        val r = object : Runnable {
            override fun run() {
                if (countdownLeft <= 0) return
                countdownLeft--
                if (countdownLeft <= 0) {
                    countdownLeft = 0
                    countdownTick = null
                    fire()
                    return
                }
                push("window.tv && tv.pcount && tv.pcount(" + countdownLeft + ")")
                ui.postDelayed(this, 1000)
            }
        }
        countdownTick = r
        ui.postDelayed(r, 1000)
    }

    private fun fire() {
        countdownTick?.let { ui.removeCallbacks(it) }
        countdownTick = null
        countdownLeft = 0
        lastPoke = System.currentTimeMillis()
        push("window.tv && tv.pdone && tv.pdone()")
        if (prefs.getBoolean("p_nap", false)) { sleepScreen(); return }
        if (shutdown()) return
        sleepScreen()
    }

    private fun sleepScreen(): Boolean {
        return try {
            val pwm = act.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val m = Class.forName("android.os.PowerManager").getMethod("goToSleep", java.lang.Long.TYPE)
            m.invoke(pwm, android.os.SystemClock.uptimeMillis())
            true
        } catch (e: Throwable) { false }
    }

    private fun shutdown(): Boolean {
        // 1. PowerManager.reboot("shutdown"): REBOOT is a privileged permission, this is a priv-app.
        try {
            val pwm = act.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pwm.reboot("shutdown")
            return true
        } catch (e: Throwable) {}
        // 2. root
        try {
            sh("reboot -p", true)
            Thread.sleep(2500)
        } catch (e: Exception) {}
        // 3. Still here: the box refused to power off. Do not leave a machine nobody can switch off.
        return false
    }
}

fun mimeOfName(name: String): String {
    val e = name.substringAfterLast('.', "").lowercase(Locale.US)
    return when (e) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "avi" -> "video/x-msvideo"
        "ts", "m2ts" -> "video/mp2t"
        "mov" -> "video/quicktime"
        "wmv" -> "video/x-ms-wmv"
        "flv" -> "video/x-flv"
        "3gp" -> "video/3gpp"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "aac", "m4a" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "ape" -> "audio/x-ape"
        "apk" -> "application/vnd.android.package-archive"
        "txt", "log", "md" -> "text/plain"
        "pdf" -> "application/pdf"
        "zip" -> "application/zip"
        else -> "*/*"
    }
}

/**
 * Hands one file to another app on Android 7, where a file:// address is refused.
 * Only files under the shared storage and this app's own folders are served.
 */
class QFileProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "app.quiddre.tv.files"
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = mimeOfName(Uri.decode(uri.lastPathSegment ?: ""))

    private fun resolve(uri: Uri): File {
        val raw = Uri.decode(uri.lastPathSegment ?: "")
        val f = File(raw)
        val path = try { f.canonicalPath } catch (e: Exception) { f.absolutePath }
        val ok = path.startsWith("/storage/") || path.startsWith("/mnt/") || path.startsWith("/sdcard/") ||
            path.startsWith((context?.cacheDir?.absolutePath ?: "/none/"))
        if (!ok) throw SecurityException("not served")
        if (!f.isFile) throw FileNotFoundException(path)
        return f
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        ParcelFileDescriptor.open(resolve(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
}
