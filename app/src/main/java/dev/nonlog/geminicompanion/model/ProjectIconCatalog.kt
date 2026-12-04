package dev.nonlog.geminicompanion.model

import android.content.Context
import android.graphics.drawable.Drawable

data class ProjectIconSpec(
    val key: String,
    val label: String,
    val drawableNames: List<String>,
    val fallbackGtanId: Int = 1,
)

/**
 * 32 authentic Google Gemini (Lumi / Google Symbols Outlined 24dp) Project Icons,
 * shared 1:1 between Desktop Gemini Companion and Android Gemini Companion.
 */
object ProjectIconCatalog {
    val ALL: List<ProjectIconSpec> = listOf(
        ProjectIconSpec("folder", "Folder", listOf("assistant_lumi_icons_folder_open_24", "gs_folder_rond100_vd_theme_24"), 1),
        ProjectIconSpec("sparkle", "Gemini", listOf("assistant_lumi_icons_spark_outline_24", "gs_spark_rond100_vd_theme_24"), 19),
        ProjectIconSpec("code", "Code", listOf("assistant_lumi_icons_code_24", "gs_code_rond100_vd_theme_24"), 12),
        ProjectIconSpec("terminal", "Terminal", listOf("assistant_lumi_icons_terminal_24", "gs_terminal_rond100_vd_theme_24"), 12),
        ProjectIconSpec("desktop", "Desktop", listOf("gs_desktop_windows_rond100_vd_theme_24", "assistant_lumi_icons_computer_24"), 1),
        ProjectIconSpec("laptop", "Laptop", listOf("assistant_lumi_icons_computer_24", "gs_computer_rond100_vd_theme_24"), 1),
        ProjectIconSpec("server", "Server", listOf("assistant_lumi_icons_home_storage_24", "gs_home_storage_wght300rond100_vd_theme_24"), 12),
        ProjectIconSpec("cloud", "Cloud", listOf("gs_cloud_rond100_vd_theme_24"), 1),
        ProjectIconSpec("bolt", "Bolt / API", listOf("gs_bolt_wght200rond100_vd_theme_24", "gs_bolt_vd_theme_24"), 14),
        ProjectIconSpec("cpu", "Network / AI", listOf("assistant_lumi_icons_network_node_24", "gs_network_node_rond100_vd_theme_24"), 14),
        ProjectIconSpec("database", "Storage", listOf("assistant_lumi_icons_code_blocks_24", "gs_code_blocks_rond100_vd_theme_24"), 12),
        ProjectIconSpec("bug", "Debug", listOf("assistant_lumi_icons_bug_report_24", "gs_bug_report_vd_theme_24"), 12),
        ProjectIconSpec("wrench", "Tools", listOf("assistant_lumi_icons_build_24"), 12),
        ProjectIconSpec("science", "Science", listOf("assistant_lumi_icons_stream_science_24", "gs2_stream_science_wght300rond100_vd_theme_24"), 14),
        ProjectIconSpec("research", "Research", listOf("assistant_lumi_icons_deep_research_24"), 14),
        ProjectIconSpec("work", "Work", listOf("assistant_lumi_icons_work_24", "gs_work_rond100_vd_theme_24"), 4),
        ProjectIconSpec("payments", "Finance", listOf("assistant_lumi_icons_attach_money_24", "assistant_lumi_icons_credit_card_24"), 6),
        ProjectIconSpec("star", "Star", listOf("assistant_lumi_icons_star_24", "gs_star_rond100_vd_theme_24"), 19),
        ProjectIconSpec("book", "Book", listOf("assistant_lumi_icons_menu_book_24", "gs_menu_book_rond100_vd_theme_24"), 3),
        ProjectIconSpec("note", "Notes", listOf("assistant_lumi_icons_edit_note_24", "gs_notes_rond100_vd_theme_24"), 13),
        ProjectIconSpec("lightbulb", "Ideas", listOf("assistant_lumi_icons_lightbulb_tips_24", "gs_lightbulb_2_rond100_vd_theme_24"), 14),
        ProjectIconSpec("rocket", "Travel", listOf("assistant_lumi_icons_flight_24", "gs_flight_rond100_vd_theme_24"), 7),
        ProjectIconSpec("shield", "Security", listOf("gs_shield_spark_vd_theme_24", "assistant_lumi_icons_lock_24"), 1),
        ProjectIconSpec("key", "Lock / Key", listOf("assistant_lumi_icons_lock_24", "quantum_gm_ic_vpn_key_vd_theme_24"), 1),
        ProjectIconSpec("globe", "Web", listOf("assistant_lumi_icons_public_24", "gs_public_rond100_vd_theme_24"), 1),
        ProjectIconSpec("chat", "Chat", listOf("assistant_lumi_icons_chat_bubble_24", "gs_chat_bubble_rond100_vd_theme_24"), 1),
        ProjectIconSpec("search", "Search", listOf("assistant_lumi_icons_search_24", "gs_search_rond100_vd_theme_24"), 14),
        ProjectIconSpec("palette", "Creative", listOf("assistant_lumi_icons_brush_24", "gs_palette_rond100_vd_theme_24"), 11),
        ProjectIconSpec("image", "Image", listOf("assistant_lumi_icons_image_24", "gs_image_rond100_vd_theme_24"), 1),
        ProjectIconSpec("music", "Music", listOf("assistant_lumi_icons_music_note_24", "gs_music_note_rond100_vd_theme_24"), 16),
        ProjectIconSpec("video", "Video", listOf("assistant_lumi_icons_videocam_24", "gs_videocam_rond100_vd_theme_24"), 1),
        ProjectIconSpec("home", "Home", listOf("assistant_lumi_icons_home_24", "gs_home_rond100_vd_theme_24"), 8),
        ProjectIconSpec("flag", "Flag", listOf("assistant_lumi_icons_flag_24", "gs_flag_rond100_vd_theme_24"), 19),
        ProjectIconSpec("calendar", "Calendar", listOf("assistant_lumi_icons_calendar_month_24", "gs_calendar_month_rond100_vd_theme_24"), 15),
        ProjectIconSpec("shopping", "Shopping", listOf("assistant_lumi_icons_storefront_24", "gs_shopping_cart_rond100_vd_theme_24"), 10),
        ProjectIconSpec("fitness", "Fitness", listOf("assistant_lumi_icons_fitness_center_24", "assistant_lumi_icons_fitbit_move_24"), 2),
    )

    private val BY_KEY: Map<String, ProjectIconSpec> = ALL.associateBy { it.key }
    private val resolvedIdCache = java.util.concurrent.ConcurrentHashMap<String, Int>()

    fun normalizeKey(rawIcon: String?, rawIconId: Int = 1): String {
        val clean = rawIcon?.trim()?.lowercase().orEmpty()
        if (BY_KEY.containsKey(clean)) return clean
        return when (rawIconId) {
            2 -> "fitness"
            3 -> "book"
            4 -> "work"
            6 -> "payments"
            7 -> "rocket"
            8 -> "home"
            10 -> "shopping"
            11 -> "palette"
            12 -> "code"
            13 -> "note"
            14 -> "research"
            15 -> "calendar"
            16 -> "music"
            19 -> "star"
            else -> "folder"
        }
    }

    fun specFor(rawIcon: String?, rawIconId: Int = 1): ProjectIconSpec {
        return BY_KEY[normalizeKey(rawIcon, rawIconId)] ?: ALL.first()
    }

    fun resolveHostDrawableId(hostContext: Context, rawIcon: String?, rawIconId: Int = 1): Int {
        val spec = specFor(rawIcon, rawIconId)
        resolvedIdCache[spec.key]?.let { if (it != 0) return it }
        val res = hostContext.resources
        val pkg = hostContext.packageName
        for (name in spec.drawableNames) {
            val id = res.getIdentifier(name, "drawable", pkg)
            if (id != 0) {
                resolvedIdCache[spec.key] = id
                return id
            }
        }
        val fallback = res.getIdentifier("assistant_lumi_icons_folder_open_24", "drawable", pkg)
        if (fallback != 0) {
            resolvedIdCache[spec.key] = fallback
            return fallback
        }
        return 0
    }

    fun resolveNamedHostDrawable(hostContext: Context, vararg names: String): Drawable? {
        val res = hostContext.resources
        val pkg = hostContext.packageName
        for (name in names) {
            val id = res.getIdentifier(name, "drawable", pkg)
            if (id != 0) {
                runCatching { return hostContext.getDrawable(id)?.mutate() }
            }
        }
        return null
    }
}
