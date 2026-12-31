package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.model.ConnectionStatus
import com.example.security.SecurityUtils
import com.example.ui.NexusViewModel
import com.example.ui.components.*

@Composable
fun ConnectionScreen(viewModel: NexusViewModel) {
    val context = LocalContext.current
    val session by viewModel.session.collectAsState()
    val status by viewModel.connectionStatus.collectAsState()
    val pairingCode by viewModel.pairingCode.collectAsState()
    val connectedJid by viewModel.connectedJid.collectAsState()
    val lastError by viewModel.lastConnectionError.collectAsState()
    val isPairing by viewModel.isPairingLoading.collectAsState()
    val hasToken by viewModel.hasBackendToken.collectAsState()

    var phoneInput by remember(session.phoneNumber) { mutableStateOf(session.phoneNumber) }
    var backendUrl by remember(session.backendUrl) { mutableStateOf(session.backendUrl.ifBlank { "http://127.0.0.1:8765" }) }
    var tokenInput by remember { mutableStateOf("") }

    val phoneCheck = remember(phoneInput) {
        if (phoneInput.isBlank()) null else SecurityUtils.validateAndNormalizePhone(phoneInput)
    }
    val previewPainter = if (LocalInspectionMode.current) painterResource(R.drawable.img_pairing_guide) else null

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                AsyncImage(
                    model = R.drawable.img_pairing_guide,
                    contentDescription = stringResource(R.string.cd_pairing_banner),
                    placeholder = previewPainter,
                    error = previewPainter,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(150.dp)
                )
            }
        }

        item {
            NexusCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text("Status Koneksi WhatsApp", style = MaterialTheme.typography.titleSmall)
                        if (connectedJid.isNotBlank() && status == ConnectionStatus.CONNECTED) {
                            Text(
                                "JID: $connectedJid",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    StatusPill(status = status)
                }

                if (!lastError.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = lastError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
        }

        // Phone Number Pairing Form (Primary Method - NO QR required!)
        item {
            NexusCard {
                SectionHeader(
                    "Pairing Nomor Telepon (Wajib)",
                    "Tidak menggunakan kode pairing palsu. Kode diambil langsung dari WhatsApp Multi-Device via backend Go whatsmeow."
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = phoneInput,
                    onValueChange = { phoneInput = it },
                    label = { Text("Nomor WhatsApp (+62...)") },
                    placeholder = { Text("+6281234567890") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    isError = phoneCheck != null && !phoneCheck.isValid,
                    supportingText = {
                        when {
                            phoneCheck == null -> Text("Mendukung format +62 atau 08xx (dikonversi otomatis ke 628xx).")
                            phoneCheck.isValid -> Text("Format valid: ${phoneCheck.formattedDisplay}", color = MaterialTheme.colorScheme.primary)
                            else -> Text(phoneCheck.errorMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("phone_number_input")
                )

                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = backendUrl,
                    onValueChange = { backendUrl = it },
                    label = { Text("URL Backend Go whatsmeow") },
                    placeholder = { Text("http://127.0.0.1:8765 atau https://bot.domain.com") },
                    singleLine = true,
                    supportingText = { Text("HTTP hanya diizinkan ke 127.0.0.1/localhost (Termux). Gunakan HTTPS untuk VPS remote.") },
                    modifier = Modifier.fillMaxWidth().testTag("backend_url_input")
                )

                Spacer(Modifier.height(8.dp))
                SecretInputField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = "Bearer Token Backend (Opsional)",
                    placeholder = "Masukkan token autentikasi backend",
                    isConfigured = hasToken
                )
                if (tokenInput.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = {
                        viewModel.saveBackendToken(tokenInput)
                        tokenInput = ""
                    }) {
                        Text("Simpan Token Terenkripsi")
                    }
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        viewModel.saveBackendUrl(backendUrl)
                        viewModel.requestPairing(phoneInput, backendUrl)
                    },
                    enabled = !isPairing && phoneCheck?.isValid == true,
                    modifier = Modifier.fillMaxWidth().height(50.dp).testTag("request_pairing_button")
                ) {
                    if (isPairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Meminta Pairing Code...")
                    } else {
                        Icon(Icons.Outlined.PhonelinkLock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Connect & Minta Pairing Code")
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.reconnect() },
                        modifier = Modifier.weight(1f).testTag("connection_reconnect_button")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reconnect")
                    }
                    OutlinedButton(
                        onClick = { viewModel.disconnect() },
                        modifier = Modifier.weight(1f).testTag("connection_disconnect_button")
                    ) {
                        Icon(Icons.Outlined.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Disconnect")
                    }
                }
            }
        }

        // Pairing Code Display Card
        if (pairingCode.isNotBlank()) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                "KODE PAIRING WHATSAPP",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = pairingCode,
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 4.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        IconButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Pairing Code", pairingCode))
                        }) {
                            Icon(
                                Icons.Outlined.ContentCopy,
                                contentDescription = stringResource(R.string.cd_copy_code),
                                tint = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }
            }
        }

        // Step-by-step instructions
        item {
            NexusCard {
                SectionHeader("Langkah Pairing Nomor Telepon")
                Spacer(Modifier.height(10.dp))
                val steps = listOf(
                    "1. Jalankan backend Go whatsmeow dari folder backend/ (Termux/VPS/Docker).",
                    "2. Masukkan nomor WhatsApp lengkap (+62...) lalu tekan Connect.",
                    "3. Buka WhatsApp di HP > Setelan > Perangkat Tertaut.",
                    "4. Pilih 'Tautkan dengan nomor telepon saja'.",
                    "5. Masukkan 8 karakter kode pairing yang tampil di aplikasi.",
                    "6. Tunggu status berubah menjadi CONNECTED (session otomatis tersimpan di SQLite backend)."
                )
                steps.forEach { step ->
                    Text(
                        step,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 3.dp)
                    )
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
