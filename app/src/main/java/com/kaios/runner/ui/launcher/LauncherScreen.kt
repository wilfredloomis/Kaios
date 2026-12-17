package com.kaios.runner.ui.launcher

import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.kaios.runner.compatibility.CompatibilityProfiles
import com.kaios.runner.data.InstalledApp
import com.kaios.runner.install.PackageImporter
import com.kaios.runner.ui.debug.DebugPanelActivity
import com.kaios.runner.ui.player.AppPlayerActivity
import com.kaios.runner.ui.settings.SettingsActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// KaiOS brand colours matching the Smart Touch wallpaper
private val KaiPurple      = Color(0xFF1A0066)   // deep indigo-purple
private val KaiPurpleMid   = Color(0xFF2D0080)   // mid purple
private val KaiTeal        = Color(0xFF00C8BE)   // teal accent
private val KaiRed         = Color(0xFFFF4040)   // notification dot red
private val KaiWhite       = Color.White
private val KaiWhiteDim    = Color(0xCCFFFFFF)   // 80% white for labels
private val KaiFabBg       = Color(0xFF3D00B0)   // FAB background

@Composable
fun LauncherScreen() {
    val context = LocalContext.current
    val viewModel: LauncherViewModel = viewModel()
    val apps by viewModel.apps.collectAsState(initial = emptyList())
    var selectedAppForManagement by remember { mutableStateOf<InstalledApp?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.init(context.applicationContext)
    }

    val zipPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { viewModel.importZip(context, it) }
    }

    // Full-screen wallpaper: purple base + teal curve in bottom-right (matches kaios-st-wallpaper)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .drawBehind {
                // Deep purple base
                drawRect(color = KaiPurple)
                // Teal curved blob bottom-right, matching the wallpaper shape
                val path = Path().apply {
                    val w = size.width
                    val h = size.height
                    moveTo(w, h * 0.58f)
                    cubicTo(
                        w * 0.85f, h * 0.52f,
                        w * 0.55f, h * 0.72f,
                        w * 0.30f, h
                    )
                    lineTo(w, h)
                    close()
                }
                drawPath(path, color = KaiTeal)
                // Subtle red notification dot (cosmetic, matches wallpaper)
                drawCircle(
                    color = KaiRed,
                    radius = size.width * 0.035f,
                    center = Offset(size.width * 0.38f, size.height * 0.34f)
                )
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
        ) {
            // ── Top bar ──────────────────────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    context.startActivity(Intent(context, SettingsActivity::class.java))
                }, modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Color(0x33FFFFFF))) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "Emulator settings",
                        tint = KaiWhite,
                        modifier = Modifier.size(26.dp)
                    )
                }
                IconButton(onClick = {
                    context.startActivity(Intent(context, DebugPanelActivity::class.java))
                }) {
                    Icon(
                        Icons.Default.BugReport,
                        contentDescription = "Debug",
                        tint = KaiWhiteDim,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // ── App grid or empty state ───────────────────────────────
            if (apps.isEmpty()) {
                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "No apps installed",
                            color = KaiWhite,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Tap + to import a KaiOS app",
                            color = KaiWhiteDim,
                            fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(4),
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(
                        start = 8.dp, end = 8.dp, top = 12.dp, bottom = 96.dp
                    ),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(apps) { app ->
                        KaiAppIcon(
                            app = app,
                            onClick = {
                                val intent = Intent(context, AppPlayerActivity::class.java).apply {
                                    putExtra("app_id", app.id)
                                }
                                context.startActivity(intent)
                            },
                            onLongClick = {
                                selectedAppForManagement = app
                            }
                        )
                    }
                }
            }
        }

        // ── FAB (bottom-center, KaiOS style) ─────────────────────────
        FloatingActionButton(
            onClick = { zipPicker.launch("application/zip") },
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 28.dp),
            containerColor = KaiFabBg,
            contentColor = KaiWhite,
            elevation = FloatingActionButtonDefaults.elevation(6.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Install App")
        }
    }

    // ── App management dialog ─────────────────────────────────────────
    selectedAppForManagement?.let { app ->
        AppManagementDialog(
            app = app,
            onDismiss = { selectedAppForManagement = null },
            onLaunch = {
                selectedAppForManagement = null
                val intent = Intent(context, AppPlayerActivity::class.java).apply {
                    putExtra("app_id", app.id)
                }
                context.startActivity(intent)
            },
            onClearData = {
                viewModel.clearAppData(context, app)
                selectedAppForManagement = null
            },
            onUninstall = {
                viewModel.deleteApp(context, app)
                selectedAppForManagement = null
            },
            onUpdateProfile = { newProfileId ->
                viewModel.updateAppProfile(context, app, newProfileId)
                selectedAppForManagement = null
            }
        )
    }
}

/**
 * KaiOS-style app icon: large rounded icon + label underneath,
 * displayed directly on the wallpaper (no card wrapper).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun KaiAppIcon(
    app: InstalledApp,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val icon by produceState<android.graphics.Bitmap?>(
        initialValue = null,
        key1 = app.iconPath,
        key2 = app.installPath
    ) {
        value = withContext(Dispatchers.IO) {
            val path = app.iconPath?.takeIf { java.io.File(it).isFile }
                ?: PackageImporter.findInstalledIcon(app.installPath)
            path?.let(BitmapFactory::decodeFile)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            ),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        // Icon container: rounded square, semi-transparent dark backing when no icon
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(
                    if (icon == null)
                        Color(0x33FFFFFF)   // translucent white fallback
                    else
                        Color.Transparent
                ),
            contentAlignment = Alignment.Center
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon!!.asImageBitmap(),
                    contentDescription = "${app.name} icon",
                    modifier = Modifier
                        .fillMaxSize()
                        .clip(RoundedCornerShape(14.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                // Fallback: initial letter with teal background
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(KaiTeal.copy(alpha = 0.75f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = app.name.firstOrNull()?.uppercase() ?: "?",
                        color = KaiWhite,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }

        // App label
        Text(
            text = app.name.ifBlank { "Unnamed" },
            color = KaiWhite,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            lineHeight = 13.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppManagementDialog(
    app: InstalledApp,
    onDismiss: () -> Unit,
    onLaunch: () -> Unit,
    onClearData: () -> Unit,
    onUninstall: () -> Unit,
    onUpdateProfile: (String) -> Unit
) {
    var expandedProfileDropdown by remember { mutableStateOf(false) }
    var selectedProfileId by remember { mutableStateOf(app.profile) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF1E0070),
        titleContentColor = KaiWhite,
        textContentColor = KaiWhiteDim,
        title = {
            Text(
                text = app.name,
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(text = "Version: ${app.version}", fontSize = 13.sp)
                Text(text = "Origin: ${app.origin}", fontSize = 13.sp)
                Text(text = "Trust Level: ${app.trustLevel}", fontSize = 13.sp)
                Text(text = "Manifest Type: ${app.manifestType}", fontSize = 13.sp)
                if (app.declaredPermissions.isNotBlank()) {
                    Text(
                        text = "Permissions: ${app.declaredPermissions}",
                        fontSize = 12.sp,
                        color = KaiWhiteDim
                    )
                }

                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "Compatibility Profile:",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = KaiWhite
                )

                Box(modifier = Modifier.fillMaxWidth()) {
                    val currentProfileName =
                        CompatibilityProfiles.fromId(selectedProfileId)?.name ?: selectedProfileId
                    OutlinedButton(
                        onClick = { expandedProfileDropdown = true },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = KaiTeal)
                    ) {
                        Text(text = "Profile: $currentProfileName")
                    }
                    androidx.compose.material3.DropdownMenu(
                        expanded = expandedProfileDropdown,
                        onDismissRequest = { expandedProfileDropdown = false },
                        containerColor = Color(0xFF2D0080)
                    ) {
                        CompatibilityProfiles.all.forEach { profile ->
                            DropdownMenuItem(
                                text = { Text(profile.name, color = KaiWhite) },
                                onClick = {
                                    selectedProfileId = profile.id
                                    expandedProfileDropdown = false
                                    onUpdateProfile(profile.id)
                                }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Button(
                    onClick = onLaunch,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = KaiTeal,
                        contentColor = KaiPurple
                    )
                ) {
                    Text("Launch App", fontWeight = FontWeight.Bold)
                }

                OutlinedButton(
                    onClick = onClearData,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = KaiWhiteDim)
                ) {
                    Text("Clear App Data")
                }

                Button(
                    onClick = onUninstall,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFCC0000),
                        contentColor = KaiWhite
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Uninstall App")
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = KaiWhiteDim)
            }
        }
    )
}
