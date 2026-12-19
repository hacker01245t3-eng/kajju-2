package com.kajal.multisession

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject

data class Session(val id: String, var name: String, var color: Int)

class TabState(val id: String, val sessionId: String, var url: String, var title: String) {
    var web: WebView? = null
    var desktop: Boolean = false
    var loading: Boolean = false
}

data class Bookmark(val title: String, val url: String)
data class HistoryItem(val title: String, val url: String, val time: Long)

object Engines {
    val names = listOf("Google", "DuckDuckGo", "Bing", "Brave")
}

object SessionColors {
    val all = intArrayOf(
        0xFFEC4899.toInt(), 0xFF8B5CF6.toInt(), 0xFF3B82F6.toInt(), 0xFF10B981.toInt(),
        0xFFF59E0B.toInt(), 0xFFEF4444.toInt(), 0xFF06B6D4.toInt(), 0xFFF97316.toInt()
    )
}

class Palette(val dark: Boolean) {
    val bg: Int = if (dark) 0xFF0E1014.toInt() else 0xFFF3F4F8.toInt()
    val surface: Int = if (dark) 0xFF171A21.toInt() else 0xFFFFFFFF.toInt()
    val surface2: Int = if (dark) 0xFF232731.toInt() else 0xFFEBEDF3.toInt()
    val text: Int = if (dark) 0xFFF1F2F6.toInt() else 0xFF171923.toInt()
    val dim: Int = if (dark) 0xFF9AA1B2.toInt() else 0xFF6A7184.toInt()
    val divider: Int = if (dark) 0x26FFFFFF else 0x1F000000
    val accent: Int = 0xFFEC4899.toInt()
    val good: Int = 0xFF22C55E.toInt()
    val warn: Int = 0xFFF59E0B.toInt()
    val danger: Int = 0xFFEF4444.toInt()
    val icon: Int = if (dark) 0xFFD6D9E2.toInt() else 0xFF3A3F4D.toInt()
}

fun rounded(color: Int, radius: Float, strokeColor: Int = 0, strokeWidth: Int = 0): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.RECTANGLE
    g.setColor(color)
    g.cornerRadius = radius
    if (strokeWidth > 0) g.setStroke(strokeWidth, strokeColor)
    return g
}

fun oval(color: Int): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.OVAL
    g.setColor(color)
    return g
}

fun topRounded(color: Int, r: Float): GradientDrawable {
    val g = GradientDrawable()
    g.shape = GradientDrawable.RECTANGLE
    g.setColor(color)
    g.cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
    return g
}

class Store(context: Context) {
    private val p = context.getSharedPreferences("kajal_browser", Context.MODE_PRIVATE)

    var idCounter: Int
        get() = p.getInt("idCounter", 0)
        set(v) { p.edit().putInt("idCounter", v).apply() }

    var sessionSeq: Int
        get() = p.getInt("sessionSeq", 0)
        set(v) { p.edit().putInt("sessionSeq", v).apply() }

    var engine: Int
        get() = p.getInt("engine", 0)
        set(v) { p.edit().putInt("engine", v).apply() }

    var theme: Int
        get() = p.getInt("theme", 0)
        set(v) { p.edit().putInt("theme", v).apply() }

    var forceDark: Boolean
        get() = p.getBoolean("forceDark", false)
        set(v) { p.edit().putBoolean("forceDark", v).apply() }

    var activeTab: String
        get() = p.getString("activeTab", "") ?: ""
        set(v) { p.edit().putString("activeTab", v).apply() }

    fun nextId(): String {
        val n = idCounter + 1
        idCounter = n
        return n.toString()
    }

    fun nextSeq(): Int {
        val n = sessionSeq + 1
        sessionSeq = n
        return n
    }

    fun loadSessions(): MutableList<Session> {
        val out = mutableListOf<Session>()
        try {
            val a = JSONArray(p.getString("sessions", "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Session(o.getString("id"), o.getString("name"), o.getInt("color")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun saveSessions(list: List<Session>) {
        val a = JSONArray()
        for (s in list) a.put(JSONObject().put("id", s.id).put("name", s.name).put("color", s.color))
        p.edit().putString("sessions", a.toString()).apply()
    }

    fun loadTabs(): MutableList<TabState> {
        val out = mutableListOf<TabState>()
        try {
            val a = JSONArray(p.getString("tabs", "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val t = TabState(o.getString("id"), o.getString("sessionId"), o.getString("url"), o.optString("title", ""))
                t.desktop = o.optBoolean("desktop", false)
                out.add(t)
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun saveTabs(list: List<TabState>) {
        val a = JSONArray()
        for (t in list) {
            a.put(
                JSONObject().put("id", t.id).put("sessionId", t.sessionId).put("url", t.url)
                    .put("title", t.title).put("desktop", t.desktop)
            )
        }
        p.edit().putString("tabs", a.toString()).apply()
    }

    fun loadBookmarks(): MutableList<Bookmark> {
        val out = mutableListOf<Bookmark>()
        try {
            val a = JSONArray(p.getString("bookmarks", "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(Bookmark(o.getString("title"), o.getString("url")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun saveBookmarks(list: List<Bookmark>) {
        val a = JSONArray()
        for (b in list) a.put(JSONObject().put("title", b.title).put("url", b.url))
        p.edit().putString("bookmarks", a.toString()).apply()
    }

    fun loadHistory(): MutableList<HistoryItem> {
        val out = mutableListOf<HistoryItem>()
        try {
            val a = JSONArray(p.getString("history", "[]") ?: "[]")
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                out.add(HistoryItem(o.getString("title"), o.getString("url"), o.getLong("time")))
            }
        } catch (e: Exception) {
        }
        return out
    }

    fun saveHistory(list: List<HistoryItem>) {
        val a = JSONArray()
        for (h in list) a.put(JSONObject().put("title", h.title).put("url", h.url).put("time", h.time))
        p.edit().putString("history", a.toString()).apply()
    }
}
