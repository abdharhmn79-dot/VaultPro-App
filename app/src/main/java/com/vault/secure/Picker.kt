package com.vault.secure

import android.content.ContentUris
import android.graphics.Bitmap
import android.net.Uri
import android.provider.MediaStore
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import java.io.File
import kotlinx.coroutines.*

private data class Media(val id: Long, val file: File, val video: Boolean) {
    val uri: Uri get() = ContentUris.withAppendedId(
        if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
}

/** معرض الجهاز مقسّماً حسب المجلدات */
@Suppress("DEPRECATION")
@Composable fun DevicePicker(done: (List<Uri>) -> Unit) {
    val context = LocalContext.current
    var folder by remember { mutableStateOf<String?>(null) }
    var picked by remember { mutableStateOf(setOf<File>()) }
    val all by produceState(emptyList<Media>()) {
        value = withContext(Dispatchers.IO) {
            val list = mutableListOf<Media>()
            context.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf("_id", "_data", "media_type"),
                "media_type IN (1,3)", null, "date_modified DESC")
                ?.use { while (it.moveToNext()) list.add(Media(it.getLong(0), File(it.getString(1)), it.getInt(2) == 3)) }
            list
        }
    }
    val folders = remember(all) { all.groupingBy { it.file.parent ?: "" }.eachCount() }
    val shown = all.filter { folder == null || it.file.parent == folder }
    BackHandler { done(emptyList()) }
    Column(Modifier.padding(8.dp)) {
        Row {
            Button({ done(picked.map { Uri.fromFile(it) }) }, enabled = picked.isNotEmpty()) { Text("إخفاء (${picked.size})") }
            TextButton({ picked = picked + shown.map { it.file } }) { Text("تحديد الكل") }
            TextButton({ done(emptyList()) }) { Text("إلغاء") }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            item { FilterChip(folder == null, { folder = null }, { Text("الكل") }) }
            items(folders.keys.toList()) { p -> FilterChip(folder == p, { folder = p }, { Text("${File(p).name} (${folders[p]})") }) }
        }
        LazyVerticalGrid(GridCells.Fixed(3)) {
            items(shown, key = { it.id }) { m ->
                val thumb by produceState<Bitmap?>(null, m.id) {
                    value = withContext(Dispatchers.IO) {
                        runCatching { context.contentResolver.loadThumbnail(m.uri, Size(256, 256), null) }.getOrNull()
                    }
                }
                Box(Modifier.padding(2.dp).aspectRatio(1f)
                    .clickable { picked = if (m.file in picked) picked - m.file else picked + m.file }, Alignment.Center) {
                    thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    if (m.video) Text("▶", fontSize = 28.sp)
                    if (m.file in picked) Text("✅", Modifier.align(Alignment.TopStart).padding(4.dp), fontSize = 24.sp)
                }
            }
        }
    }
}
