package com.kajal.multisession

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import org.json.JSONObject
import androidx.core.content.FileProvider
import androidx.webkit.ProfileStore
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

class MainActivity : Activity() {

    companion object {
        const val HOME = "about:home"
        const val START_ASSET = "file:///android_asset/start.html"
        const val ERROR_ASSET = "file:///android_asset/error.html"
        const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36"
        const val AUTH = "com.kajal.browser.files"
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }

    private lateinit var store: Store
    private lateinit var pal: Palette
    private val sessions = mutableListOf<Session>()
    private val tabs = mutableListOf<TabState>()
    private val bookmarks = mutableListOf<Bookmark>()
    private val history = mutableListOf<HistoryItem>()
    private var activeId = ""
    private var supported = false

    private lateinit var tabStrip: LinearLayout
    private lateinit var tabScroll: HorizontalScrollView
    private lateinit var addressBox: EditText
    private lateinit var lockIcon: ImageView
    private lateinit var starIcon: ImageView
    private lateinit var reloadIcon: ImageView
    private lateinit var progress: ProgressBar
    private lateinit var content: FrameLayout
    private lateinit var findBar: LinearLayout
    private lateinit var findInput: EditText
    private lateinit var backBtn: ImageView
    private lateinit var fwdBtn: ImageView
    private lateinit var tabCount: TextView

    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var customView: View? = null
    private var customCb: WebChromeClient.CustomViewCallback? = null
    private var pendingPerm: PermissionRequest? = null
    private var cameraFile: File? = null
    private val bridgeScript: String by lazy {
        assets.open("bridge.js").bufferedReader().use { it.readText() }
    }

    private val dialogTheme: Int
        get() = if (pal.dark) android.R.style.Theme_DeviceDefault_Dialog_Alert
        else android.R.style.Theme_DeviceDefault_Light_Dialog_Alert

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        try {
            File(cacheDir, "uploads").deleteRecursively()
            File(cacheDir, "dl").deleteRecursively()
        } catch (e: Exception) {
        }
        supported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val dark = when (store.theme) {
            1 -> false
            2 -> true
            else -> night
        }
        pal = Palette(dark)

        sessions.addAll(store.loadSessions())
        tabs.addAll(store.loadTabs().filter { t -> sessions.any { it.id == t.sessionId } })
        bookmarks.addAll(store.loadBookmarks())
        history.addAll(store.loadHistory())

        buildUi()

        if (!supported) {
            AlertDialog.Builder(this, dialogTheme)
                .setTitle("Update required")
                .setMessage("Your Android System WebView is outdated, so tabs cannot keep separate logins. Please update \"Android System WebView\" and \"Chrome\" from the Play Store.")
                .setPositiveButton("OK", null)
                .show()
        }

        activeId = store.activeTab
        if (tabs.isEmpty()) {
            val s = if (sessions.isEmpty()) newSession() else sessions[0]
            openTab(s.id)
        } else {
            selectTab(if (tabs.any { it.id == activeId }) activeId else tabs[0].id)
        }
        if (savedInstanceState == null) handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        val data = i?.data ?: return
        if (i.action == Intent.ACTION_VIEW) {
            val sid = activeTab()?.sessionId ?: newSession().id
            openTab(sid, data.toString())
        }
    }

    override fun onPause() {
        super.onPause()
        saveTabs()
    }

    override fun onDestroy() {
        for (t in tabs) {
            t.web?.destroy()
            t.web = null
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        if (findBar.visibility == View.VISIBLE) {
            closeFind()
            return
        }
        val w = activeWeb()
        if (w != null && w.canGoBack()) w.goBack() else super.onBackPressed()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 1) {
            val cb = fileCb
            fileCb = null
            if (cb == null) return
            val uris = ArrayList<Uri>()
            if (resultCode == RESULT_OK) {
                val clip = data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        val u = clip.getItemAt(i).uri
                        if (u != null) uris.add(u)
                    }
                }
                val single = data?.data
                if (single != null && !uris.contains(single)) uris.add(single)
                val cf = cameraFile
                if (uris.isEmpty() && cf != null && cf.exists() && cf.length() > 0) uris.add(Uri.fromFile(cf))
            }
            if (uris.isEmpty()) {
                cb.onReceiveValue(null)
                return
            }
            // Copy the picked files into the app cache so the website can read them later.
            Thread {
                val out = ArrayList<Uri>()
                for (u in uris) out.add(stabilizeUpload(u))
                runOnUiThread { cb.onReceiveValue(out.toTypedArray()) }
            }.start()
        } else {
            super.onActivityResult(requestCode, resultCode, data)
        }
    }

    private fun stabilizeUpload(u: Uri): Uri {
        if (u.scheme == "file") return u
        try {
            var name = "upload"
            val c = contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            if (c != null) {
                c.use {
                    if (it.moveToFirst()) {
                        val n = it.getString(0)
                        if (!n.isNullOrBlank()) name = n
                    }
                }
            }
            name = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
            if (!name.contains(".")) {
                val mt = contentResolver.getType(u)
                val ext = if (mt != null) MimeTypeMap.getSingleton().getExtensionFromMimeType(mt) else null
                if (ext != null) name = name + "." + ext
            }
            val dir = File(File(cacheDir, "uploads"), System.currentTimeMillis().toString() + "_" + (Math.random() * 100000).toInt())
            dir.mkdirs()
            val f = File(dir, name)
            val input = contentResolver.openInputStream(u)
            if (input != null) {
                input.use { ins -> FileOutputStream(f).use { o -> ins.copyTo(o) } }
            }
            if (f.exists() && f.length() > 0) return Uri.fromFile(f)
        } catch (e: Exception) {
        }
        return u
    }

    private fun launchChooser(params: WebChromeClient.FileChooserParams): Boolean {
        val mimes = ArrayList<String>()
        for (a in params.acceptTypes) {
            for (tok in a.split(",")) {
                val t = tok.trim()
                if (t.isEmpty()) continue
                if (t.startsWith(".")) {
                    val m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(t.substring(1).lowercase())
                    if (m != null && !mimes.contains(m)) mimes.add(m)
                } else if (!mimes.contains(t)) {
                    mimes.add(t)
                }
            }
        }
        val pick = Intent(Intent.ACTION_GET_CONTENT)
        pick.addCategory(Intent.CATEGORY_OPENABLE)
        pick.type = if (mimes.size == 1) mimes[0] else "*/*"
        if (mimes.size > 1) pick.putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
        if (params.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE) {
            pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        val chooser = Intent.createChooser(pick, "Choose file")
        val wantsImage = mimes.isEmpty() || mimes.any { it.startsWith("image") || it == "*/*" }
        cameraFile = null
        if (wantsImage && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try {
                val dir = File(cacheDir, "uploads")
                dir.mkdirs()
                val f = File(dir, "photo_" + System.currentTimeMillis() + ".jpg")
                val cam = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                cam.putExtra(MediaStore.EXTRA_OUTPUT, FileProvider.getUriForFile(this, AUTH, f))
                cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cam))
                cameraFile = f
            } catch (e: Exception) {
                cameraFile = null
            }
        }
        return try {
            startActivityForResult(chooser, 1)
            true
        } catch (e: Exception) {
            false
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (requestCode == 2) {
            val req = pendingPerm
            pendingPerm = null
            if (req != null) {
                val ok = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
                if (ok) req.grant(req.resources) else req.deny()
            }
        } else if (requestCode == 3) {
            toast("Permission updated. Please try the download again.")
        }
    }

    // ------------------------------------------------------------------ small helpers

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun lp(w: Int, h: Int, weight: Float = 0f): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight)

    private fun toast(m: String) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
    }

    private fun textView(text: String, size: Float, color: Int, bold: Boolean): TextView {
        val t = TextView(this)
        t.text = text
        t.textSize = size
        t.setTextColor(color)
        if (bold) t.setTypeface(t.typeface, Typeface.BOLD)
        return t
    }

    private fun iconView(res: Int, tint: Int): ImageView {
        val v = ImageView(this)
        v.setImageResource(res)
        v.setColorFilter(tint)
        v.scaleType = ImageView.ScaleType.CENTER_INSIDE
        return v
    }

    private fun applyRipple(v: View, borderless: Boolean) {
        val tv = TypedValue()
        val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless
        else android.R.attr.selectableItemBackground
        if (theme.resolveAttribute(attr, tv, true)) v.setBackgroundResource(tv.resourceId)
    }

    private fun hideKeyboard(v: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(v.windowToken, 0)
    }

    private fun pretty(u: String): String {
        var s = u.removePrefix("https://").removePrefix("http://").removePrefix("www.")
        if (s.endsWith("/")) s = s.dropLast(1)
        return s
    }

    private fun isRealUrl(u: String): Boolean = u.startsWith("http://") || u.startsWith("https://")

    private fun startUrl(): String =
        START_ASSET + "#" + (if (pal.dark) "dark" else "light") + "|" + store.engine

    private fun confirm(title: String, msg: String, okLabel: String, onOk: () -> Unit) {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton(okLabel) { _, _ -> onOk() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun applySystemUi(fullscreen: Boolean) {
        var f = 0
        if (fullscreen) {
            f = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        } else if (!pal.dark) {
            f = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        }
        window.decorView.systemUiVisibility = f
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi() {
        window.statusBarColor = pal.surface
        window.navigationBarColor = pal.surface
        applySystemUi(false)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(pal.bg)

        // --- top: tab strip + address bar
        val top = LinearLayout(this)
        top.orientation = LinearLayout.VERTICAL
        top.setBackgroundColor(pal.surface)

        tabScroll = HorizontalScrollView(this)
        tabScroll.isHorizontalScrollBarEnabled = false
        tabScroll.overScrollMode = View.OVER_SCROLL_NEVER
        tabStrip = LinearLayout(this)
        tabStrip.orientation = LinearLayout.HORIZONTAL
        tabStrip.gravity = Gravity.CENTER_VERTICAL
        tabStrip.setPadding(dp(8), dp(8), dp(8), dp(4))
        tabScroll.addView(tabStrip)
        top.addView(tabScroll, lp(MATCH, WRAP))

        val row = LinearLayout(this)
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(10), dp(4), dp(10), dp(10))

        val pill = LinearLayout(this)
        pill.orientation = LinearLayout.HORIZONTAL
        pill.gravity = Gravity.CENTER_VERTICAL
        pill.background = rounded(pal.surface2, dp(24).toFloat())
        pill.setPadding(dp(14), 0, dp(4), 0)

        lockIcon = iconView(R.drawable.ic_search, pal.dim)
        pill.addView(lockIcon, lp(dp(18), dp(18)))

        addressBox = EditText(this)
        addressBox.setBackgroundColor(Color.TRANSPARENT)
        addressBox.setTextColor(pal.text)
        addressBox.setHintTextColor(pal.dim)
        addressBox.hint = "Search or enter address"
        addressBox.textSize = 15f
        addressBox.setSingleLine(true)
        addressBox.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        addressBox.imeOptions = EditorInfo.IME_ACTION_GO
        addressBox.setSelectAllOnFocus(true)
        addressBox.setPadding(dp(10), 0, dp(6), 0)
        addressBox.setOnEditorActionListener { v, _, _ ->
            navigate(v.text.toString())
            hideKeyboard(v)
            v.clearFocus()
            true
        }
        addressBox.setOnFocusChangeListener { _, has ->
            val t = activeTab()
            if (has && t != null) {
                addressBox.setText(if (t.url == HOME) "" else t.url)
                addressBox.selectAll()
            } else {
                updateAddress()
            }
        }
        pill.addView(addressBox, lp(0, MATCH, 1f))

        starIcon = iconView(R.drawable.ic_star, pal.icon)
        starIcon.setPadding(dp(9), dp(9), dp(9), dp(9))
        applyRipple(starIcon, true)
        starIcon.setOnClickListener { toggleBookmark() }
        pill.addView(starIcon, lp(dp(40), dp(40)))

        reloadIcon = iconView(R.drawable.ic_refresh, pal.icon)
        reloadIcon.setPadding(dp(9), dp(9), dp(9), dp(9))
        applyRipple(reloadIcon, true)
        reloadIcon.setOnClickListener {
            val t = activeTab()
            val w = t?.web
            if (t != null && w != null) {
                if (t.loading) w.stopLoading() else w.reload()
            }
        }
        pill.addView(reloadIcon, lp(dp(40), dp(40)))

        row.addView(pill, lp(MATCH, dp(44)))
        top.addView(row, lp(MATCH, WRAP))
        root.addView(top, lp(MATCH, WRAP))

        // --- progress
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
        progress.max = 100
        progress.isIndeterminate = false
        progress.progressTintList = ColorStateList.valueOf(pal.accent)
        progress.progressBackgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        progress.visibility = View.INVISIBLE
        root.addView(progress, lp(MATCH, dp(3)))

        // --- web content
        content = FrameLayout(this)
        root.addView(content, lp(MATCH, 0, 1f))

        // --- find in page bar
        findBar = LinearLayout(this)
        findBar.orientation = LinearLayout.HORIZONTAL
        findBar.gravity = Gravity.CENTER_VERTICAL
        findBar.setBackgroundColor(pal.surface)
        findBar.setPadding(dp(12), dp(4), dp(4), dp(4))
        findBar.visibility = View.GONE
        findInput = EditText(this)
        findInput.setBackgroundColor(Color.TRANSPARENT)
        findInput.setTextColor(pal.text)
        findInput.setHintTextColor(pal.dim)
        findInput.hint = "Find in page"
        findInput.textSize = 15f
        findInput.setSingleLine(true)
        findInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = s?.toString() ?: ""
                val w = activeWeb()
                if (w != null) {
                    if (q.isEmpty()) w.clearMatches() else w.findAllAsync(q)
                }
            }
        })
        findBar.addView(findInput, lp(0, dp(44), 1f))
        val fPrev = iconView(R.drawable.ic_up, pal.icon)
        fPrev.setPadding(dp(10), dp(10), dp(10), dp(10))
        applyRipple(fPrev, true)
        fPrev.setOnClickListener { activeWeb()?.findNext(false) }
        findBar.addView(fPrev, lp(dp(44), dp(44)))
        val fNext = iconView(R.drawable.ic_down, pal.icon)
        fNext.setPadding(dp(10), dp(10), dp(10), dp(10))
        applyRipple(fNext, true)
        fNext.setOnClickListener { activeWeb()?.findNext(true) }
        findBar.addView(fNext, lp(dp(44), dp(44)))
        val fClose = iconView(R.drawable.ic_close, pal.icon)
        fClose.setPadding(dp(10), dp(10), dp(10), dp(10))
        applyRipple(fClose, true)
        fClose.setOnClickListener { closeFind() }
        findBar.addView(fClose, lp(dp(44), dp(44)))
        root.addView(findBar, lp(MATCH, WRAP))

        // --- bottom navigation
        val line = View(this)
        line.setBackgroundColor(pal.divider)
        root.addView(line, lp(MATCH, 1))

        val bottom = LinearLayout(this)
        bottom.orientation = LinearLayout.HORIZONTAL
        bottom.setBackgroundColor(pal.surface)

        backBtn = iconView(R.drawable.ic_back, pal.icon)
        backBtn.setPadding(0, dp(15), 0, dp(15))
        applyRipple(backBtn, false)
        backBtn.setOnClickListener {
            val w = activeWeb()
            if (w != null && w.canGoBack()) w.goBack()
        }
        bottom.addView(backBtn, lp(0, dp(54), 1f))

        fwdBtn = iconView(R.drawable.ic_forward, pal.icon)
        fwdBtn.setPadding(0, dp(15), 0, dp(15))
        applyRipple(fwdBtn, false)
        fwdBtn.setOnClickListener {
            val w = activeWeb()
            if (w != null && w.canGoForward()) w.goForward()
        }
        bottom.addView(fwdBtn, lp(0, dp(54), 1f))

        val homeBtn = iconView(R.drawable.ic_home, pal.icon)
        homeBtn.setPadding(0, dp(15), 0, dp(15))
        applyRipple(homeBtn, false)
        homeBtn.setOnClickListener { activeWeb()?.loadUrl(startUrl()) }
        bottom.addView(homeBtn, lp(0, dp(54), 1f))

        val tabsWrap = LinearLayout(this)
        tabsWrap.gravity = Gravity.CENTER
        applyRipple(tabsWrap, false)
        tabCount = textView("1", 12f, pal.icon, true)
        tabCount.gravity = Gravity.CENTER
        tabCount.background = rounded(Color.TRANSPARENT, dp(7).toFloat(), pal.icon, dp(2))
        tabsWrap.addView(tabCount, lp(dp(24), dp(24)))
        tabsWrap.setOnClickListener { showTabs() }
        bottom.addView(tabsWrap, lp(0, dp(54), 1f))

        val menuBtn = iconView(R.drawable.ic_menu, pal.icon)
        menuBtn.setPadding(0, dp(15), 0, dp(15))
        applyRipple(menuBtn, false)
        menuBtn.setOnClickListener { showMenu() }
        bottom.addView(menuBtn, lp(0, dp(54), 1f))

        root.addView(bottom, lp(MATCH, WRAP))
        setContentView(root)
    }

    // ------------------------------------------------------------------ sessions & tabs

    private fun activeTab(): TabState? = tabs.firstOrNull { it.id == activeId }

    private fun activeWeb(): WebView? = activeTab()?.web

    private fun sessionOf(t: TabState): Session =
        sessions.firstOrNull { it.id == t.sessionId } ?: Session("0", "Session", pal.accent)

    private fun newSession(): Session {
        val seq = store.nextSeq()
        val s = Session(store.nextId(), "Session $seq", SessionColors.all[(seq - 1) % SessionColors.all.size])
        sessions.add(s)
        store.saveSessions(sessions)
        return s
    }

    private fun openTab(sessionId: String, url: String = HOME): TabState {
        val t = TabState(store.nextId(), sessionId, url, "")
        tabs.add(t)
        selectTab(t.id)
        return t
    }

    private fun newIsolatedTab() {
        val s = newSession()
        openTab(s.id)
    }

    private fun saveTabs() {
        store.saveTabs(tabs)
        store.activeTab = activeId
    }

    private fun saveSessions() {
        store.saveSessions(sessions)
    }

    private fun selectTab(id: String) {
        val t = tabs.firstOrNull { it.id == id } ?: return
        activeId = id
        content.removeAllViews()
        val w = ensureWeb(t)
        (w.parent as? ViewGroup)?.removeView(w)
        content.addView(w, FrameLayout.LayoutParams(MATCH, MATCH))
        addressBox.clearFocus()
        renderTabs()
        updateChrome()
        saveTabs()
    }

    private fun closeTab(t: TabState) {
        val idx = tabs.indexOf(t)
        val w = t.web
        if (w != null) {
            content.removeView(w)
            w.destroy()
        }
        t.web = null
        tabs.remove(t)
        if (tabs.isEmpty()) {
            openTab(t.sessionId)
            return
        }
        if (activeId == t.id) {
            selectTab(tabs[minOf(idx, tabs.size - 1)].id)
        } else {
            renderTabs()
            updateChrome()
            saveTabs()
        }
    }

    private fun deleteSession(s: Session) {
        for (t in tabs.filter { it.sessionId == s.id }) {
            val w = t.web
            if (w != null) {
                content.removeView(w)
                w.destroy()
            }
            t.web = null
            tabs.remove(t)
        }
        wipeProfile(s.id, true)
        sessions.remove(s)
        saveSessions()
        if (tabs.isEmpty()) {
            val ns = newSession()
            openTab(ns.id)
        } else if (tabs.none { it.id == activeId }) {
            selectTab(tabs[0].id)
        } else {
            renderTabs()
            updateChrome()
        }
        saveTabs()
    }

    private fun wipeProfile(sid: String, delete: Boolean) {
        if (!supported) {
            CookieManager.getInstance().removeAllCookies(null)
            return
        }
        try {
            val ps = ProfileStore.getInstance()
            val p = ps.getProfile("s$sid")
            if (p != null) {
                p.cookieManager.removeAllCookies(null)
                p.webStorage.deleteAllData()
            }
            if (delete) ps.deleteProfile("s$sid")
        } catch (e: Exception) {
        }
    }

    private fun clearSessionData(s: Session) {
        wipeProfile(s.id, false)
        for (t in tabs.filter { it.sessionId == s.id }) {
            val w = t.web
            if (w != null) {
                w.clearCache(true)
                w.clearHistory()
                w.reload()
            }
        }
        toast("Session data cleared")
    }

    private fun renderTabs() {
        tabStrip.removeAllViews()
        var activeChip: View? = null
        for (t in tabs) {
            val s = sessionOf(t)
            val isActive = t.id == activeId
            val chip = LinearLayout(this)
            chip.orientation = LinearLayout.HORIZONTAL
            chip.gravity = Gravity.CENTER_VERTICAL
            chip.setPadding(dp(12), dp(6), dp(6), dp(6))
            chip.background = rounded(
                if (isActive) pal.surface2 else Color.TRANSPARENT,
                dp(16).toFloat(),
                if (isActive) s.color else pal.divider,
                dp(1)
            )
            val dot = View(this)
            dot.background = oval(s.color)
            val dp1 = lp(dp(10), dp(10))
            dp1.rightMargin = dp(8)
            chip.addView(dot, dp1)

            val col = LinearLayout(this)
            col.orientation = LinearLayout.VERTICAL
            val nameTv = textView(s.name, 12f, pal.text, true)
            nameTv.setSingleLine(true)
            nameTv.ellipsize = TextUtils.TruncateAt.END
            nameTv.maxWidth = dp(110)
            col.addView(nameTv, lp(WRAP, WRAP))
            val titleText = if (t.title.isNotBlank()) t.title else if (t.url == HOME) "New Tab" else pretty(t.url)
            val titleTv = textView(titleText, 10f, pal.dim, false)
            titleTv.setSingleLine(true)
            titleTv.ellipsize = TextUtils.TruncateAt.END
            titleTv.maxWidth = dp(110)
            col.addView(titleTv, lp(WRAP, WRAP))
            chip.addView(col, lp(WRAP, WRAP))

            val x = iconView(R.drawable.ic_close, pal.dim)
            x.setPadding(dp(5), dp(5), dp(5), dp(5))
            applyRipple(x, true)
            x.setOnClickListener { closeTab(t) }
            val xp = lp(dp(24), dp(24))
            xp.leftMargin = dp(4)
            chip.addView(x, xp)

            chip.setOnClickListener { selectTab(t.id) }
            chip.setOnLongClickListener {
                showSessionOptions(s)
                true
            }
            val cp = lp(WRAP, WRAP)
            cp.rightMargin = dp(6)
            tabStrip.addView(chip, cp)
            if (isActive) activeChip = chip
        }
        val plus = iconView(R.drawable.ic_add, pal.icon)
        plus.setPadding(dp(8), dp(8), dp(8), dp(8))
        plus.background = oval(pal.surface2)
        plus.setOnClickListener { newIsolatedTab() }
        tabStrip.addView(plus, lp(dp(38), dp(38)))
        val chipToShow = activeChip
        if (chipToShow != null) {
            tabScroll.post { tabScroll.smoothScrollTo(maxOf(0, chipToShow.left - dp(24)), 0) }
        }
        tabCount.text = tabs.size.toString()
    }

    // ------------------------------------------------------------------ chrome state

    private fun updateAddress() {
        val t = activeTab() ?: return
        if (!addressBox.hasFocus()) {
            val shown = if (t.url == HOME) "" else pretty(t.url)
            if (addressBox.text.toString() != shown) addressBox.setText(shown)
        }
        if (t.url == HOME) {
            lockIcon.setImageResource(R.drawable.ic_search)
            lockIcon.setColorFilter(pal.dim)
        } else if (t.url.startsWith("https://")) {
            lockIcon.setImageResource(R.drawable.ic_lock)
            lockIcon.setColorFilter(pal.good)
        } else {
            lockIcon.setImageResource(R.drawable.ic_lock)
            lockIcon.setColorFilter(pal.warn)
        }
    }

    private fun updateChrome() {
        val t = activeTab() ?: return
        updateAddress()
        val w = t.web
        backBtn.alpha = if (w != null && w.canGoBack()) 1f else 0.35f
        fwdBtn.alpha = if (w != null && w.canGoForward()) 1f else 0.35f
        val marked = isBookmarked(t.url)
        starIcon.setImageResource(if (marked) R.drawable.ic_star_fill else R.drawable.ic_star)
        starIcon.setColorFilter(if (marked) pal.accent else pal.icon)
        reloadIcon.setImageResource(if (t.loading) R.drawable.ic_close else R.drawable.ic_refresh)
        progress.visibility = if (t.loading) View.VISIBLE else View.INVISIBLE
        tabCount.text = tabs.size.toString()
    }

    // ------------------------------------------------------------------ navigation

    private fun toUrl(input: String): String {
        val t = input.trim()
        if (t.isEmpty()) return startUrl()
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(t)) return t
        if (t.startsWith("about:") || t.startsWith("file:")) return t
        if (!t.contains(" ")) {
            if (Regex("^\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?(/.*)?$").containsMatchIn(t) || t.startsWith("localhost")) {
                return "http://$t"
            }
            if (Regex("\\.[a-zA-Z]{2,}").containsMatchIn(t)) return "https://$t"
        }
        return searchBase() + Uri.encode(t)
    }

    private fun searchBase(): String {
        return when (store.engine) {
            1 -> "https://duckduckgo.com/?q="
            2 -> "https://www.bing.com/search?q="
            3 -> "https://search.brave.com/search?q="
            else -> "https://www.google.com/search?q="
        }
    }

    private fun navigate(input: String) {
        val w = activeWeb() ?: return
        w.loadUrl(toUrl(input))
    }

    // ------------------------------------------------------------------ web views

    private fun cookieManagerFor(tab: TabState): CookieManager {
        if (supported) {
            try {
                return ProfileStore.getInstance().getOrCreateProfile("s" + tab.sessionId).cookieManager
            } catch (e: Exception) {
            }
        }
        return CookieManager.getInstance()
    }

    private fun applyMode(tab: TabState, w: WebView) {
        val s = w.settings
        if (tab.desktop) {
            s.userAgentString = DESKTOP_UA
            s.useWideViewPort = true
            s.loadWithOverviewMode = true
        } else {
            s.userAgentString = WebSettings.getDefaultUserAgent(this).replace("; wv", "")
            s.useWideViewPort = true
            s.loadWithOverviewMode = false
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(s, store.forceDark)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWeb(tab: TabState): WebView {
        val existing = tab.web
        if (existing != null) return existing
        val w = WebView(this)
        // Each session gets its own profile = its own cookies, logins and storage.
        if (supported) WebViewCompat.setProfile(w, "s" + tab.sessionId)
        w.setBackgroundColor(pal.bg)

        val s = w.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = true
        s.setSupportMultipleWindows(false)
        s.setSupportZoom(true)
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.allowFileAccess = false
        s.allowContentAccess = true
        s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        applyMode(tab, w)

        val cm = cookieManagerFor(tab)
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(w, true)

        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                view?.evaluateJavascript(bridgeScript, null)
                tab.loading = true
                if (tab.id == activeId) updateChrome()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                view?.evaluateJavascript(bridgeScript, null)
                tab.loading = false
                val u = url ?: ""
                if (isRealUrl(u)) {
                    tab.title = view?.title ?: ""
                    addHistory(tab.title, u)
                } else if (u.startsWith(START_ASSET)) {
                    tab.title = ""
                }
                if (tab.id == activeId) updateChrome()
                renderTabs()
                saveTabs()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                val u = url ?: return
                if (u.startsWith(START_ASSET)) {
                    tab.url = HOME
                } else if (isRealUrl(u)) {
                    tab.url = u
                }
                if (tab.id == activeId) updateChrome()
                saveTabs()
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url ?: return false
                val scheme = u.scheme ?: return false
                if (scheme == "blob") {
                    view?.evaluateJavascript("window.__kajalSaveBlob && window.__kajalSaveBlob(" + JSONObject.quote(u.toString()) + ", null)", null)
                    return true
                }
                if (scheme == "http" || scheme == "https" || scheme == "file" || scheme == "about" ||
                    scheme == "data" || scheme == "javascript"
                ) {
                    return false
                }
                try {
                    if (scheme == "intent") {
                        val i = Intent.parseUri(u.toString(), Intent.URI_INTENT_SCHEME)
                        startActivity(i)
                    } else {
                        startActivity(Intent(Intent.ACTION_VIEW, u))
                    }
                } catch (e: Exception) {
                    toast("No app found to open this link")
                }
                return true
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (view == null || request == null || error == null) return
                if (!request.isForMainFrame) return
                val code = error.errorCode
                if (code == WebViewClient.ERROR_HOST_LOOKUP || code == WebViewClient.ERROR_CONNECT ||
                    code == WebViewClient.ERROR_TIMEOUT || code == WebViewClient.ERROR_IO
                ) {
                    val failing = request.url.toString()
                    view.loadUrl(ERROR_ASSET + "#" + Uri.encode(failing) + "|" + Uri.encode(error.description.toString()))
                }
            }
        }

        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                tab.loading = newProgress < 100
                if (tab.id == activeId) {
                    progress.progress = newProgress
                    updateChrome()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val u = view?.url ?: ""
                if (title != null && isRealUrl(u)) {
                    tab.title = title
                    renderTabs()
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                if (filePathCallback == null || fileChooserParams == null) return false
                fileCb?.onReceiveValue(null)
                fileCb = filePathCallback
                val ok = launchChooser(fileChooserParams)
                if (!ok) fileCb = null
                return ok
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                runOnUiThread { handleWebPermission(request) }
            }

            override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                if (view == null) return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customCb = callback
                (window.decorView as FrameLayout).addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
                applySystemUi(true)
            }

            override fun onHideCustomView() {
                hideCustomView()
            }
        }

        w.addJavascriptInterface(Bridge(tab), "KajalBridge")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(w, bridgeScript, setOf("*"))
        }

        w.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            if (url.startsWith("blob:") || url.startsWith("data:")) {
                val nm = if (contentDisposition.isNullOrBlank()) "null"
                else JSONObject.quote(URLUtil.guessFileName(url, contentDisposition, mimeType))
                w.evaluateJavascript("window.__kajalSaveBlob && window.__kajalSaveBlob(" + JSONObject.quote(url) + ", " + nm + ")", null)
            } else {
                startDownload(tab, url, userAgent, contentDisposition, mimeType)
            }
        }

        w.setOnLongClickListener {
            val r = w.hitTestResult
            val extra = r.extra
            val type = r.type
            var handled = false
            if (type == WebView.HitTestResult.SRC_ANCHOR_TYPE && extra != null) {
                linkMenu(tab, extra)
                handled = true
            } else if (type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) {
                resolveLink(w, extra) { linkMenu(tab, it) }
                handled = true
            } else if (type == WebView.HitTestResult.IMAGE_TYPE && extra != null) {
                imageMenu(tab, extra)
                handled = true
            }
            handled
        }

        w.loadUrl(if (tab.url == HOME || tab.url.isBlank()) startUrl() else tab.url)
        tab.web = w
        return w
    }

    private fun resolveLink(w: WebView, fallback: String?, cb: (String) -> Unit) {
        val h = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                val u = msg.data.getString("url") ?: fallback
                if (u != null) cb(u)
            }
        }
        w.requestFocusNodeHref(h.obtainMessage())
    }

    private fun hideCustomView() {
        val v = customView ?: return
        (window.decorView as FrameLayout).removeView(v)
        customView = null
        customCb?.onCustomViewHidden()
        customCb = null
        applySystemUi(false)
    }

    private fun handleWebPermission(req: PermissionRequest) {
        val need = mutableListOf<String>()
        val names = mutableListOf<String>()
        for (r in req.resources) {
            if (r == PermissionRequest.RESOURCE_AUDIO_CAPTURE) {
                need.add(Manifest.permission.RECORD_AUDIO)
                names.add("microphone")
            }
            if (r == PermissionRequest.RESOURCE_VIDEO_CAPTURE) {
                need.add(Manifest.permission.CAMERA)
                names.add("camera")
            }
        }
        if (need.isEmpty()) {
            req.deny()
            return
        }
        val host = req.origin.host ?: "This site"
        confirm("Permission request", "$host wants to use your " + names.joinToString(" and ") + ".", "Allow") {
            val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isEmpty()) {
                req.grant(req.resources)
            } else {
                pendingPerm = req
                requestPermissions(missing.toTypedArray(), 2)
            }
        }
    }

    private fun startDownload(tab: TabState, url: String?, ua: String?, cd: String?, mime: String?) {
        if (url == null || !isRealUrl(url)) {
            toast("This download type is not supported")
            return
        }
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 3)
            return
        }
        try {
            val req = DownloadManager.Request(Uri.parse(url))
            if (mime != null) req.setMimeType(mime)
            val cookies = cookieManagerFor(tab).getCookie(url)
            if (cookies != null) req.addRequestHeader("Cookie", cookies)
            if (ua != null) req.addRequestHeader("User-Agent", ua)
            val ref = tab.web?.url
            if (ref != null && isRealUrl(ref)) req.addRequestHeader("Referer", ref)
            req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, cd, mime))
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(req)
            toast("Download started. Check your notifications.")
        } catch (e: Exception) {
            toast("Download failed")
        }
    }

    // ------------------------------------------------------------------ JS bridge (copy / share / blob downloads)

    inner class Bridge(private val tab: TabState) {
        private val files = HashMap<String, File>()
        private val outs = HashMap<String, FileOutputStream>()
        private val meta = HashMap<String, Pair<String, String>>()

        @JavascriptInterface
        fun copy(text: String) {
            runOnUiThread { copyText(text) }
        }

        @JavascriptInterface
        fun share(title: String, text: String, url: String) {
            runOnUiThread {
                val msg = if (url.isNotEmpty() && !text.contains(url)) {
                    if (text.isEmpty()) url else text + "\n" + url
                } else if (text.isNotEmpty()) text else url
                val i = Intent(Intent.ACTION_SEND)
                i.type = "text/plain"
                if (title.isNotEmpty()) i.putExtra(Intent.EXTRA_SUBJECT, title)
                i.putExtra(Intent.EXTRA_TEXT, msg)
                try {
                    startActivity(Intent.createChooser(i, "Share"))
                } catch (e: Exception) {
                    toast("Cannot share")
                }
            }
        }

        @JavascriptInterface
        fun beginSave(name: String, mime: String): String {
            val id = System.currentTimeMillis().toString() + "_" + (Math.random() * 100000).toInt()
            val dir = File(cacheDir, "dl")
            dir.mkdirs()
            val f = File(dir, id)
            files[id] = f
            outs[id] = FileOutputStream(f)
            meta[id] = Pair(name, mime)
            return id
        }

        @JavascriptInterface
        fun chunk(id: String, data: String) {
            try {
                outs[id]?.write(Base64.decode(data, Base64.DEFAULT))
            } catch (e: Exception) {
            }
        }

        @JavascriptInterface
        fun finish(id: String) {
            try {
                outs[id]?.close()
            } catch (e: Exception) {
            }
            val f = files.remove(id)
            val m = meta.remove(id)
            outs.remove(id)
            if (f != null && m != null) saveDownloadedFile(f, m.first, m.second)
        }

        @JavascriptInterface
        fun fail(msg: String) {
            runOnUiThread { toast("Download failed") }
        }
    }

    private fun saveDownloadedFile(src: File, rawName: String, mime: String) {
        var name = rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (name.isBlank()) name = "download"
        if (!name.contains(".")) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            if (ext != null) name = name + "." + ext
        }
        var saved: Uri? = null
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues()
                v.put(MediaStore.Downloads.DISPLAY_NAME, name)
                v.put(MediaStore.Downloads.MIME_TYPE, mime)
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                v.put(MediaStore.Downloads.IS_PENDING, 1)
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
                if (uri != null) {
                    val o = contentResolver.openOutputStream(uri)
                    if (o != null) {
                        o.use { out -> FileInputStream(src).use { ins -> ins.copyTo(out) } }
                    }
                    val done = ContentValues()
                    done.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(uri, done, null, null)
                    saved = uri
                }
            } else {
                val dir = if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED)
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                else getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                if (dir != null) {
                    dir.mkdirs()
                    var target = File(dir, name)
                    var n = 1
                    while (target.exists()) {
                        val dot = name.lastIndexOf('.')
                        val base = if (dot > 0) name.substring(0, dot) else name
                        val ext = if (dot > 0) name.substring(dot) else ""
                        target = File(dir, base + " (" + n + ")" + ext)
                        n++
                    }
                    src.copyTo(target)
                    saved = FileProvider.getUriForFile(this, AUTH, target)
                }
            }
        } catch (e: Exception) {
            saved = null
        }
        src.delete()
        val result = saved
        runOnUiThread {
            if (result != null) showSaved(result, name, mime) else toast("Could not save the file")
        }
    }

    private fun showSaved(uri: Uri, name: String, mime: String) {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Download complete")
            .setMessage(name + "\nSaved in your Downloads folder.")
            .setPositiveButton("Open") { _, _ -> openSaved(uri, mime) }
            .setNeutralButton("Share") { _, _ -> shareSaved(uri, mime) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openSaved(uri: Uri, mime: String) {
        try {
            val i = Intent(Intent.ACTION_VIEW)
            i.setDataAndType(uri, mime)
            i.clipData = ClipData.newRawUri("file", uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(i)
        } catch (e: Exception) {
            toast("No app found to open this file")
        }
    }

    private fun shareSaved(uri: Uri, mime: String) {
        try {
            val i = Intent(Intent.ACTION_SEND)
            i.type = mime
            i.putExtra(Intent.EXTRA_STREAM, uri)
            i.clipData = ClipData.newRawUri("file", uri)
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(i, "Share file"))
        } catch (e: Exception) {
            toast("Cannot share this file")
        }
    }

    // ------------------------------------------------------------------ bookmarks & history

    private fun isBookmarked(url: String): Boolean = url != HOME && bookmarks.any { it.url == url }

    private fun toggleBookmark() {
        val t = activeTab() ?: return
        if (t.url == HOME) {
            toast("Open a page first")
            return
        }
        val existing = bookmarks.firstOrNull { it.url == t.url }
        if (existing != null) {
            bookmarks.remove(existing)
            toast("Bookmark removed")
        } else {
            bookmarks.add(0, Bookmark(if (t.title.isBlank()) pretty(t.url) else t.title, t.url))
            toast("Bookmark added")
        }
        store.saveBookmarks(bookmarks)
        updateChrome()
    }

    private fun addHistory(title: String, url: String) {
        if (history.isNotEmpty() && history[0].url == url) return
        history.add(0, HistoryItem(if (title.isBlank()) pretty(url) else title, url, System.currentTimeMillis()))
        while (history.size > 300) history.removeAt(history.size - 1)
        store.saveHistory(history)
    }

    // ------------------------------------------------------------------ find in page

    private fun openFind() {
        findBar.visibility = View.VISIBLE
        findInput.setText("")
        findInput.requestFocus()
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.showSoftInput(findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeFind() {
        activeWeb()?.clearMatches()
        hideKeyboard(findInput)
        findBar.visibility = View.GONE
    }

    // ------------------------------------------------------------------ sheets & menus

    private fun showSheet(title: String?, build: (LinearLayout, Dialog) -> Unit): Dialog {
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.background = topRounded(pal.surface, dp(24).toFloat())
        col.setPadding(dp(8), dp(10), dp(8), dp(16))

        val handle = View(this)
        handle.background = rounded(pal.divider, dp(2).toFloat())
        val hp = lp(dp(40), dp(4))
        hp.gravity = Gravity.CENTER_HORIZONTAL
        hp.bottomMargin = dp(10)
        col.addView(handle, hp)

        if (title != null) {
            val tt = textView(title, 18f, pal.text, true)
            tt.setPadding(dp(12), dp(4), dp(12), dp(10))
            col.addView(tt, lp(MATCH, WRAP))
        }
        val body = LinearLayout(this)
        body.orientation = LinearLayout.VERTICAL
        val scroll = ScrollView(this)
        scroll.addView(body)
        col.addView(scroll, lp(MATCH, WRAP))
        build(body, d)
        d.setContentView(col)
        val win = d.window
        if (win != null) {
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            win.setGravity(Gravity.BOTTOM)
            win.setLayout(MATCH, WRAP)
            win.setWindowAnimations(android.R.style.Animation_InputMethod)
        }
        d.show()
        return d
    }

    private fun sheetRow(
        res: Int,
        label: String,
        trailing: String? = null,
        tint: Int = pal.icon,
        onClick: () -> Unit
    ): View {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(dp(14), 0, dp(14), 0)
        applyRipple(r, false)
        r.addView(iconView(res, tint), lp(dp(22), dp(22)))
        val tv = textView(label, 15f, if (tint == pal.danger) pal.danger else pal.text, false)
        val tp = lp(0, WRAP, 1f)
        tp.leftMargin = dp(16)
        r.addView(tv, tp)
        if (trailing != null) r.addView(textView(trailing, 13f, pal.dim, false), lp(WRAP, WRAP))
        r.setOnClickListener { onClick() }
        r.layoutParams = lp(MATCH, dp(52))
        return r
    }

    private fun tile(res: Int, label: String, onClick: () -> Unit): View {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.VERTICAL
        c.gravity = Gravity.CENTER_HORIZONTAL
        c.setPadding(0, dp(6), 0, dp(6))
        val iv = iconView(res, pal.accent)
        iv.background = oval(pal.surface2)
        iv.setPadding(dp(13), dp(13), dp(13), dp(13))
        c.addView(iv, lp(dp(50), dp(50)))
        val tv = textView(label, 11f, pal.text, false)
        tv.gravity = Gravity.CENTER
        val tp = lp(WRAP, WRAP)
        tp.topMargin = dp(6)
        c.addView(tv, tp)
        c.setOnClickListener { onClick() }
        return c
    }

    private fun showMenu() {
        val t = activeTab() ?: return
        showSheet(null) { body, d ->
            val tiles = LinearLayout(this)
            tiles.orientation = LinearLayout.HORIZONTAL
            tiles.setPadding(0, 0, 0, dp(8))
            tiles.addView(tile(R.drawable.ic_add, "New Tab") { d.dismiss(); newIsolatedTab() }, lp(0, WRAP, 1f))
            tiles.addView(tile(R.drawable.ic_shield, "Sessions") { d.dismiss(); showSessions() }, lp(0, WRAP, 1f))
            tiles.addView(tile(R.drawable.ic_bookmark, "Bookmarks") { d.dismiss(); showBookmarks() }, lp(0, WRAP, 1f))
            tiles.addView(tile(R.drawable.ic_history, "History") { d.dismiss(); showHistory() }, lp(0, WRAP, 1f))
            tiles.addView(tile(R.drawable.ic_download, "Downloads") {
                d.dismiss()
                try {
                    startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))
                } catch (e: Exception) {
                    toast("Downloads app not found")
                }
            }, lp(0, WRAP, 1f))
            body.addView(tiles, lp(MATCH, WRAP))

            body.addView(sheetRow(R.drawable.ic_add, "New Tab in This Session") {
                d.dismiss()
                openTab(t.sessionId)
            })
            body.addView(sheetRow(R.drawable.ic_search, "Find in Page") {
                d.dismiss()
                openFind()
            })
            body.addView(sheetRow(R.drawable.ic_desktop, "Desktop Site", if (t.desktop) "On" else "Off") {
                d.dismiss()
                t.desktop = !t.desktop
                val w = t.web
                if (w != null) {
                    applyMode(t, w)
                    w.reload()
                }
                saveTabs()
            })
            body.addView(sheetRow(R.drawable.ic_share, "Share") {
                d.dismiss()
                if (t.url == HOME) {
                    toast("Open a page first")
                } else {
                    val i = Intent(Intent.ACTION_SEND)
                    i.type = "text/plain"
                    i.putExtra(Intent.EXTRA_TEXT, t.url)
                    startActivity(Intent.createChooser(i, "Share link"))
                }
            })
            body.addView(sheetRow(R.drawable.ic_copy, "Copy Link") {
                d.dismiss()
                copyText(t.url)
            })
            body.addView(sheetRow(R.drawable.ic_edit, "Session Options") {
                d.dismiss()
                showSessionOptions(sessionOf(t))
            })
            body.addView(sheetRow(R.drawable.ic_settings, "Settings") {
                d.dismiss()
                showSettings()
            })
            body.addView(sheetRow(R.drawable.ic_close, "Close Tab") {
                d.dismiss()
                closeTab(t)
            })
        }
    }

    private fun copyText(text: String) {
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("link", text))
        toast("Copied to clipboard")
    }

    private fun showTabs() {
        showSheet("Tabs (" + tabs.size + ")") { body, d ->
            for (t in tabs.toList()) {
                val s = sessionOf(t)
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(dp(14), 0, dp(6), 0)
                applyRipple(r, false)
                val dot = View(this)
                dot.background = oval(s.color)
                r.addView(dot, lp(dp(12), dp(12)))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.addView(textView(s.name, 14f, pal.text, true), lp(WRAP, WRAP))
                val sub = if (t.title.isNotBlank()) t.title else if (t.url == HOME) "New Tab" else pretty(t.url)
                val subTv = textView(sub, 12f, pal.dim, false)
                subTv.setSingleLine(true)
                subTv.ellipsize = TextUtils.TruncateAt.END
                col.addView(subTv, lp(WRAP, WRAP))
                val cp = lp(0, WRAP, 1f)
                cp.leftMargin = dp(14)
                r.addView(col, cp)
                val x = iconView(R.drawable.ic_close, pal.dim)
                x.setPadding(dp(11), dp(11), dp(11), dp(11))
                applyRipple(x, true)
                x.setOnClickListener {
                    d.dismiss()
                    closeTab(t)
                    if (tabs.size > 1) showTabs()
                }
                r.addView(x, lp(dp(44), dp(44)))
                r.setOnClickListener {
                    d.dismiss()
                    selectTab(t.id)
                }
                body.addView(r, lp(MATCH, dp(58)))
            }
            body.addView(sheetRow(R.drawable.ic_add, "New Tab") {
                d.dismiss()
                newIsolatedTab()
            })
        }
    }

    private fun showSessions() {
        showSheet("Sessions") { body, d ->
            for (s in sessions.toList()) {
                val n = tabs.count { it.sessionId == s.id }
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(dp(14), 0, dp(6), 0)
                applyRipple(r, false)
                val dot = View(this)
                dot.background = oval(s.color)
                r.addView(dot, lp(dp(12), dp(12)))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.addView(textView(s.name, 14f, pal.text, true), lp(WRAP, WRAP))
                val label = if (n == 0) "No open tabs" else if (n == 1) "1 open tab" else "$n open tabs"
                col.addView(textView(label, 12f, pal.dim, false), lp(WRAP, WRAP))
                val cp = lp(0, WRAP, 1f)
                cp.leftMargin = dp(14)
                r.addView(col, cp)
                val del = iconView(R.drawable.ic_delete, pal.dim)
                del.setPadding(dp(11), dp(11), dp(11), dp(11))
                applyRipple(del, true)
                del.setOnClickListener {
                    confirm(
                        "Delete session?",
                        "\"" + s.name + "\" will be removed together with its tabs. You will be signed out of every site in this session.",
                        "Delete"
                    ) {
                        d.dismiss()
                        deleteSession(s)
                    }
                }
                r.addView(del, lp(dp(44), dp(44)))
                r.setOnClickListener {
                    d.dismiss()
                    openTab(s.id)
                }
                body.addView(r, lp(MATCH, dp(58)))
            }
            body.addView(sheetRow(R.drawable.ic_add, "New Session") {
                d.dismiss()
                newIsolatedTab()
            })
        }
    }

    private fun showSessionOptions(s: Session) {
        showSheet(s.name) { body, d ->
            body.addView(sheetRow(R.drawable.ic_edit, "Rename Session") {
                d.dismiss()
                renameSession(s)
            })
            body.addView(sheetRow(R.drawable.ic_palette, "Change Color") {
                d.dismiss()
                pickColor(s)
            })
            body.addView(sheetRow(R.drawable.ic_add, "New Tab in This Session") {
                d.dismiss()
                openTab(s.id)
            })
            body.addView(sheetRow(R.drawable.ic_refresh, "Clear Session Data") {
                d.dismiss()
                confirm("Clear session data?", "This signs you out of every site in \"" + s.name + "\".", "Clear") {
                    clearSessionData(s)
                }
            })
            body.addView(sheetRow(R.drawable.ic_delete, "Delete Session", null, pal.danger) {
                d.dismiss()
                confirm("Delete session?", "\"" + s.name + "\" and all of its tabs will be removed.", "Delete") {
                    deleteSession(s)
                }
            })
        }
    }

    private fun renameSession(s: Session) {
        val input = EditText(this)
        input.setText(s.name)
        input.setSelection(s.name.length)
        input.setSingleLine(true)
        input.setTextColor(pal.text)
        val box = FrameLayout(this)
        box.setPadding(dp(22), dp(8), dp(22), 0)
        box.addView(input, FrameLayout.LayoutParams(MATCH, WRAP))
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Rename Session")
            .setView(box)
            .setPositiveButton("Save") { _, _ ->
                val n = input.text.toString().trim()
                if (n.isNotEmpty()) {
                    s.name = n
                    saveSessions()
                    renderTabs()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickColor(s: Session) {
        showSheet("Session Color") { body, d ->
            val row = LinearLayout(this)
            row.orientation = LinearLayout.HORIZONTAL
            row.gravity = Gravity.CENTER
            row.setPadding(0, dp(8), 0, dp(12))
            for (c in SessionColors.all) {
                val sw = View(this)
                val g = oval(c)
                if (c == s.color) g.setStroke(dp(3), pal.text)
                sw.background = g
                val p = lp(dp(30), dp(30))
                p.setMargins(dp(5), 0, dp(5), 0)
                sw.setOnClickListener {
                    s.color = c
                    saveSessions()
                    renderTabs()
                    d.dismiss()
                }
                row.addView(sw, p)
            }
            body.addView(row, lp(MATCH, WRAP))
        }
    }

    private fun showBookmarks() {
        showSheet("Bookmarks") { body, d ->
            if (bookmarks.isEmpty()) {
                val e = textView("No bookmarks yet. Tap the star in the address bar to add one.", 14f, pal.dim, false)
                e.setPadding(dp(14), dp(8), dp(14), dp(16))
                body.addView(e, lp(MATCH, WRAP))
            }
            for (b in bookmarks.toList()) {
                val r = LinearLayout(this)
                r.orientation = LinearLayout.HORIZONTAL
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(dp(14), 0, dp(6), 0)
                applyRipple(r, false)
                r.addView(iconView(R.drawable.ic_bookmark, pal.accent), lp(dp(20), dp(20)))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                val t1 = textView(b.title, 14f, pal.text, true)
                t1.setSingleLine(true)
                t1.ellipsize = TextUtils.TruncateAt.END
                val t2 = textView(pretty(b.url), 12f, pal.dim, false)
                t2.setSingleLine(true)
                t2.ellipsize = TextUtils.TruncateAt.END
                col.addView(t1, lp(WRAP, WRAP))
                col.addView(t2, lp(WRAP, WRAP))
                val cp = lp(0, WRAP, 1f)
                cp.leftMargin = dp(14)
                r.addView(col, cp)
                val del = iconView(R.drawable.ic_delete, pal.dim)
                del.setPadding(dp(11), dp(11), dp(11), dp(11))
                applyRipple(del, true)
                del.setOnClickListener {
                    bookmarks.remove(b)
                    store.saveBookmarks(bookmarks)
                    updateChrome()
                    d.dismiss()
                    showBookmarks()
                }
                r.addView(del, lp(dp(44), dp(44)))
                r.setOnClickListener {
                    d.dismiss()
                    activeWeb()?.loadUrl(b.url)
                }
                body.addView(r, lp(MATCH, dp(58)))
            }
        }
    }

    private fun showHistory() {
        showSheet("History") { body, d ->
            if (history.isEmpty()) {
                val e = textView("Your browsing history is empty.", 14f, pal.dim, false)
                e.setPadding(dp(14), dp(8), dp(14), dp(16))
                body.addView(e, lp(MATCH, WRAP))
            } else {
                body.addView(sheetRow(R.drawable.ic_delete, "Clear History", null, pal.danger) {
                    history.clear()
                    store.saveHistory(history)
                    d.dismiss()
                    toast("History cleared")
                })
            }
            for (h in history.take(100)) {
                val r = LinearLayout(this)
                r.orientation = LinearLayout.VERTICAL
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(dp(14), 0, dp(14), 0)
                applyRipple(r, false)
                val t1 = textView(h.title, 14f, pal.text, true)
                t1.setSingleLine(true)
                t1.ellipsize = TextUtils.TruncateAt.END
                val t2 = textView(pretty(h.url), 12f, pal.dim, false)
                t2.setSingleLine(true)
                t2.ellipsize = TextUtils.TruncateAt.END
                r.addView(t1, lp(MATCH, WRAP))
                r.addView(t2, lp(MATCH, WRAP))
                r.setOnClickListener {
                    d.dismiss()
                    activeWeb()?.loadUrl(h.url)
                }
                body.addView(r, lp(MATCH, dp(58)))
            }
        }
    }

    private fun showSettings() {
        val themeNames = listOf("System default", "Light", "Dark")
        showSheet("Settings") { body, d ->
            body.addView(sheetRow(R.drawable.ic_search, "Search Engine", Engines.names[store.engine]) {
                d.dismiss()
                AlertDialog.Builder(this, dialogTheme)
                    .setTitle("Search Engine")
                    .setItems(Engines.names.toTypedArray()) { _, i ->
                        store.engine = i
                        toast("Search engine: " + Engines.names[i])
                    }
                    .show()
            })
            body.addView(sheetRow(R.drawable.ic_palette, "Theme", themeNames[store.theme]) {
                d.dismiss()
                AlertDialog.Builder(this, dialogTheme)
                    .setTitle("Theme")
                    .setItems(themeNames.toTypedArray()) { _, i ->
                        store.theme = i
                        recreate()
                    }
                    .show()
            })
            body.addView(sheetRow(R.drawable.ic_desktop, "Dark Mode for Web Pages", if (store.forceDark) "On" else "Off") {
                d.dismiss()
                store.forceDark = !store.forceDark
                for (t in tabs) {
                    val w = t.web
                    if (w != null) applyMode(t, w)
                }
                toast("Dark mode for web pages: " + (if (store.forceDark) "On" else "Off"))
            })
            body.addView(sheetRow(R.drawable.ic_delete, "Clear Browsing History") {
                d.dismiss()
                history.clear()
                store.saveHistory(history)
                toast("History cleared")
            })
            body.addView(sheetRow(R.drawable.ic_shield, "About KAJAL \uD83D\uDC9D", "v2.0") {
                d.dismiss()
                toast("Every tab keeps its own login")
            })
        }
    }

    private fun linkMenu(tab: TabState, url: String) {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle(pretty(url))
            .setItems(arrayOf("Open in New Tab", "Open in New Session", "Copy Link", "Share Link")) { _, i ->
                when (i) {
                    0 -> openTab(tab.sessionId, url)
                    1 -> {
                        val s = newSession()
                        openTab(s.id, url)
                    }
                    2 -> copyText(url)
                    3 -> {
                        val share = Intent(Intent.ACTION_SEND)
                        share.type = "text/plain"
                        share.putExtra(Intent.EXTRA_TEXT, url)
                        startActivity(Intent.createChooser(share, "Share link"))
                    }
                }
            }
            .show()
    }

    private fun imageMenu(tab: TabState, url: String) {
        AlertDialog.Builder(this, dialogTheme)
            .setTitle("Image")
            .setItems(arrayOf("Download Image", "Open Image in New Tab", "Copy Image Address")) { _, i ->
                when (i) {
                    0 -> startDownload(tab, url, tab.web?.settings?.userAgentString, null, null)
                    1 -> openTab(tab.sessionId, url)
                    2 -> copyText(url)
                }
            }
            .show()
    }
}
