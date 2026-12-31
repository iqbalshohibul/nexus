package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.data.local.GroupRuleEntity
import com.example.ui.NexusViewModel
import com.example.ui.components.*
import kotlin.math.roundToInt

@Composable
fun GroupManagementScreen(viewModel: NexusViewModel) {
    val rules by viewModel.groupRules.collectAsState()
    var groupJid by remember { mutableStateOf("") }
    var groupName by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader(
                    "Tambah Aturan Grup",
                    "Semua tindakan admin (.kick, .add, .promote, .demote, .open, .close) memverifikasi status admin bot & pengirim."
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = groupJid,
                    onValueChange = { groupJid = it },
                    label = { Text("Group JID") },
                    placeholder = { Text("120363000000@g.us") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = groupName,
                    onValueChange = { groupName = it },
                    label = { Text("Nama Grup") },
                    placeholder = { Text("Komunitas Developer") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = {
                        if (groupJid.isNotBlank()) {
                            viewModel.saveGroupRule(GroupRuleEntity(groupJid = groupJid.trim(), groupName = groupName.ifBlank { groupJid.trim() }))
                            groupJid = ""
                            groupName = ""
                        }
                    },
                    enabled = groupJid.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("add_group_rule_button")
                ) {
                    Icon(Icons.Outlined.GroupAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Simpan Aturan Grup")
                }
            }
        }

        if (rules.isEmpty()) {
            item {
                NexusCard {
                    EmptyStateView(
                        Icons.Outlined.Groups,
                        "Belum ada aturan grup",
                        "Tambahkan JID grup di atas atau gunakan perintah .antilink on / .welcome on langsung di grup WhatsApp."
                    )
                }
            }
        } else {
            items(rules, key = { it.groupJid }) { rule ->
                NexusCard {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(rule.groupName, style = MaterialTheme.typography.titleSmall)
                            Text(rule.groupJid, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { viewModel.deleteGroupRule(rule.groupJid) }) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Hapus aturan grup")
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
                    SwitchSettingRow("Welcome Message", rule.welcomeMessage, rule.welcomeEnabled, { viewModel.saveGroupRule(rule.copy(welcomeEnabled = it)) })
                    SwitchSettingRow("Goodbye Message", rule.goodbyeMessage, rule.goodbyeEnabled, { viewModel.saveGroupRule(rule.copy(goodbyeEnabled = it)) })
                    SwitchSettingRow("Anti-Link", "Deteksi URL http/wa.me/t.me/grup", rule.antiLink, { viewModel.saveGroupRule(rule.copy(antiLink = it)) })
                    SwitchSettingRow("Anti-Spam", "Batasi pesan beruntun per jendela waktu", rule.antiSpam, { viewModel.saveGroupRule(rule.copy(antiSpam = it)) })
                    SwitchSettingRow("Anti-Flood", "Batas ketat ${rule.maxMessagesPerWindow} pesan / 8 detik", rule.antiFlood, { viewModel.saveGroupRule(rule.copy(antiFlood = it)) })
                    SwitchSettingRow("Anti-Sticker Spam", "Batas ${rule.maxStickersPerWindow} sticker / 10 detik", rule.antiStickerSpam, { viewModel.saveGroupRule(rule.copy(antiStickerSpam = it)) })
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun AiSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val hasGeminiKey by viewModel.hasGeminiKey.collectAsState()
    val hasCustomKey by viewModel.hasCustomAiKey.collectAsState()
    val busy by viewModel.aiBusy.collectAsState()
    val response by viewModel.aiResponse.collectAsState()

    var geminiKeyInput by remember { mutableStateOf("") }
    var customKeyInput by remember { mutableStateOf("") }
    var geminiModel by remember(s.aiModel) { mutableStateOf(s.aiModel) }
    var customUrl by remember(s.aiCustomBaseUrl) { mutableStateOf(s.aiCustomBaseUrl) }
    var customModel by remember(s.aiCustomModel) { mutableStateOf(s.aiCustomModel) }
    var testPrompt by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader(
                    "Provider AI & Keamanan Kunci",
                    "API key dienkripsi AES-256-GCM via Android Keystore dan tidak pernah dicatat di log."
                )
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = s.aiProvider == "GEMINI",
                        onClick = { viewModel.updateSetting("aiProvider", "GEMINI") },
                        label = { Text("Google Gemini") },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = s.aiProvider == "OPENAI_COMPAT",
                        onClick = { viewModel.updateSetting("aiProvider", "OPENAI_COMPAT") },
                        label = { Text("OpenAI-Compat") },
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(Modifier.height(10.dp))
                SecretInputField(
                    value = geminiKeyInput,
                    onValueChange = { geminiKeyInput = it },
                    label = "Google Gemini API Key",
                    placeholder = "Masukkan API key Gemini Anda",
                    isConfigured = hasGeminiKey
                )
                if (geminiKeyInput.isNotBlank()) {
                    TextButton(onClick = { viewModel.saveGeminiKey(geminiKeyInput); geminiKeyInput = "" }) {
                        Text("Simpan Gemini Key Terenkripsi")
                    }
                }
                OutlinedTextField(
                    value = geminiModel,
                    onValueChange = {
                        geminiModel = it
                        viewModel.updateSetting("aiModel", it.trim())
                    },
                    label = { Text("Model Gemini") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Spacer(Modifier.height(14.dp))

                SecretInputField(
                    value = customKeyInput,
                    onValueChange = { customKeyInput = it },
                    label = "Custom / OpenAI-Compatible Key",
                    placeholder = "Masukkan API key provider sekunder",
                    isConfigured = hasCustomKey
                )
                if (customKeyInput.isNotBlank()) {
                    TextButton(onClick = { viewModel.saveCustomAiKey(customKeyInput); customKeyInput = "" }) {
                        Text("Simpan Custom Key Terenkripsi")
                    }
                }
                OutlinedTextField(
                    value = customUrl,
                    onValueChange = {
                        customUrl = it
                        viewModel.updateSetting("aiCustomBaseUrl", it.trim())
                    },
                    label = { Text("Base URL OpenAI-Compatible") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = customModel,
                    onValueChange = {
                        customModel = it
                        viewModel.updateSetting("aiCustomModel", it.trim())
                    },
                    label = { Text("Model Sekunder") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(Modifier.height(10.dp))
                SwitchSettingRow("Fallback Provider Otomatis", "Beralih ke provider kedua saat utama gagal", s.aiFallbackEnabled, { viewModel.updateSetting("aiFallbackEnabled", it) })
                SliderSettingRow("Memori Percakapan / Chat", "${s.aiMemoryMessages} pesan", s.aiMemoryMessages.toFloat(), 0f..30f, onValueChange = { viewModel.updateSetting("aiMemoryMessages", it.roundToInt()) })
                SliderSettingRow("Rate Limit AI", "${s.aiRateLimitPerMin} req/m", s.aiRateLimitPerMin.toFloat(), 2f..30f, onValueChange = { viewModel.updateSetting("aiRateLimitPerMin", it.roundToInt()) })
                SliderSettingRow("Timeout Request", "${s.aiTimeoutSec} detik", s.aiTimeoutSec.toFloat(), 10f..60f, onValueChange = { viewModel.updateSetting("aiTimeoutSec", it.roundToInt()) })
            }
        }

        // Live Real AI Console
        item {
            NexusCard {
                SectionHeader("Uji Koneksi AI (.ai / .gemini / .resetai)")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = testPrompt,
                    onValueChange = { testPrompt = it },
                    label = { Text("Pertanyaan uji") },
                    placeholder = { Text("Apa perbedaan WebP lossy dan lossless?") },
                    modifier = Modifier.fillMaxWidth().testTag("ai_prompt_input")
                )
                Spacer(Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.testAiPrompt(testPrompt) },
                        enabled = !busy && testPrompt.isNotBlank(),
                        modifier = Modifier.weight(1f).testTag("ai_send_button")
                    ) {
                        Text(if (busy) "Memanggil API..." else "Kirim")
                    }
                    OutlinedButton(onClick = { viewModel.resetAiMemory() }) {
                        Text(".resetai")
                    }
                }
                if (!response.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(response.orEmpty(), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
