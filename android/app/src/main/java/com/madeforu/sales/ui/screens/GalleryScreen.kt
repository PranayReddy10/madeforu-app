@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.madeforu.sales.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.madeforu.sales.core.ApiResult
import com.madeforu.sales.core.isAuthFailure
import com.madeforu.sales.data.GalleryFolder
import com.madeforu.sales.data.GalleryFiles
import com.madeforu.sales.data.GalleryFolderPage
import com.madeforu.sales.data.GalleryItem
import com.madeforu.sales.data.Repository
import com.madeforu.sales.ui.components.BackButton
import com.madeforu.sales.ui.components.Button
import com.madeforu.sales.ui.components.Card
import com.madeforu.sales.ui.components.ChipRow
import com.madeforu.sales.ui.components.ErrorBanner
import com.madeforu.sales.ui.components.LoadingBox
import com.madeforu.sales.ui.components.ModalBottomSheet
import com.madeforu.sales.ui.components.OutlinedTextField
import com.madeforu.sales.ui.components.TopAppBar
import com.madeforu.sales.ui.theme.BrandGradient
import com.madeforu.sales.ui.theme.negativeColor
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/*
 * The team photo library, laid out like a phone's gallery: every photo
 * and video newest first in a tight grid with a heading per day, albums
 * with covers, a black full-screen viewer that swipes, double-tap zoom,
 * videos that play, uploads straight from the phone's photo picker, and
 * folders locked with a password. The web app's Photos screen is the
 * same thing (sale/app/app.js), and the server is sale/api/gallery.php.
 */

/** Photos (everything, by day) or Folders (albums). */
@Composable
fun GalleryScreen(
    repository: Repository,
    startOnFolders: Boolean,
    onOpenFolder: (String) -> Unit,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val snackbar = remember { SnackbarHostState() }
    var folders by remember { mutableStateOf(startOnFolders) }
    var kind by remember { mutableStateOf("") }
    var ready by remember { mutableStateOf<Boolean?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var root by remember { mutableStateOf<GalleryFolderPage?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    var newFolder by remember { mutableStateOf(false) }
    val uploads = rememberUploader(repository, "") { reloadKey++ }

    fun fail(r: ApiResult.Failure) { if (r.isAuthFailure()) onSessionExpired() else error = r.message }

    LaunchedEffect(Unit) {
        val (ok, why) = galleryPrepare(repository) { notice = it }
        notice = why
        ready = ok
    }
    LaunchedEffect(ready, folders, reloadKey) {
        if (ready == true && folders) {
            when (val r = repository.gallery.folder("")) {
                is ApiResult.Success -> { root = r.value; error = null }
                is ApiResult.Failure -> fail(r)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Photos") },
                navigationIcon = { BackButton(onClick = onBack) },
                actions = {
                    if (ready == true) {
                        IconButton(onClick = uploads.pick) { Icon(Icons.Filled.Upload, contentDescription = "Add photos and videos") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            when (ready) {
                null -> Preparing(notice)
                false -> NotSetUp(notice)
                true -> {
                    Tabs(folders) { folders = it }
                    error?.let { ErrorBanner(it, Modifier.padding(horizontal = 16.dp)) { error = null; reloadKey++ } }
                    if (!folders) {
                        ChipRow(
                            options = listOf("" to "All", "image" to "Photos", "video" to "Videos"),
                            selected = kind,
                            onSelect = { kind = it },
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                        PhotoGrid(
                            key = "$kind/$reloadKey",
                            load = { after -> repository.gallery.items(null, kind, after) },
                            repository = repository,
                            empty = "No photos or videos yet. Tap the upload button to add some.",
                            onFail = ::fail,
                            onChanged = { reloadKey++ },
                            snackbar = snackbar,
                        )
                    } else {
                        val page = root
                        if (page == null) LoadingBox() else AlbumGrid(
                            folders = page.folders,
                            loose = page.items.firstOrNull()?.let { it to page.items.size },
                            onOpen = onOpenFolder,
                            onNew = { newFolder = true },
                        )
                    }
                }
            }
        }
    }

    uploads.Sheet()
    if (newFolder) {
        NewFolderDialog(onDismiss = { newFolder = false }) { name ->
            when (val r = repository.gallery.createFolder("", name)) {
                is ApiResult.Success -> { newFolder = false; onOpenFolder(r.value); null }
                is ApiResult.Failure -> r.message
            }
        }
    }
}

/** One folder: its folders, then its photos and videos. */
@Composable
fun GalleryFolderScreen(
    repository: Repository,
    path: String,
    onOpenFolder: (String) -> Unit,
    onBack: () -> Unit,
    onSessionExpired: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var page by remember { mutableStateOf<GalleryFolderPage?>(null) }
    var locked by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reloadKey by remember { mutableStateOf(0) }
    // Bumped when a fresh page has ARRIVED, so the grid restarts with the
    // new first page rather than the one it had before the reload.
    var version by remember { mutableStateOf(0) }
    var menu by remember { mutableStateOf(false) }
    var dialog by remember { mutableStateOf<String?>(null) }   // unlock | lock | change | remove | folder
    val uploads = rememberUploader(repository, path) { reloadKey++ }
    val title = if (path.isEmpty()) "Not in a folder" else path.trimEnd('/').substringAfterLast('/')

    fun say(text: String) { scope.launch { snackbar.showSnackbar(text) } }

    LaunchedEffect(reloadKey) {
        when (val r = repository.gallery.folder(path)) {
            is ApiResult.Success -> { page = r.value; locked = null; error = null; version++ }
            is ApiResult.Failure -> when {
                r.isAuthFailure() -> onSessionExpired()
                r.code == "locked" -> { locked = r.message; dialog = "unlock" }
                else -> error = r.message
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = { BackButton(onClick = onBack) },
                actions = {
                    if (page != null) {
                        IconButton(onClick = uploads.pick) { Icon(Icons.Filled.Upload, contentDescription = "Add photos and videos") }
                        Box {
                            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "More") }
                            FolderMenu(
                                expanded = menu,
                                page = page,
                                onDismiss = { menu = false },
                                onAction = { action ->
                                    menu = false
                                    when (action) {
                                        "upload" -> uploads.pick()
                                        "relock" -> scope.launch {
                                            repository.gallery.relock(path)
                                            onBack()
                                        }
                                        "delete" -> scope.launch {
                                            when (val r = repository.gallery.deleteFolder(path)) {
                                                is ApiResult.Success -> onBack()
                                                is ApiResult.Failure -> say(r.message)
                                            }
                                        }
                                        else -> dialog = action
                                    }
                                },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            error?.let { ErrorBanner(it, Modifier.padding(horizontal = 16.dp)) { error = null; reloadKey++ } }
            val current = page
            when {
                locked != null -> LockedCard(locked.orEmpty()) { dialog = "unlock" }
                current == null && error == null -> LoadingBox()
                current != null -> {
                    if (current.crumbs.size > 1) {
                        Text(
                            "Photos › " + current.crumbs.joinToString(" › ") { it.name },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )
                    }
                    PhotoGrid(
                        key = "$path/$version",
                        load = { after ->
                            if (after.isEmpty()) ApiResult.Success(com.madeforu.sales.data.GalleryPage(current.items, current.next))
                            else repository.gallery.items(path, "", after)
                        },
                        repository = repository,
                        empty = if (current.folders.isEmpty()) "This folder is empty. Tap the upload button to add photos and videos." else "",
                        onFail = { r -> if (r.isAuthFailure()) onSessionExpired() else error = r.message },
                        onChanged = { reloadKey++ },
                        snackbar = snackbar,
                        header = {
                            if (current.locked) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    OpenLockBanner { scope.launch { repository.gallery.relock(path); onBack() } }
                                }
                            }
                            if (current.folders.isNotEmpty()) {
                                item(span = { GridItemSpan(maxLineSpan) }) {
                                    Column(Modifier.padding(bottom = 8.dp)) {
                                        current.folders.chunked(2).forEach { pair ->
                                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                                                pair.forEach { f -> AlbumTile(f, Modifier.weight(1f)) { onOpenFolder(f.path) } }
                                                if (pair.size == 1) Spacer(Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    uploads.Sheet()
    when (dialog) {
        "unlock" -> PasswordDialog(
            title = "Locked folder",
            text = "Enter the password for \"$title\". It stays open on this phone for 30 minutes.",
            labels = listOf("Password"),
            confirm = "Open folder",
            onDismiss = { dialog = null; if (page == null) onBack() },
        ) { v ->
            when (val r = repository.gallery.unlock(path, v[0])) {
                is ApiResult.Success -> { dialog = null; reloadKey++; null }
                is ApiResult.Failure -> r.message
            }
        }
        "lock" -> PasswordDialog(
            title = "Lock this folder",
            text = "Everyone will need this password to open \"$title\". Its photos also stop showing under All photos.",
            labels = listOf("New password", "Type it again"),
            confirm = "Lock folder",
            onDismiss = { dialog = null },
        ) { v ->
            if (v[0] != v[1]) "The two passwords are not the same."
            else when (val r = repository.gallery.lock(path, v[0])) {
                is ApiResult.Success -> { dialog = null; say(r.value); reloadKey++; null }
                is ApiResult.Failure -> r.message
            }
        }
        "change" -> PasswordDialog(
            title = "Change password",
            text = "Everyone who has the folder open will need the new password.",
            labels = listOf("Current password", "New password", "Type the new one again"),
            confirm = "Change password",
            onDismiss = { dialog = null },
        ) { v ->
            if (v[1] != v[2]) "The two new passwords are not the same."
            else when (val r = repository.gallery.changePassword(path, v[0], v[1])) {
                is ApiResult.Success -> { dialog = null; say(r.value); onBack(); null }
                is ApiResult.Failure -> r.message
            }
        }
        "remove" -> PasswordDialog(
            title = "Remove the lock",
            text = "Anyone in the team will be able to open this folder again.",
            labels = listOf("Current password"),
            confirm = "Remove lock",
            onDismiss = { dialog = null },
        ) { v ->
            when (val r = repository.gallery.removeLock(path, v[0])) {
                is ApiResult.Success -> { dialog = null; say(r.value); reloadKey++; null }
                is ApiResult.Failure -> r.message
            }
        }
        "folder" -> NewFolderDialog(onDismiss = { dialog = null }) { name ->
            when (val r = repository.gallery.createFolder(path, name)) {
                is ApiResult.Success -> { dialog = null; onOpenFolder(r.value); null }
                is ApiResult.Failure -> r.message
            }
        }
    }
}

// ── Getting ready ───────────────────────────────────────────────────────

/**
 * Is the library set up, and has it been read? The first time, reading a
 * big Space takes a few rounds; `progress` says how far it has got.
 * Returns (ready, why-not).
 */
private suspend fun galleryPrepare(repository: Repository, progress: (String) -> Unit): Pair<Boolean, String?> {
    val status = when (val r = repository.gallery.status()) {
        is ApiResult.Success -> r.value
        is ApiResult.Failure -> return false to r.message
    }
    if (!status.ready) return false to null
    if (status.syncedAt == null) {
        progress("Reading the library for the first time…")
        repeat(200) {
            when (val r = repository.gallery.sync()) {
                is ApiResult.Success -> {
                    if (r.value.done) return true to null
                    progress("Reading the library for the first time… ${r.value.total} files so far")
                }
                is ApiResult.Failure -> return false to r.message
            }
        }
    }
    return true to null
}

@Composable
private fun NotSetUp(why: String?) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Filled.PhotoLibrary, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(10.dp))
        Text(
            if (why == null) "The photo library is not set up yet" else "The photo library could not be opened",
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            why ?: "On the website open Photo library and enter the DigitalOcean Spaces keys.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** A spinner, and what it is waiting for (the first read of a big Space takes a while). */
@Composable
private fun Preparing(note: String?) {
    Column(
        Modifier.fillMaxWidth().padding(top = 48.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        CircularProgressIndicator()
        if (note != null) {
            Spacer(Modifier.height(14.dp))
            Text(
                note,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** The web app's Photos | Folders switch. */
@Composable
private fun Tabs(folders: Boolean, onPick: (Boolean) -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(4.dp)) {
            listOf(false to "Photos", true to "Folders").forEach { (value, label) ->
                val on = value == folders
                Surface(
                    onClick = { onPick(value) },
                    shape = RoundedCornerShape(50),
                    color = if (on) MaterialTheme.colorScheme.primary else Color.Transparent,
                    contentColor = if (on) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        label,
                        style = MaterialTheme.typography.titleSmall,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(vertical = 9.dp),
                    )
                }
            }
        }
    }
}

// ── Albums ──────────────────────────────────────────────────────────────

@Composable
private fun AlbumGrid(
    folders: List<GalleryFolder>,
    loose: Pair<GalleryItem, Int>?,
    onOpen: (String) -> Unit,
    onNew: () -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Adaptive(150.dp),
        contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(folders.size) { i -> AlbumTile(folders[i]) { onOpen(folders[i].path) } }
        if (loose != null) {
            item {
                AlbumTile(
                    GalleryFolder(path = "", name = "Not in a folder", photos = loose.second, cover = loose.first.thumb),
                ) { onOpen("") }
            }
        }
        item {
            Column(Modifier.clickable { onNew() }) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(18.dp))
                        .border(2.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(18.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(32.dp))
                }
                Text("New folder", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 7.dp))
            }
        }
    }
}

/** A cover, the name and what is inside, as a phone lists its albums. */
@Composable
private fun AlbumTile(f: GalleryFolder, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Column(modifier.clickable { onClick() }) {
        Card(shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth().aspectRatio(1f)) {
            Box(
                Modifier
                    .fillMaxSize()
                    .then(if (f.shut) Modifier.background(Brush.linearGradient(BrandGradient)) else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    f.shut -> Icon(Icons.Filled.Lock, contentDescription = "Locked", tint = Color.White, modifier = Modifier.size(34.dp))
                    f.cover != null -> AsyncImage(
                        model = f.cover,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    else -> Icon(
                        if (f.coverKind == "video") Icons.Filled.PlayArrow else Icons.Filled.Folder,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(34.dp),
                    )
                }
                if (f.locked && !f.shut) {
                    Box(
                        Modifier.align(Alignment.TopStart).padding(8.dp).size(26.dp).clip(CircleShape).background(Color(0x80000000)),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.LockOpen, contentDescription = "Open", tint = Color.White, modifier = Modifier.size(14.dp)) }
                }
            }
        }
        Text(
            f.name,
            style = MaterialTheme.typography.titleSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 7.dp),
        )
        Text(f.countText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun LockedCard(message: String, onEnter: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Column(
            Modifier.fillMaxWidth().padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Filled.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(44.dp))
            Spacer(Modifier.height(10.dp))
            Text(message, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            Spacer(Modifier.height(16.dp))
            Button(onClick = onEnter, modifier = Modifier.fillMaxWidth()) { Text("Enter password") }
        }
    }
}

@Composable
private fun OpenLockBanner(onLockNow: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
    ) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.LockOpen, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            Text("Locked folder, open on this phone for now.", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            TextButton(onClick = onLockNow) { Text("Lock now") }
        }
    }
}

@Composable
private fun FolderMenu(
    expanded: Boolean,
    page: GalleryFolderPage?,
    onDismiss: () -> Unit,
    onAction: (String) -> Unit,
) {
    val p = page ?: return
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(text = { Text("Add photos & videos") }, leadingIcon = { Icon(Icons.Filled.Upload, null) }, onClick = { onAction("upload") })
        DropdownMenuItem(text = { Text("New folder inside") }, leadingIcon = { Icon(Icons.Filled.CreateNewFolder, null) }, onClick = { onAction("folder") })
        if (p.path.isNotEmpty()) {
            if (!p.locked) {
                DropdownMenuItem(text = { Text("Lock with a password") }, leadingIcon = { Icon(Icons.Filled.Lock, null) }, onClick = { onAction("lock") })
            } else {
                DropdownMenuItem(text = { Text("Lock now on this phone") }, leadingIcon = { Icon(Icons.Filled.Lock, null) }, onClick = { onAction("relock") })
                DropdownMenuItem(text = { Text("Change password") }, leadingIcon = { Icon(Icons.Filled.Password, null) }, onClick = { onAction("change") })
                DropdownMenuItem(text = { Text("Remove the lock") }, leadingIcon = { Icon(Icons.Filled.LockOpen, null) }, onClick = { onAction("remove") })
            }
            if (p.items.isEmpty() && p.folders.isEmpty()) {
                DropdownMenuItem(
                    text = { Text("Delete this folder", color = negativeColor()) },
                    leadingIcon = { Icon(Icons.Filled.Delete, null, tint = negativeColor()) },
                    onClick = { onAction("delete") },
                )
            }
        }
    }
}

// ── The grid ────────────────────────────────────────────────────────────

/**
 * Photos and videos in a tight square grid with a heading per day,
 * loading the next page as the end comes into view. Tapping one opens
 * the viewer over this list.
 */
@Composable
private fun PhotoGrid(
    key: String,
    load: suspend (String) -> ApiResult<com.madeforu.sales.data.GalleryPage>,
    repository: Repository,
    empty: String,
    onFail: (ApiResult.Failure) -> Unit,
    onChanged: () -> Unit,
    snackbar: SnackbarHostState,
    header: LazyGridScope.() -> Unit = {},
) {
    val items = remember(key) { mutableStateListOf<GalleryItem>() }
    var next by remember(key) { mutableStateOf("") }
    var done by remember(key) { mutableStateOf(false) }
    var busy by remember(key) { mutableStateOf(false) }
    var viewing by remember { mutableStateOf<Int?>(null) }
    var deletedSome by remember { mutableStateOf(false) }
    val grid = rememberLazyGridState()

    suspend fun more() {
        if (busy || done) return
        busy = true
        when (val r = load(next)) {
            is ApiResult.Success -> {
                items.addAll(r.value.items)
                next = r.value.next.orEmpty()
                done = r.value.next == null
            }
            is ApiResult.Failure -> { done = true; onFail(r) }
        }
        busy = false
    }

    LaunchedEffect(key) { more() }
    // Near the end of what is loaded: fetch the next page.
    LaunchedEffect(key, grid) {
        snapshotFlow { (grid.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) to grid.layoutInfo.totalItemsCount }
            .distinctUntilChanged()
            .collect { (last, total) -> if (total > 0 && last >= total - 12) more() }
    }

    // The list with a heading wherever the day changes.
    val rows = remember(items.size, key) {
        val out = mutableListOf<Pair<String?, Int>>()   // (heading, -1) or (null, item index)
        var day: String? = null
        items.forEachIndexed { i, it ->
            if (it.day != day) { day = it.day; out.add(dayLabel(it.day) to -1) }
            out.add(null to i)
        }
        out
    }

    LazyVerticalGrid(
        state = grid,
        columns = GridCells.Adaptive(108.dp),
        contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, 24.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        header()
        rows.forEach { (heading, index) ->
            if (heading != null) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(heading, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(start = 2.dp, top = 12.dp, bottom = 5.dp))
                }
            } else {
                item { PhotoCell(items[index], repository) { viewing = index } }
            }
        }
        if (busy) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Box(Modifier.fillMaxWidth().padding(18.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 2.5.dp)
                }
            }
        }
        if (done && items.isEmpty() && empty.isNotEmpty()) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Text(
                    empty,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(vertical = 40.dp, horizontal = 12.dp),
                )
            }
        }
    }

    // The list already lost a deleted file; the screen refreshes (counts,
    // covers) once the viewer is closed, not underneath it.
    viewing?.let { start ->
        MediaViewer(
            items = items,
            start = start,
            repository = repository,
            onDismiss = {
                viewing = null
                if (deletedSome) { deletedSome = false; onChanged() }
            },
            onDeleted = { deletedSome = true },
            snackbar = snackbar,
        )
    }
}

@Composable
private fun PhotoCell(item: GalleryItem, repository: Repository, onClick: () -> Unit) {
    // A video with no preview: take a frame from it once it is on screen,
    // show it, and save it to the library for every other phone.
    var frame by remember(item.id) { mutableStateOf<android.graphics.Bitmap?>(null) }
    if (item.isVideo && item.thumb == null) {
        LaunchedEffect(item.id) {
            if (!VideoFrames.tried.add(item.id)) return@LaunchedEffect
            val preview = VideoFrames.gate.withPermit {
                withContext(Dispatchers.IO) { GalleryFiles.remoteVideoPreview(item.url) }
            } ?: return@LaunchedEffect
            frame = withContext(Dispatchers.Default) {
                android.graphics.BitmapFactory.decodeByteArray(preview.jpeg, 0, preview.jpeg.size)
            }
            repository.gallery.saveThumb(item.id, preview.jpeg)
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .background(MaterialTheme.colorScheme.outlineVariant)
            .clickable { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        val shot = frame
        if (item.thumb != null) {
            AsyncImage(
                model = item.thumb,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (shot != null) {
            Image(
                bitmap = shot.asImageBitmap(),
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Icon(
                if (item.isVideo) Icons.Filled.PlayArrow else Icons.Filled.PhotoLibrary,
                contentDescription = item.name,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (item.isVideo) {
            Box(
                Modifier.align(Alignment.BottomEnd).padding(6.dp).size(24.dp).clip(CircleShape).background(Color(0x8C000000)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.PlayArrow, contentDescription = "Video", tint = Color.White, modifier = Modifier.size(16.dp)) }
        }
    }
}

/** Two video frames at a time, and each video tried once per run of the app. */
private object VideoFrames {
    val gate = Semaphore(2)
    val tried: MutableSet<Int> = java.util.Collections.synchronizedSet(HashSet())
}

/** "Today", "Yesterday", "Mon, 30 Nov", or with the year when it is not this one. */
private fun dayLabel(day: String): String = try {
    // Calendar rather than java.time: java.time needs Android 8, and the
    // app still runs on Android 7.
    val iso = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)
    val d = Calendar.getInstance().apply { time = iso.parse(day) ?: throw IllegalArgumentException(day) }
    val today = Calendar.getInstance()
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    fun same(a: Calendar, b: Calendar) =
        a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    when {
        same(d, today) -> "Today"
        same(d, yesterday) -> "Yesterday"
        d.get(Calendar.YEAR) == today.get(Calendar.YEAR) -> SimpleDateFormat("EEE, d MMM", Locale.ENGLISH).format(d.time)
        else -> SimpleDateFormat("EEE, d MMM yyyy", Locale.ENGLISH).format(d.time)
    }
} catch (e: Exception) {
    day
}

// ── The viewer ──────────────────────────────────────────────────────────

/**
 * Full screen and black, as a phone shows a photo: swipe between them,
 * double-tap to zoom (and drag or pinch while zoomed), tap to hide the
 * bars; videos play. Back closes it.
 */
@Composable
private fun MediaViewer(
    items: MutableList<GalleryItem>,
    start: Int,
    repository: Repository,
    onDismiss: () -> Unit,
    onDeleted: () -> Unit,
    snackbar: SnackbarHostState,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(initialPage = start.coerceIn(0, (items.size - 1).coerceAtLeast(0))) { items.size }
    var bars by remember { mutableStateOf(true) }
    var zoomed by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, userScrollEnabled = !zoomed, modifier = Modifier.fillMaxSize()) { page ->
                val item = items.getOrNull(page) ?: return@HorizontalPager
                if (item.isVideo) {
                    if (page == pager.currentPage) VideoPlayer(item) else VideoPoster(item)
                } else {
                    ZoomableImage(item, onTap = { bars = !bars }, onZoom = { zoomed = it })
                }
            }

            val current = items.getOrNull(pager.currentPage)
            if (bars && current != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Filled.Close, contentDescription = "Close", tint = Color.White) }
                    Column(Modifier.weight(1f)) {
                        Text(current.name, color = Color.White, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            dayLabel(current.day) + " · " + current.takenAt.drop(11).take(5) + (current.by?.let { " · $it" } ?: ""),
                            color = Color.White.copy(alpha = 0.75f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text("${pager.currentPage + 1} / ${items.size}", color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.width(8.dp))
                }
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0x99000000))))
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    ViewerAction(Icons.Filled.Share, "Share") {
                        scope.launch {
                            when (val r = repository.gallery.share(current.id)) {
                                is ApiResult.Success -> {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, current.name)
                                        putExtra(Intent.EXTRA_TEXT, r.value.url)
                                    }
                                    context.startActivity(Intent.createChooser(send, "Share a 7-day link").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                }
                                is ApiResult.Failure -> snackbar.showSnackbar(r.message)
                            }
                        }
                    }
                    ViewerAction(Icons.Filled.Download, "Download") {
                        scope.launch {
                            when (val r = repository.gallery.share(current.id)) {
                                is ApiResult.Success -> try {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.value.download)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                } catch (e: Exception) {
                                    snackbar.showSnackbar("No browser on this phone to download with.")
                                }
                                is ApiResult.Failure -> snackbar.showSnackbar(r.message)
                            }
                        }
                    }
                    ViewerAction(Icons.Filled.Info, "Details") { info = true }
                    ViewerAction(Icons.Filled.Delete, "Delete") { confirmDelete = true }
                }
            }

            if (info && current != null) {
                AlertDialog(
                    onDismissRequest = { info = false },
                    confirmButton = { TextButton(onClick = { info = false }) { Text("Close") } },
                    title = { Text(current.name) },
                    text = {
                        Column {
                            Text(sizeText(current.size))
                            if ((current.width ?: 0) > 0) Text("${current.width} × ${current.height}")
                            Text(if (current.folder.isEmpty()) "Not in a folder" else "In " + current.folder.trimEnd('/'))
                            Text("Taken " + dayLabel(current.day) + ", " + current.takenAt.drop(11).take(5))
                            current.by?.let { Text("Added by $it") }
                        }
                    },
                )
            }
            if (confirmDelete && current != null) {
                AlertDialog(
                    onDismissRequest = { confirmDelete = false },
                    title = { Text("Delete for everyone?") },
                    text = { Text("\"${current.name}\" will be removed from the team library. This cannot be undone.") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmDelete = false
                            scope.launch {
                                when (val r = repository.gallery.delete(current.id)) {
                                    is ApiResult.Success -> {
                                        snackbar.showSnackbar(r.value)
                                        val at = pager.currentPage
                                        if (at in items.indices) items.removeAt(at)
                                        onDeleted()
                                        if (items.isEmpty()) onDismiss()
                                    }
                                    is ApiResult.Failure -> snackbar.showSnackbar(r.message)
                                }
                            }
                        }) { Text("Delete", color = negativeColor()) }
                    },
                    dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
                )
            }
        }
    }
}

@Composable
private fun ViewerAction(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable { onClick() }.padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, contentDescription = null, tint = Color.White)
        Text(label, color = Color.White, style = MaterialTheme.typography.labelSmall)
    }
}

/**
 * The preview at once, the full photo over it as soon as it arrives.
 * Pinch to zoom (from normal size too), double-tap to zoom in or out,
 * drag to look around while zoomed. One finger at normal size is left
 * alone, so swiping to the next photo still works.
 */
@Composable
private fun ZoomableImage(item: GalleryItem, onTap: () -> Unit, onZoom: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(item.id) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                        onZoom(scale > 1f)
                    },
                )
            }
            .pointerInput(item.id) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers >= 2 || scale > 1f) {
                            scale = (scale * event.calculateZoom()).coerceIn(1f, 5f)
                            val pan = event.calculatePan()
                            val maxX = size.width * (scale - 1f) / 2f
                            val maxY = size.height * (scale - 1f) / 2f
                            offset = if (scale > 1f) {
                                Offset((offset.x + pan.x).coerceIn(-maxX, maxX), (offset.y + pan.y).coerceIn(-maxY, maxY))
                            } else Offset.Zero
                            onZoom(scale > 1f)
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
        contentAlignment = Alignment.Center,
    ) {
        if (item.thumb != null && item.thumb != item.url) {
            AsyncImage(model = item.thumb, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        AsyncImage(model = item.url, contentDescription = item.name, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
    }
}

@Composable
private fun VideoPoster(item: GalleryItem) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (item.thumb != null) {
            AsyncImage(model = item.thumb, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
        }
        Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(56.dp))
    }
}

/**
 * A video as a phone gallery plays it: it starts at once and plays again
 * when it ends; a tap anywhere pauses or plays it; the bar at the bottom
 * shows where it is and can be dragged. No system controls, because they
 * take the swipe, and a swipe here means the next video.
 */
@Composable
private fun VideoPlayer(item: GalleryItem) {
    var view by remember(item.id) { mutableStateOf<VideoView?>(null) }
    var playing by remember(item.id) { mutableStateOf(true) }
    var position by remember(item.id) { mutableStateOf(0) }
    var duration by remember(item.id) { mutableStateOf(0) }
    var dragging by remember(item.id) { mutableStateOf<Float?>(null) }

    // Where it is, a few times a second (VideoView does not report it).
    LaunchedEffect(view) {
        val v = view ?: return@LaunchedEffect
        while (true) {
            if (dragging == null) {
                position = v.currentPosition
                if (v.duration > 0) duration = v.duration
                playing = v.isPlaying
            }
            delay(250)
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(
            factory = { ctx ->
                VideoView(ctx).apply {
                    setVideoURI(Uri.parse(item.url))
                    setOnPreparedListener { player -> player.isLooping = true; start() }
                    view = this
                }
            },
            onRelease = { it.stopPlayback() },
            modifier = Modifier.fillMaxWidth(),
        )
        // Over the video: a tap pauses or plays; a drag is left to the pager.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(item.id) {
                    detectTapGestures(onTap = {
                        val v = view ?: return@detectTapGestures
                        if (v.isPlaying) v.pause() else v.start()
                        playing = v.isPlaying
                    })
                },
        )
        if (!playing) {
            Box(
                Modifier.size(68.dp).clip(CircleShape).background(Color(0x80000000)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Filled.PlayArrow, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(38.dp)) }
        }
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(start = 16.dp, end = 16.dp, bottom = 76.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(clock(dragging?.let { (it * duration).toInt() } ?: position), color = Color.White, style = MaterialTheme.typography.bodySmall)
            Slider(
                value = dragging ?: if (duration > 0) position.toFloat() / duration else 0f,
                onValueChange = { dragging = it },
                onValueChangeFinished = {
                    val to = dragging
                    if (to != null && duration > 0) {
                        view?.seekTo((to * duration).toInt())
                        position = (to * duration).toInt()
                    }
                    dragging = null
                },
                colors = SliderDefaults.colors(
                    thumbColor = MaterialTheme.colorScheme.primary,
                    activeTrackColor = MaterialTheme.colorScheme.primary,
                    inactiveTrackColor = Color.White.copy(alpha = 0.35f),
                ),
                modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
            )
            Text(clock(duration), color = Color.White, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** 83000 ms → "1:23". */
private fun clock(ms: Int): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "${s / 60}:" + (s % 60).toString().padStart(2, '0')
}

private fun sizeText(bytes: Long): String {
    val units = listOf("B", "KB", "MB", "GB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return if (i == 0) "${bytes} B" else String.format(Locale.ENGLISH, "%.1f %s", v, units[i])
}

// ── Uploading ───────────────────────────────────────────────────────────

private class UploadRow(val name: String) {
    var progress by mutableFloatStateOf(0f)
    var status by mutableStateOf("Waiting")
    var failed by mutableStateOf(false)
}

/** What a screen needs to add photos: a picker to open, and a sheet that shows progress. */
private class Uploader(val pick: () -> Unit, val Sheet: @Composable () -> Unit)

/**
 * The phone's photo picker (several at once, photos and videos), then each
 * file straight into the Space, two at a time, in a sheet with a bar per
 * file. `onAdded` refreshes the screen once the sheet is put away.
 */
@Composable
private fun rememberUploader(repository: Repository, folder: String, onAdded: () -> Unit): Uploader {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val rows = remember { mutableStateListOf<UploadRow>() }
    var open by remember { mutableStateOf(false) }
    var finished by remember { mutableStateOf(false) }
    var added by remember { mutableStateOf(0) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        rows.clear()
        added = 0
        finished = false
        open = true
        val list = uris.map { uri -> uri to UploadRow(com.madeforu.sales.data.GalleryFiles.nameAndSize(context, uri).first) }
        rows.addAll(list.map { it.second })
        scope.launch {
            val queue = kotlin.collections.ArrayDeque(list)
            val workers = List(2) {
                launch {
                    while (true) {
                        val (uri, row) = queue.removeFirstOrNull() ?: break
                        row.status = "Uploading…"
                        val why = repository.gallery.upload(context, folder, uri) { p ->
                            row.progress = p
                            row.status = "${(p * 100).toInt()}%"
                        }
                        if (why == null) { row.progress = 1f; row.status = "Added ✓"; added++ } else { row.failed = true; row.status = why }
                    }
                }
            }
            workers.forEach { it.join() }
            finished = true
            if (!open && added > 0) onAdded()
        }
    }

    val sheet: @Composable () -> Unit = {
        if (open) {
            val close = { open = false; if (finished && added > 0) onAdded() }
            ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp)) {
                    Text(
                        "Adding to " + (if (folder.isEmpty()) "Photos" else folder.trimEnd('/').substringAfterLast('/')),
                        style = MaterialTheme.typography.titleLarge,
                    )
                    Spacer(Modifier.height(12.dp))
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                            rows.forEach { row ->
                                Column(Modifier.padding(vertical = 8.dp)) {
                                    Text(row.name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        row.status,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (row.failed) negativeColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Spacer(Modifier.height(5.dp))
                                    LinearProgressIndicator(
                                        progress = { row.progress },
                                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(50)),
                                        color = MaterialTheme.colorScheme.primary,
                                        trackColor = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    val failed = rows.count { it.failed }
                    Text(
                        if (!finished) "Keep this screen open until every file is added."
                        else "$added added" + (if (failed > 0) ", $failed not added" else "") + ".",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = close, enabled = finished, modifier = Modifier.fillMaxWidth()) {
                        Text(if (finished) "Done" else "Uploading…")
                    }
                }
            }
        }
    }

    return remember(folder) {
        Uploader(
            pick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
            Sheet = sheet,
        )
    }
}

// ── Dialogs ─────────────────────────────────────────────────────────────

/**
 * Password fields and a button. `submit` returns null when it worked
 * (and closes the dialog itself), or the reason to show under the fields.
 */
@Composable
private fun PasswordDialog(
    title: String,
    text: String,
    labels: List<String>,
    confirm: String,
    onDismiss: () -> Unit,
    submit: suspend (List<String>) -> String?,
) {
    val scope = rememberCoroutineScope()
    val values = remember(title) { mutableStateListOf(*Array(labels.size) { "" }) }
    var error by remember(title) { mutableStateOf<String?>(null) }
    var busy by remember(title) { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                labels.forEachIndexed { i, label ->
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = values[i],
                        onValueChange = { values[i] = it },
                        label = { Text(label) },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = negativeColor(), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    scope.launch {
                        if (values.any { it.isBlank() }) { error = "Fill in every box."; return@launch }
                        busy = true
                        error = submit(values.toList())
                        busy = false
                    }
                },
            ) { Text(if (busy) "Please wait…" else confirm, fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NewFolderDialog(onDismiss: () -> Unit, submit: suspend (String) -> String?) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New folder") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(80) },
                    label = { Text("Folder name") },
                    placeholder = { Text("e.g. Diwali stall 2026") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                error?.let {
                    Spacer(Modifier.height(8.dp))
                    Text(it, color = negativeColor(), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                scope.launch {
                    if (name.isBlank()) { error = "Give the folder a name."; return@launch }
                    error = submit(name.trim())
                }
            }) { Text("Create", fontWeight = FontWeight.SemiBold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
