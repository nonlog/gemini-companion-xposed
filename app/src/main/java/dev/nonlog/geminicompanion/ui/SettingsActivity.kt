package dev.nonlog.geminicompanion.ui

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.storage.CompanionBridge
import dev.nonlog.geminicompanion.storage.CompanionProvider
import dev.nonlog.geminicompanion.storage.WebDavSyncClient
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// Authentic Google / Gemini Material 3 Blue Color Scheme (zero black primary buttons)
private val GeminiLightColors = lightColorScheme(
    primary = Color(0xFF0B57D0),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E3FD),
    onPrimaryContainer = Color(0xFF041E49),
    secondary = Color(0xFF00639B),
    secondaryContainer = Color(0xFFC2E7FF),
    onSecondaryContainer = Color(0xFF001D35),
    background = Color(0xFFF8FAFD),
    onBackground = Color(0xFF1F1F1F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1F1F1F),
    surfaceVariant = Color(0xFFF0F4F9),
    onSurfaceVariant = Color(0xFF444746),
    outline = Color(0xFFC4C7C5),
    outlineVariant = Color(0xFFDDE3EA),
)

private val GeminiDarkColors = darkColorScheme(
    primary = Color(0xFFA8C7FA),
    onPrimary = Color(0xFF062E6F),
    primaryContainer = Color(0xFF004A77),
    onPrimaryContainer = Color(0xFFD3E3FD),
    secondary = Color(0xFF7FCFFF),
    secondaryContainer = Color(0xFF004A77),
    onSecondaryContainer = Color(0xFFC2E7FF),
    background = Color(0xFF131314),
    onBackground = Color(0xFFE3E3E3),
    surface = Color(0xFF1E1F20),
    onSurface = Color(0xFFE3E3E3),
    surfaceVariant = Color(0xFF282A2C),
    onSurfaceVariant = Color(0xFFC4C7C5),
    outline = Color(0xFF444746),
    outlineVariant = Color(0xFF333537),
)

class SettingsActivity : ComponentActivity() {
    private val syncExecutor = Executors.newSingleThreadExecutor()

    private var settings by mutableStateOf(CompanionSettings())
    private var projects by mutableStateOf(ProjectStoreState())
    private var quota by mutableStateOf<QuotaSnapshot?>(null)
    private var heartbeat by mutableStateOf(0L to "")

    private var davUrl by mutableStateOf("")
    private var davUser by mutableStateOf("")
    private var davPass by mutableStateOf("")
    private var davPath by mutableStateOf("gemini-projects.json")
    private var davSyncing by mutableStateOf(false)
    private var davStatusMsg by mutableStateOf("")
    private var aiRenameUrl by mutableStateOf("")
    private var aiRenameKey by mutableStateOf("")
    private var aiRenameModel by mutableStateOf(CompanionSettings.DEFAULT_AUTO_RENAME_MODEL)
    private var aiRenameTesting by mutableStateOf(false)
    private var aiRenameStatusMsg by mutableStateOf("")
    private var quickMentionStatusMsg by mutableStateOf("")
    private var renamingToolOldName by mutableStateOf<String?>(null)
    private var renamingToolDraft by mutableStateOf("")
    private var addingToolPresetIdx by mutableStateOf<Int?>(null)
    private var addingToolDraft by mutableStateOf("")

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val text = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: return@registerForActivityResult
            val parsed = ProjectStoreState.fromJsonString(text)
            projects = projects.mergeFrom(parsed)
            CompanionBridge.saveProjects(this, projects)
            Toast.makeText(this, "Imported ${parsed.projects.size} projects", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "Import failed: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(projects.toJsonString(2).toByteArray()) }
            Toast.makeText(this, "Exported projects JSON", Toast.LENGTH_SHORT).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "Export failed: ${t.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        refreshAll()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) GeminiDarkColors else GeminiLightColors) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    SettingsScreen()
                }
            }
        }
    }

    private val localSyncReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CompanionProvider.ACTION_LOCAL_UPDATED) {
                refreshAll()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(CompanionProvider.ACTION_LOCAL_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(localSyncReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(localSyncReceiver, filter)
        }
    }

    override fun onStop() {
        runCatching { unregisterReceiver(localSyncReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    private fun refreshAll() {
        settings = CompanionBridge.loadSettings(this)
        val acctKey = CompanionBridge.getLastActiveAccountKey(this)
        projects = CompanionBridge.loadProjects(this, acctKey)
        quota = CompanionBridge.loadQuota(this)
        heartbeat = CompanionBridge.getHeartbeatStatus(this)
        davUrl = settings.webdavUrl
        davUser = settings.webdavUsername
        davPass = settings.webdavPassword
        davPath = settings.webdavPath.ifBlank { "gemini-projects.json" }
        aiRenameUrl = settings.autoRenameApiUrl
        aiRenameKey = settings.autoRenameApiKey
        aiRenameModel = settings.normalizedAutoRenameModel
    }

    private fun updateSettings(transform: (CompanionSettings) -> CompanionSettings) {
        val next = transform(settings)
        settings = next
        CompanionBridge.saveSettings(this, next)
    }

    private fun saveAndSyncWebDav() {
        val cleanUrl = davUrl.trim()
        val next = settings.copy(
            webdavEnabled = cleanUrl.isNotEmpty(),
            webdavUrl = cleanUrl,
            webdavUsername = davUser.trim(),
            webdavPassword = davPass,
            webdavPath = davPath.trim().ifEmpty { "gemini-projects.json" },
        )
        settings = next
        CompanionBridge.saveSettings(this, next)
        if (!next.hasValidWebDav) {
            davStatusMsg = "WebDAV disabled (Server URL is empty)"
            return
        }
        davSyncing = true
        davStatusMsg = "Syncing with WebDAV…"
        val acctKey = CompanionBridge.getLastActiveAccountKey(this)
        syncExecutor.execute {
            val localProjects = CompanionBridge.loadProjects(this, acctKey)
            val res = WebDavSyncClient.sync(next, localProjects, acctKey)
            runOnUiThread {
                davSyncing = false
                if (res.ok && res.mergedState != null) {
                    projects = res.mergedState
                    CompanionBridge.saveProjects(this, res.mergedState, acctKey)
                    val stamped = next.copy(webdavLastSyncAt = System.currentTimeMillis())
                    settings = stamped
                    CompanionBridge.saveSettings(this, stamped)
                    davStatusMsg = res.message
                } else {
                    davStatusMsg = "Error: ${res.message}"
                }
            }
        }
    }

    @Composable
    private fun GeminiSectionCard(
        title: String,
        content: @Composable () -> Unit,
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.2.sp,
                )
                content()
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun SettingsScreen() {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Google Material 3 top hero header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xFF1A73E8)),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.size(26.dp)) {
                        val w = size.width
                        val h = size.height
                        val cx = w / 2f
                        val cy = h / 2f
                        val path = Path().apply {
                            moveTo(cx, 0f)
                            cubicTo(cx, cy * 0.56f, w - cx * 0.56f, cy, w, cy)
                            cubicTo(w - cx * 0.56f, cy, cx, h - cy * 0.56f, cx, h)
                            cubicTo(cx, h - cy * 0.56f, cx * 0.56f, cy, 0f, cy)
                            cubicTo(cx * 0.56f, cy, cx, cy * 0.56f, cx, 0f)
                            close()
                        }
                        drawPath(path = path, color = Color.White)
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "Gemini Companion",
                            modifier = Modifier.weight(1f, fill = false),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Surface(
                            shape = RoundedCornerShape(99.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = "v0.9.0",
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    val (hbTs, _) = heartbeat
                    val subtitle = if (hbTs > 0L) {
                        val fmt = SimpleDateFormat("HH:mm", Locale.US).format(Date(hbTs))
                        "LSPosed active · synced $fmt"
                    } else {
                        "Native Compose LSPosed module for Gemini Android"
                    }
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            GeminiSectionCard(title = "Sidebar & Experience") {
                ToggleRow(
                    title = "Enable module",
                    desc = "Master switch for all Gemini Companion features",
                    checked = settings.enabled,
                ) { v -> updateSettings { it.copy(enabled = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "Sidebar Projects",
                    desc = "Native Compose Project folders & long-press 'Move to project'",
                    checked = settings.projectsEnabled,
                ) { v -> updateSettings { it.copy(projectsEnabled = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "Replace Notebooks with Projects",
                    desc = "Render Projects seamlessly in place of the Notebooks section",
                    checked = settings.replaceNotebooks,
                ) { v -> updateSettings { it.copy(replaceNotebooks = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "Compact top sidebar menu",
                    desc = "Keep New chat, Scheduled, Connectors & More; fold other top links",
                    checked = settings.compactTopNav,
                ) { v -> updateSettings { it.copy(compactTopNav = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "5h / 7d Usage Quota Bar",
                    desc = "Stationary borderless progress bars in the sidebar footer",
                    checked = settings.quotaCardEnabled,
                ) { v -> updateSettings { it.copy(quotaCardEnabled = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                AutoThinkingRow(
                    selected = settings.normalizedThinkingLevel,
                    onSelect = { lvl -> updateSettings { it.copy(autoThinkingLevel = lvl) } },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "Show Remaining %",
                    desc = "Display remaining quota instead of used percentage",
                    checked = settings.showRemainingMode,
                ) { v -> updateSettings { it.copy(showRemainingMode = v) } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToggleRow(
                    title = "Quick @ Tool Button",
                    desc = "Add @ preset button beside + in chat bar (tap for menu, long-press for #1)",
                    checked = settings.quickMentionEnabled,
                ) { v -> updateSettings { it.copy(quickMentionEnabled = v) } }
            }

            GeminiSectionCard(title = "Quick @ Tool Presets") {
                val activePresets = settings.normalizedQuickMentionPresets
                val poolTools = buildList {
                    val seen = HashSet<String>()
                    for (p in activePresets) {
                        for (t in p.tools) {
                            val norm = CompanionSettings.normalizeMentionName(t)
                            if (norm.isNotEmpty() && seen.add(norm)) add(t)
                        }
                    }
                }
                fun savePresetList(next: List<dev.nonlog.geminicompanion.model.QuickMentionPreset>, msg: String) {
                    val cleaned = next
                        .filter { it.tools.isNotEmpty() }
                        .mapIndexed { idx, p ->
                            p.copy(
                                id = p.id.ifBlank { "preset_${idx + 1}" },
                                label = p.tools.joinToString(" + "),
                            )
                        }
                    if (cleaned.isNotEmpty()) {
                        updateSettings { it.copy(quickMentionPresets = cleaned) }
                        quickMentionStatusMsg = msg
                    }
                }

                Text(
                    text = "Tap any tool below to rename it across all presets at once. #1 triggers on long-press.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                // Tool Pool (1-tap batch rename across ALL presets)
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "Tools (tap to batch rename)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontWeight = FontWeight.SemiBold,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (tool in poolTools) {
                                Surface(
                                    onClick = {
                                        renamingToolOldName = tool
                                        renamingToolDraft = tool
                                    },
                                    shape = RoundedCornerShape(99.dp),
                                    color = MaterialTheme.colorScheme.surface,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                ) {
                                    Text(
                                        text = "@$tool ✎",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                // Preset Cards
                activePresets.forEachIndexed { idx, preset ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        text = preset.tools.joinToString(" + "),
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (idx == 0) {
                                        Surface(
                                            shape = RoundedCornerShape(99.dp),
                                            color = MaterialTheme.colorScheme.primaryContainer,
                                        ) {
                                            Text(
                                                text = "#1",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                            )
                                        }
                                    }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                    if (idx > 0) {
                                        TextButton(
                                            onClick = {
                                                val mut = activePresets.toMutableList()
                                                val tmp = mut[idx - 1]
                                                mut[idx - 1] = mut[idx]
                                                mut[idx] = tmp
                                                savePresetList(mut, "Reordered presets")
                                            },
                                            modifier = Modifier.height(30.dp),
                                        ) { Text("↑", fontSize = 13.sp) }
                                    }
                                    if (idx < activePresets.lastIndex) {
                                        TextButton(
                                            onClick = {
                                                val mut = activePresets.toMutableList()
                                                val tmp = mut[idx + 1]
                                                mut[idx + 1] = mut[idx]
                                                mut[idx] = tmp
                                                savePresetList(mut, "Reordered presets")
                                            },
                                            modifier = Modifier.height(30.dp),
                                        ) { Text("↓", fontSize = 13.sp) }
                                    }
                                    if (activePresets.size > 1) {
                                        TextButton(
                                            onClick = {
                                                val mut = activePresets.toMutableList()
                                                mut.removeAt(idx)
                                                savePresetList(mut, "Deleted preset")
                                            },
                                            modifier = Modifier.height(30.dp),
                                        ) { Text("×", fontSize = 14.sp) }
                                    }
                                }
                            }

                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                val selectedNorms = preset.tools.map { CompanionSettings.normalizeMentionName(it) }.toSet()
                                for (t in preset.tools) {
                                    Surface(
                                        onClick = {
                                            if (preset.tools.size > 1) {
                                                val mut = activePresets.toMutableList()
                                                val nextTools = preset.tools.filterNot {
                                                    CompanionSettings.normalizeMentionName(it) == CompanionSettings.normalizeMentionName(t)
                                                }
                                                mut[idx] = preset.copy(tools = nextTools)
                                                savePresetList(mut, "Removed @$t")
                                            }
                                        },
                                        shape = RoundedCornerShape(99.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                                    ) {
                                        Text(
                                            text = if (preset.tools.size > 1) "@$t ×" else "@$t",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                                for (poolTool in poolTools) {
                                    if (selectedNorms.contains(CompanionSettings.normalizeMentionName(poolTool))) continue
                                    Surface(
                                        onClick = {
                                            val mut = activePresets.toMutableList()
                                            mut[idx] = preset.copy(tools = preset.tools + poolTool)
                                            savePresetList(mut, "Added @$poolTool")
                                        },
                                        shape = RoundedCornerShape(99.dp),
                                        color = MaterialTheme.colorScheme.surface,
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    ) {
                                        Text(
                                            text = "+ $poolTool",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                                Surface(
                                    onClick = {
                                        addingToolPresetIdx = idx
                                        addingToolDraft = ""
                                    },
                                    shape = RoundedCornerShape(99.dp),
                                    color = Color.Transparent,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                                ) {
                                    Text(
                                        text = "+ Tool",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                if (quickMentionStatusMsg.isNotBlank()) {
                    Text(
                        text = quickMentionStatusMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val defaults = CompanionSettings.defaultQuickMentionPresets()
                            updateSettings { it.copy(quickMentionPresets = defaults) }
                            quickMentionStatusMsg = "Reset to default presets (${defaults.size})"
                        },
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Reset Defaults", fontWeight = FontWeight.Medium)
                    }
                    FilledTonalButton(
                        onClick = {
                            addingToolPresetIdx = activePresets.size
                            addingToolDraft = ""
                        },
                        shape = RoundedCornerShape(99.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("+ Add Preset", fontWeight = FontWeight.Medium)
                    }
                }

                // Batch-rename tool dialog
                val oldTool = renamingToolOldName
                if (oldTool != null) {
                    AlertDialog(
                        onDismissRequest = { renamingToolOldName = null },
                        title = { Text("Rename @$oldTool") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    text = "Updates @$oldTool and all preset labels everywhere at once.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                OutlinedTextField(
                                    value = renamingToolDraft,
                                    onValueChange = { renamingToolDraft = it },
                                    singleLine = true,
                                    label = { Text("New tool name") },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    val next = CompanionSettings.renameToolAcrossPresets(activePresets, oldTool, renamingToolDraft)
                                    updateSettings { it.copy(quickMentionPresets = next) }
                                    quickMentionStatusMsg = "Renamed @$oldTool → @${renamingToolDraft.trim()}"
                                    renamingToolOldName = null
                                },
                                shape = RoundedCornerShape(99.dp),
                            ) { Text("Rename All") }
                        },
                        dismissButton = {
                            TextButton(onClick = { renamingToolOldName = null }) { Text("Cancel") }
                        },
                    )
                }

                // Add tool / add new preset dialog
                val addIdx = addingToolPresetIdx
                if (addIdx != null) {
                    val isNewPreset = addIdx >= activePresets.size
                    AlertDialog(
                        onDismissRequest = { addingToolPresetIdx = null },
                        title = { Text(if (isNewPreset) "New @ Preset" else "Add Tool") },
                        text = {
                            OutlinedTextField(
                                value = addingToolDraft,
                                onValueChange = { addingToolDraft = it },
                                singleLine = true,
                                label = { Text("Tool name(s), comma-separated") },
                                placeholder = { Text("e.g. Log Dev, Marble Dev") },
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        },
                        confirmButton = {
                            Button(
                                onClick = {
                                    val parts = addingToolDraft
                                        .split(Regex("[,，+]+"))
                                        .map { it.trim().replace(Regex("^@+"), "").trim() }
                                        .filter { it.isNotEmpty() }
                                    if (parts.isNotEmpty()) {
                                        val mut = activePresets.toMutableList()
                                        if (isNewPreset) {
                                            mut.add(
                                                dev.nonlog.geminicompanion.model.QuickMentionPreset(
                                                    id = "preset_${System.currentTimeMillis()}",
                                                    label = parts.joinToString(" + "),
                                                    tools = parts,
                                                )
                                            )
                                            savePresetList(mut, "Added preset: ${parts.joinToString(" + ")}")
                                        } else {
                                            val cur = mut[addIdx]
                                            val merged = (cur.tools + parts).distinctBy { CompanionSettings.normalizeMentionName(it) }
                                            mut[addIdx] = cur.copy(tools = merged)
                                            savePresetList(mut, "Added ${parts.joinToString(", ")}")
                                        }
                                    }
                                    addingToolPresetIdx = null
                                },
                                shape = RoundedCornerShape(99.dp),
                            ) { Text("Add") }
                        },
                        dismissButton = {
                            TextButton(onClick = { addingToolPresetIdx = null }) { Text("Cancel") }
                        },
                    )
                }
            }

            GeminiSectionCard(title = "WebDAV Sync (Desktop ↔ Android)") {
                Text(
                    text = "Share the same gemini-projects.json file with the Chrome Gemini Companion userscript.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = davUrl,
                    onValueChange = { davUrl = it },
                    label = { Text("Server URL") },
                    placeholder = { Text("https://dav.example.com/dav") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedTextField(
                        value = davUser,
                        onValueChange = { davUser = it },
                        label = { Text("Username") },
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = davPass,
                        onValueChange = { davPass = it },
                        label = { Text("Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier.weight(1f),
                    )
                }
                OutlinedTextField(
                    value = davPath,
                    onValueChange = { davPath = it },
                    label = { Text("Remote JSON Path") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                ToggleRow(
                    title = "Auto-sync Projects",
                    desc = "Merge with WebDAV automatically when opening sidebar or editing",
                    checked = settings.webdavAutoSync,
                ) { v -> updateSettings { it.copy(webdavAutoSync = v) } }

                if (davStatusMsg.isNotBlank() || settings.webdavLastSyncAt > 0L) {
                    val msg = davStatusMsg.ifBlank {
                        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(settings.webdavLastSyncAt))
                        "Last synced $fmt"
                    }
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (msg.startsWith("Error:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }

                FilledTonalButton(
                    onClick = { saveAndSyncWebDav() },
                    enabled = !davSyncing,
                    shape = RoundedCornerShape(99.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (davSyncing) "Syncing…" else "Save & Sync Now", fontWeight = FontWeight.Medium)
                }
            }

            GeminiSectionCard(title = "AI Auto-Rename") {
                Text(
                    text = "Automatically renames chats when Gemini copies your first prompt as the title. Default model: ${CompanionSettings.DEFAULT_AUTO_RENAME_MODEL}.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ToggleRow(
                    title = "Enable AI Auto-Rename",
                    desc = "Supports native Gemini API (leave URL blank) or OpenAI-compatible /v1 endpoints",
                    checked = settings.autoRenameEnabled,
                ) { v -> updateSettings { it.copy(autoRenameEnabled = v) } }
                OutlinedTextField(
                    value = aiRenameUrl,
                    onValueChange = { aiRenameUrl = it },
                    label = { Text("API URL (optional)") },
                    placeholder = { Text("Leave blank for Gemini API, or https://.../v1") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = aiRenameKey,
                    onValueChange = { aiRenameKey = it },
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = aiRenameModel,
                    onValueChange = { aiRenameModel = it },
                    label = { Text("Model ID") },
                    placeholder = { Text(CompanionSettings.DEFAULT_AUTO_RENAME_MODEL) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (aiRenameStatusMsg.isNotBlank()) {
                    Text(
                        text = aiRenameStatusMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (aiRenameStatusMsg.startsWith("Error:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            val cleanModel = aiRenameModel.trim().ifEmpty { CompanionSettings.DEFAULT_AUTO_RENAME_MODEL }
                            val next = settings.copy(
                                autoRenameApiUrl = aiRenameUrl.trim(),
                                autoRenameApiKey = aiRenameKey.trim(),
                                autoRenameModel = cleanModel,
                            )
                            aiRenameModel = cleanModel
                            updateSettings { next }
                            if (next.autoRenameApiKey.isEmpty()) {
                                aiRenameStatusMsg = "Error: Please enter an API Key first"
                                return@OutlinedButton
                            }
                            aiRenameTesting = true
                            aiRenameStatusMsg = "Testing $cleanModel…"
                            syncExecutor.execute {
                                val res = dev.nonlog.geminicompanion.storage.AiAutoRenameClient.generateTitle(
                                    next,
                                    "帮我排查 OnePlus 12 上 Tailscale 无线 ADB 连接超时的问题",
                                )
                                runOnUiThread {
                                    aiRenameTesting = false
                                    aiRenameStatusMsg = if (res.ok) "OK → ${res.title}" else "Error: ${res.error}"
                                }
                            }
                        },
                        enabled = !aiRenameTesting,
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (aiRenameTesting) "Testing…" else "Test", fontWeight = FontWeight.Medium)
                    }
                    FilledTonalButton(
                        onClick = {
                            val cleanModel = aiRenameModel.trim().ifEmpty { CompanionSettings.DEFAULT_AUTO_RENAME_MODEL }
                            aiRenameModel = cleanModel
                            updateSettings {
                                it.copy(
                                    autoRenameApiUrl = aiRenameUrl.trim(),
                                    autoRenameApiKey = aiRenameKey.trim(),
                                    autoRenameModel = cleanModel,
                                )
                            }
                            aiRenameStatusMsg = "Saved ($cleanModel)"
                        },
                        shape = RoundedCornerShape(99.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Save", fontWeight = FontWeight.Medium)
                    }
                }
            }

            GeminiSectionCard(title = "Usage Quota Snapshot") {
                val snap = quota
                if (snap == null || !snap.hasData) {
                    Text(
                        text = "Open Gemini → Settings → Usage limits once to sync your live 5h & 7d quota.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    snap.fiveHour?.let { win ->
                        val shown = if (settings.showRemainingMode) win.remainingPct else win.usedPct
                        val label = if (settings.showRemainingMode) "$shown% left" else "$shown% used"
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("5-hour limit", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        LinearProgressIndicator(
                            progress = { shown / 100f },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(99.dp)),
                        )
                        Text(win.formatReset(isWeekly = false), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    snap.weekly?.let { win ->
                        val shown = if (settings.showRemainingMode) win.remainingPct else win.usedPct
                        val label = if (settings.showRemainingMode) "$shown% left" else "$shown% used"
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Weekly limit", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                        }
                        LinearProgressIndicator(
                            progress = { shown / 100f },
                            color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(99.dp)),
                        )
                        Text(win.formatReset(isWeekly = true), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            val totalChats = projects.projects.sumOf { it.items.size }
            GeminiSectionCard(title = "Projects (${projects.projects.size} folders · $totalChats chats)") {
                for (p in projects.projects) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                        Text(p.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Text("${p.items.size}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Import JSON")
                    }
                    OutlinedButton(
                        onClick = { exportLauncher.launch("gemini-projects.json") },
                        shape = RoundedCornerShape(99.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("Export JSON")
                    }
                }
                OutlinedButton(
                    onClick = {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Gemini Projects", projects.toJsonString(2)))
                        Toast.makeText(this@SettingsActivity, "Copied JSON to clipboard", Toast.LENGTH_SHORT).show()
                    },
                    shape = RoundedCornerShape(99.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Copy Projects JSON")
                }
            }

            Button(
                onClick = {
                    val launch = packageManager.getLaunchIntentForPackage("com.google.android.apps.bard")
                        ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://gemini.google.com/app")).apply {
                            setPackage("com.google.android.googlequicksearchbox")
                        }
                    runCatching { startActivity(launch) }.onFailure {
                        startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://gemini.google.com/app")))
                    }
                },
                shape = RoundedCornerShape(99.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp),
            ) {
                Text("Open Gemini", fontWeight = FontWeight.Medium)
            }

            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    @Composable
    private fun AutoThinkingRow(selected: String, onSelect: (String) -> Unit) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "Auto Thinking Level (Chat only)",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    "Silently switch manual Chat models to Medium or High; skips Task & Auto",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val options = listOf(
                    CompanionSettings.LEVEL_OFF to "Off",
                    CompanionSettings.LEVEL_MEDIUM to "Medium",
                    CompanionSettings.LEVEL_HIGH to "High",
                )
                for ((value, label) in options) {
                    val active = selected == value
                    Surface(
                        onClick = { onSelect(value) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(99.dp),
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        border = if (active) {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.primary)
                        } else {
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        },
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ToggleRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(
                checked = checked,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = MaterialTheme.colorScheme.onPrimary,
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                    uncheckedThumbColor = MaterialTheme.colorScheme.outline,
                    uncheckedTrackColor = MaterialTheme.colorScheme.surfaceVariant,
                    uncheckedBorderColor = MaterialTheme.colorScheme.outline,
                ),
            )
        }
    }
}
