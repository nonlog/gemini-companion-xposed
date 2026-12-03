package dev.nonlog.geminicompanion.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.nonlog.geminicompanion.model.CompanionSettings
import dev.nonlog.geminicompanion.model.ProjectStoreState
import dev.nonlog.geminicompanion.model.QuotaSnapshot
import dev.nonlog.geminicompanion.storage.CompanionBridge
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : ComponentActivity() {
    private var settings by mutableStateOf(CompanionSettings())
    private var projects by mutableStateOf(ProjectStoreState())
    private var quota by mutableStateOf<QuotaSnapshot?>(null)
    private var heartbeat by mutableStateOf(0L to "")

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
        refreshAll()
        setContent {
            val dark = isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    SettingsScreen()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshAll()
    }

    private fun refreshAll() {
        settings = CompanionBridge.loadSettings(this)
        projects = CompanionBridge.loadProjects(this)
        quota = CompanionBridge.loadQuota(this)
        heartbeat = CompanionBridge.getHeartbeatStatus(this)
    }

    private fun updateSettings(transform: (CompanionSettings) -> CompanionSettings) {
        val next = transform(settings)
        settings = next
        CompanionBridge.saveSettings(this, next)
    }

    @Composable
    private fun SettingsScreen() {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Gemini Companion",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "LSPosed module for Gemini Android (com.google.android.googlequicksearchbox)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Module status card
            val (hbTs, hbProc) = heartbeat
            val active = hbTs > 0L
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (active) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant
                ),
            ) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (active) "Active in Gemini" else "Waiting for Gemini hook",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val subtitle = if (active) {
                        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(hbTs))
                        "Last heartbeat $fmt · $hbProc"
                    } else {
                        "Enable this module for Google App in LSPosed Manager, then force-stop & reopen Gemini."
                    }
                    Text(text = subtitle, style = MaterialTheme.typography.bodySmall)
                }
            }

            // Feature toggles
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Features", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    ToggleRow("Master switch", "Enable all Gemini Companion overlays & hooks", settings.enabled) { v ->
                        updateSettings { it.copy(enabled = v) }
                    }
                    ToggleRow("Sidebar Projects", "Organize conversations into colored folders inside Gemini sidebar", settings.projectsEnabled) { v ->
                        updateSettings { it.copy(projectsEnabled = v) }
                    }
                    ToggleRow("5h / 7d Usage Quota Card", "Show compact usage bars beside the sidebar profile & settings gear", settings.quotaCardEnabled) { v ->
                        updateSettings { it.copy(quotaCardEnabled = v) }
                    }
                    ToggleRow("Auto High Thinking (Chat only)", "Automatically switch manual models to High thinking in Chat mode (skips Task)", settings.autoHighEnabled) { v ->
                        updateSettings { it.copy(autoHighEnabled = v) }
                    }
                    ToggleRow("Show Remaining %", "Display remaining quota instead of used percentage", settings.showRemainingMode) { v ->
                        updateSettings { it.copy(showRemainingMode = v) }
                    }
                }
            }

            // Quota preview card
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Latest Quota Snapshot", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    val snap = quota
                    if (snap == null || !snap.hasData) {
                        Text(
                            text = "No quota cached yet. Open Gemini sidebar or Settings → Usage limits once to sync.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        snap.fiveHour?.let { win ->
                            val shown = if (settings.showRemainingMode) win.remainingPct else win.usedPct
                            val label = if (settings.showRemainingMode) "$shown% left" else "$shown% used"
                            Text("5-hour limit · $label", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            LinearProgressIndicator(progress = { shown / 100f }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(99.dp)))
                            Text(win.formatReset(isWeekly = false), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        snap.weekly?.let { win ->
                            val shown = if (settings.showRemainingMode) win.remainingPct else win.usedPct
                            val label = if (settings.showRemainingMode) "$shown% left" else "$shown% used"
                            Text("Weekly limit · $label", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            LinearProgressIndicator(progress = { shown / 100f }, modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(99.dp)))
                            Text(win.formatReset(isWeekly = true), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

            // Projects sync card (compatible with desktop userscript v1.4.1 JSON)
            Card(shape = RoundedCornerShape(18.dp)) {
                Column(modifier = Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val totalChats = projects.projects.sumOf { it.items.size }
                    Text("Projects (${projects.projects.size} folders · $totalChats chats)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    for (p in projects.projects) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .background(Color(android.graphics.Color.parseColor(p.color)))
                            )
                            Text(p.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                            Text("${p.items.size}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { importLauncher.launch(arrayOf("application/json", "*/*")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Import JSON")
                        }
                        OutlinedButton(
                            onClick = { exportLauncher.launch("gemini-projects-android.json") },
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
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Copy Projects JSON (Web Userscript Compatible)")
                    }
                }
            }

            Button(
                onClick = {
                    val launch = packageManager.getLaunchIntentForPackage("com.google.android.apps.bard")
                        ?: Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://gemini.google.com/app"))
                    startActivity(launch)
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Open Gemini")
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }

    @Composable
    private fun ToggleRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onChange)
        }
    }
}
