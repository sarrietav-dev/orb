package dev.orb.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.orb.gliff.KeyStoreCredentialStore
import dev.orb.gliff.SshKeyTools
import dev.orb.gliff.SshTransportSpike
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
fun AddComputerScreen(
    existingHosts: List<KeyStoreCredentialStore.HostProfile>,
    store: KeyStoreCredentialStore,
    onConnect: (KeyStoreCredentialStore.HostProfile) -> Unit,
    initialError: String? = null,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var savedHosts by remember(existingHosts) { mutableStateOf(existingHosts) }
    var label by remember { mutableStateOf("Omarchy Desktop") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("22") }
    var user by remember { mutableStateOf("sebas") }
    var output by remember { mutableStateOf("auto") }
    var privateKeyPem by remember { mutableStateOf("") }
    var publicKeyLine by remember { mutableStateOf<String?>(null) }
    var copiedNotice by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf(initialError) }
    var probing by remember { mutableStateOf(false) }
    var pendingFingerprint by remember { mutableStateOf<String?>(null) }
    var validatedPrivateKeyPem by remember { mutableStateOf<String?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(OrbColors.Background)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = OrbColors.Surface,
            tonalElevation = 2.dp,
        ) {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Orb", fontSize = 26.sp, fontWeight = FontWeight.Bold, color = OrbColors.TextPrimary)
                Text(
                    "Connect directly to your Omarchy/Hyprland desktop over SSH (LAN or Tailscale). No cloud relay.",
                    fontSize = 13.sp,
                    color = OrbColors.TextSecondary,
                )

                if (savedHosts.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Saved Computers", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OrbColors.TextSecondary)
                    savedHosts.forEach { profile ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = { onConnect(profile) },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(profile.label, color = OrbColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${profile.user}@${profile.host}:${profile.port}",
                                        fontSize = 11.sp,
                                        color = OrbColors.TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            TextButton(
                                onClick = {
                                    store.deleteHost(profile.id)
                                    savedHosts = store.loadHosts()
                                },
                                modifier = Modifier.testTag("btn_delete_host"),
                            ) {
                                Text("✕", color = OrbColors.Danger, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Text("Add Computer", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = OrbColors.TextPrimary)

                OutlinedTextField(value = label, onValueChange = { label = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(
                        value = host,
                        onValueChange = { host = it.trim() },
                        label = { Text("Host / MagicDNS") },
                        placeholder = { Text("omarchy.tailnet.ts.net") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("input_host"),
                    )
                    OutlinedTextField(
                        value = port,
                        onValueChange = { port = it.filter(Char::isDigit) },
                        label = { Text("Port") },
                        singleLine = true,
                        modifier = Modifier.widthIn(min = 84.dp),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedTextField(value = user, onValueChange = { user = it.trim() }, label = { Text("SSH User") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = output, onValueChange = { output = it.trim() }, label = { Text("Output") }, singleLine = true, modifier = Modifier.weight(1f))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("SSH Client Key (Ed25519)", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OrbColors.TextSecondary)
                    TextButton(
                        onClick = {
                            errorMsg = null
                            copiedNotice = false
                            val kp = SshKeyTools.generateEd25519KeyPair("orb-android")
                            privateKeyPem = kp.privateKeyPem
                            publicKeyLine = kp.publicKeyLine
                            validatedPrivateKeyPem = kp.privateKeyPem
                        },
                        modifier = Modifier.testTag("btn_generate_key"),
                    ) {
                        Text("Generate Ed25519 Key", color = OrbColors.Accent, fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                    }
                }

                OutlinedTextField(
                    value = privateKeyPem,
                    onValueChange = {
                        privateKeyPem = it
                        validatedPrivateKeyPem = null
                        copiedNotice = false
                        if (it.isBlank()) publicKeyLine = null
                    },
                    label = { Text("Ed25519 Private Key (OpenSSH PEM)") },
                    placeholder = { Text("Tap Generate Ed25519 Key or paste private key") },
                    modifier = Modifier.fillMaxWidth().height(92.dp),
                    maxLines = 4,
                )

                publicKeyLine?.let { pub ->
                    Surface(
                        color = Color(0xFF15241C),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "Public key (add to ~/.ssh/authorized_keys on Omarchy):",
                                fontSize = 11.sp,
                                color = OrbColors.Success,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                pub,
                                fontSize = 10.sp,
                                color = OrbColors.TextPrimary,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    if (copiedNotice) "Copied! Append to authorized_keys." else "echo '<key>' >> ~/.ssh/authorized_keys",
                                    fontSize = 10.sp,
                                    color = if (copiedNotice) OrbColors.Success else OrbColors.TextSecondary,
                                    fontFamily = FontFamily.Monospace,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = {
                                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("Orb SSH Public Key", pub))
                                    copiedNotice = true
                                }) {
                                    Text("Copy Public Key", fontSize = 11.sp, color = OrbColors.Accent, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }

                errorMsg?.let {
                    Text(it, color = OrbColors.Danger, fontSize = 12.sp)
                }

                Button(
                    enabled = !probing && host.isNotBlank() && user.isNotBlank() && privateKeyPem.isNotBlank(),
                    onClick = {
                        errorMsg = null
                        val keyCheck = SshKeyTools.normalizeAndValidatePrivateKeyPem(privateKeyPem, "orb-android")
                        if (keyCheck.isFailure) {
                            errorMsg = keyCheck.exceptionOrNull()?.message ?: "Invalid SSH private key"
                            return@Button
                        }
                        val norm = keyCheck.getOrThrow()
                        privateKeyPem = norm.privateKeyPem
                        publicKeyLine = norm.publicKeyLine
                        validatedPrivateKeyPem = norm.privateKeyPem

                        probing = true
                        val p = port.toIntOrNull() ?: 22
                        scope.launch {
                            try {
                                val fp = withContext(Dispatchers.IO) {
                                    SshTransportSpike.fetchHostKeyFingerprint(host, p)
                                }
                                pendingFingerprint = fp
                            } catch (t: Throwable) {
                                errorMsg = "Host key check failed: ${t.message}"
                            } finally {
                                probing = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(48.dp).testTag("btn_verify_host"),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OrbColors.Accent),
                ) {
                    Text(if (probing) "Reading host key…" else "Verify Host Key & Connect", fontWeight = FontWeight.SemiBold)
                }

                Text(
                    "Host check: run `orbctl doctor` on Omarchy to confirm Hyprland, Gliff, and active agents.",
                    fontSize = 11.sp,
                    color = OrbColors.TextSecondary,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }

    pendingFingerprint?.let { fp ->
        AlertDialog(
            onDismissRequest = { pendingFingerprint = null },
            containerColor = OrbColors.SurfaceElevated,
            title = { Text("Verify SSH Host Key", color = OrbColors.TextPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Confirm this fingerprint matches `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on $host:",
                        color = OrbColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                    Surface(color = OrbColors.Background, shape = RoundedCornerShape(8.dp)) {
                        Text(
                            fp,
                            modifier = Modifier.padding(10.dp),
                            color = OrbColors.Success,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                    Text(
                        "Orb will refuse future connections if this host key ever changes.",
                        color = OrbColors.Warning,
                        fontSize = 11.sp,
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    val id = UUID.randomUUID().toString()
                    val pemToSave = validatedPrivateKeyPem ?: privateKeyPem
                    val keyPath = store.importPrivateKeyPem(id, pemToSave)
                    val profile = KeyStoreCredentialStore.HostProfile(
                        id = id,
                        label = label.ifBlank { host },
                        host = host,
                        port = port.toIntOrNull() ?: 22,
                        user = user,
                        pinnedHostKeySha256 = fp,
                        output = output.ifBlank { "auto" },
                        privateKeyPath = keyPath,
                    )
                    val updated = store.loadHosts() + profile
                    store.saveHosts(updated)
                    savedHosts = updated
                    store.setLastHostId(id)
                    pendingFingerprint = null
                    onConnect(profile)
                }) {
                    Text("Trust & Connect")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingFingerprint = null }) {
                    Text("Cancel")
                }
            },
        )
    }
}
