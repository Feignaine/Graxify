package io.github.feignaine.graxear

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The Library's "All" page; the others keep the numbers they always had. */
const val LibraryAll = 8

private val LikedFill = Brush.linearGradient(listOf(Color(0xFF4B3FA0), Color(0xFF8E7FE0), Color(0xFFC9D6EE)))
private val DownloadsFill = Brush.linearGradient(listOf(Color(0xFF1F5F5B), Color(0xFF4C8F86)))

/** A pill of glass that is filled when chosen. */
@Composable
fun GlassChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape).background(if (selected) GxLime else GxCard).border(1.dp, glassEdge(), shape)
            .clickable(onClick = onClick).padding(horizontal = 15.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = if (selected) GxOnLime else GxText, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
fun LibraryChips(state: AppState) {
    val tabs = listOf(LibraryAll to "tabAll", 3 to "tabPlaylists", 1 to "tabArtists", 0 to "tabAlbums", 2 to "tabSongs", 5 to "tabRadio", 6 to "tabJam")
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        tabs.forEach { (tab, label) -> GlassChip(tr(label), state.homeTab == tab) { state.homeTab = tab } }
    }
}

/** The + at the top of the Library: a new playlist, or one brought along from somewhere else. */
@Composable
fun LibraryAddMenu(state: AppState) {
    var open by remember { mutableStateOf(false) }
    val list = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) state.importFile(uri) }
    val history = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> state.importHistory(uris) }
    Box {
        IconButton(onClick = { open = true }) { Icon(Icons.Filled.Add, contentDescription = tr("libAdd"), tint = GxText) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            @Composable
            fun entry(title: String, hint: String?, action: () -> Unit) = DropdownMenuItem(
                text = {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        Text(title, color = GxText)
                        if (hint != null) Text(hint, color = GxMuted, fontSize = 12.sp)
                    }
                },
                onClick = {
                    open = false
                    action()
                },
            )
            entry(tr("newPlaylist"), null) { state.newPlaylistRequest = emptyList() }
            entry(tr("importLink"), tr("importLinkHint")) { state.importLinkRequest = true }
            entry(tr("importFile"), tr("importFileHint")) {
                list.launch(arrayOf("text/*", "application/csv", "application/vnd.ms-excel", "application/octet-stream"))
            }
            entry(tr("importHistory"), tr("importHistoryHint")) {
                history.launch(arrayOf("application/json", "text/*", "application/zip", "application/csv", "application/octet-stream"))
            }
        }
    }
}

/** Up to four covers of the songs inside, as one picture; an icon while there are none. */
@Composable
fun CollectionArt(songs: List<Song>, modifier: Modifier, icon: ImageVector = Icons.AutoMirrored.Filled.QueueMusic) {
    val covers = remember(songs) { songs.asSequence().mapNotNull { it.artworkUri }.distinct().take(4).toList() }
    Box(modifier.background(GxCard), contentAlignment = Alignment.Center) {
        when {
            covers.isEmpty() -> Icon(icon, contentDescription = null, tint = GxLime)
            covers.size < 4 -> Cover(covers[0], Modifier.fillMaxSize(), 0.dp)
            else -> Column {
                covers.chunked(2).forEach { row ->
                    Row(Modifier.weight(1f)) { row.forEach { Cover(it, Modifier.weight(1f).fillMaxSize(), 0.dp) } }
                }
            }
        }
    }
}

@Composable
private fun IconArt(icon: ImageVector, fill: Brush) {
    Box(Modifier.fillMaxSize().background(fill), contentAlignment = Alignment.Center) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun LibraryRow(title: String, detail: String, round: Boolean = false, onClick: () -> Unit, art: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(60.dp).clip(RoundedCornerShape(if (round) 30.dp else 8.dp))) { art() }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, color = GxText, fontSize = 15.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, color = GxMuted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
        }
    }
}

/** Everything in one list with covers: favorites and downloads first, then playlists, and for [all] the albums and artists. */
@Composable
fun LibraryList(state: AppState, all: Boolean) {
    val library = state.library
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 4.dp, bottom = 8.dp + LocalBarSpace.current)) {
        val status = state.importStatus
        if (status != null) item(key = "import") {
            LibraryRow(tr("importRunning"), status, onClick = {}) { IconArt(Icons.Filled.Sync, DownloadsFill) }
        }
        item(key = "liked") {
            val count = state.store.favorites.count { state.songByPath(it) != null }
            LibraryRow(tr("favorites"), "Playlist · " + trf("songCount", count), onClick = { state.open(Screen.Favorites) }) {
                IconArt(Icons.Filled.Favorite, LikedFill)
            }
        }
        item(key = "downloads") {
            val count = state.savedPaths.count { state.songByPath(it) != null }
            val busy = if (state.saving.isNotEmpty()) " · " + tr("downloading") else ""
            LibraryRow(tr("downloads"), "Playlist · " + trf("songCount", count) + busy, onClick = { state.open(Screen.Downloads) }) {
                IconArt(Icons.Filled.Download, DownloadsFill)
            }
        }
        items(state.store.playlists, key = { "playlist:" + it.id }) { playlist ->
            val songs = playlist.paths.mapNotNull { state.songByPath(it) }
            LibraryRow(playlist.name, "Playlist · " + trf("songCount", songs.size), onClick = { state.open(Screen.PlaylistPage(playlist.id)) }) {
                CollectionArt(songs, Modifier.fillMaxSize(), if (playlist.collab) Icons.Filled.People else Icons.AutoMirrored.Filled.QueueMusic)
            }
        }
        if (!all || state.store.playlists.isEmpty()) item(key = "bring") {
            LibraryRow(tr("importLink"), tr("importLinkHint"), onClick = { state.importLinkRequest = true }) {
                Box(Modifier.fillMaxSize().background(GxCard), contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Link, contentDescription = null, tint = GxLime)
                }
            }
        }
        if (all) {
            items(library.albums, key = { "album:" + it.id }) { album ->
                LibraryRow(albumLabel(album.title), "Album · " + artistLabel(album.artist), onClick = { state.open(Screen.AlbumPage(album.id)) }) {
                    LibraryCover(album.artworkUri)
                }
            }
            items(library.artists, key = { "artist:" + it.name }) { artist ->
                LibraryRow(artistLabel(artist.name), tr("libArtist"), round = true, onClick = { state.open(Screen.ArtistPage(artist.name)) }) {
                    LibraryCover(artist.albums.firstOrNull()?.artworkUri)
                }
            }
        }
    }
}

@Composable
private fun LibraryCover(uri: Uri?) = Cover(uri, Modifier.fillMaxSize(), 0.dp)
