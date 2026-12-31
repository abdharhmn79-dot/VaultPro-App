package com.vault.secure

import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.DocumentsContract
import androidx.compose.foundation.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.core.graphics.drawable.toBitmap
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import java.io.File
import kotlinx.coroutines.*

private fun mime(f: File) = MimeTypeMap.getSingleton()
    .getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"

private val colors = darkColorScheme(primary = Color(0xFF8AA4FF), background = Color(0xFF0E1018),
    surface = Color(0xFF0E1018), surfaceVariant = Color(0xFF1C2132))

private data class App(val name: String, val pkg: String, val icon: ImageBitmap)

class MainActivity : FragmentActivity() {
    private var mode by mutableStateOf<String?>(null) // null مقفل، real أو decoy
    private var setup by mutableStateOf(false)
    private var picking = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        cacheDir.listFiles()?.forEach { it.delete() }
        setup = !Pin.has(this)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { Root() } } }
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!picking) { mode = null; if (Pin.has(this)) setup = false }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun open(m: String) { Vault.space = if (m == "decoy") "decoy" else "vault"; mode = m }

    @Composable private fun Root() {
        if (setup) {
            NewPin("أنشئ رمز الخزنة") { Pin.set(this, "real", it); setup = false; open("real") }
            return
        }
        val m = mode
        if (m == null) {
            val print = { finger(this) { open("real") } }
            LaunchedEffect(Unit) { print() }
            PinPad("أدخل الرمز", print) { pin ->
                when (val k = Pin.match(this, pin)) { "wait" -> "انتظر 30 ثانية"; "no" -> "رمز خاطئ"; else -> { open(k); null } }
            }
            return
        }
        var tab by remember { mutableIntStateOf(0) }
        Column {
            if (m == "real") TabRow(tab) {
                listOf("الملفات", "قفل التطبيقات", "الإعدادات").forEachIndexed { i, t -> Tab(tab == i, { tab = i }, text = { Text(t) }) }
            }
            when (tab) { 0 -> Files(); 1 -> Apps(); else -> Options() }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable private fun Files() {
        var list by remember { mutableStateOf(Vault.files(this)) }
        var selected by remember { mutableStateOf(setOf<File>()) }
        var kind by remember { mutableStateOf("") }
        var query by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        var viewing by remember { mutableStateOf<File?>(null) }
        var confirm by remember { mutableStateOf(false) }

        fun work(block: () -> String) {
            busy = true
            lifecycleScope.launch {
                val msg = withContext(Dispatchers.IO) { runCatching(block).getOrElse { "فشلت العملية: ${it.message}" } }
                list = Vault.files(this@MainActivity); busy = false; toast(msg)
            }
        }
        val add = rememberLauncherForActivityResult(OpenMultipleDocuments()) { uris ->
            picking = false
            if (uris.isNotEmpty()) work {
                var kept = 0; var failed = 0
                uris.forEach { u -> runCatching { if (!Vault.add(this, u)) kept++ }.onFailure { failed++ } }
                "أُضيف ${uris.size - failed}" + (if (kept > 0) "، احذف $kept من الأصل يدوياً" else "") +
                    (if (failed > 0) "، وفشل $failed" else "")
            }
        }
        val export = rememberLauncherForActivityResult(OpenDocumentTree()) { tree ->
            picking = false
            val chosen = selected.toList()
            if (tree != null) work {
                val dir = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                chosen.forEach { Vault.export(this, it, DocumentsContract.createDocument(contentResolver, dir, mime(it), Vault.name(it))!!) }
                "صُدّر ${chosen.size}"
            }
        }

        val v = viewing
        if (v != null) { Viewer(v) { viewing = null }; return }
        if (confirm) AlertDialog(
            onDismissRequest = { confirm = false }, title = { Text("حذف ${selected.size} نهائياً؟") },
            confirmButton = { TextButton({
                selected.forEach { Vault.delete(this, it) }; selected = emptySet(); list = Vault.files(this); confirm = false
            }) { Text("حذف") } },
            dismissButton = { TextButton({ confirm = false }) { Text("إلغاء") } })

        val shown = list.filter { f ->
            val t = mime(f).substringBefore('/')
            (kind == "" || kind == t || (kind == "other" && t != "image" && t != "video")) && Vault.name(f).contains(query, true)
        }
        Column(Modifier.padding(8.dp)) {
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("بحث") }, singleLine = true)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("" to "الكل", "image" to "صور", "video" to "فيديو", "other" to "ملفات").forEach { (k, t) ->
                    FilterChip(kind == k, { kind = k }, { Text(t) })
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (selected.isEmpty()) Button({ picking = true; add.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), !busy) { Text("＋ إخفاء ملفات") }
            else Row {
                TextButton({ selected = shown.toSet() }) { Text("تحديد الكل") }
                TextButton({ picking = true; export.launch(null) }, enabled = !busy) { Text("تصدير (${selected.size})") }
                TextButton({ confirm = true }, enabled = !busy) { Text("حذف") }
                TextButton({ selected = emptySet() }) { Text("إلغاء") }
            }
            LazyVerticalGrid(GridCells.Fixed(3)) {
                items(shown, key = { it.name }) { f ->
                    val thumb by produceState<Bitmap?>(null, f) { value = withContext(Dispatchers.IO) { Vault.thumb(this@MainActivity, f) } }
                    val type = mime(f)
                    val media = type.startsWith("image") || type.startsWith("video")
                    fun toggle() { selected = if (f in selected) selected - f else selected + f }
                    Card(
                        Modifier.padding(3.dp).aspectRatio(1f).combinedClickable(
                            onClick = { if (selected.isEmpty() && media) viewing = f else toggle() }, onLongClick = { toggle() }),
                        border = if (f in selected) BorderStroke(4.dp, MaterialTheme.colorScheme.primary) else null
                    ) {
                        Box(Modifier.fillMaxSize(), Alignment.Center) {
                            val t = thumb
                            if (t != null) Image(t.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            else Text(Vault.name(f), Modifier.padding(6.dp), maxLines = 3)
                            if (type.startsWith("video")) Text("▶", fontSize = 28.sp, color = Color.White)
                        }
                    }
                }
            }
        }
    }

    /** العرض داخل التطبيق، مع حذف النسخة المفكوكة عند الإغلاق */
    @Composable private fun Viewer(f: File, close: () -> Unit) {
        BackHandler(onBack = close)
        val tmp = remember { File(cacheDir, "view.${f.extension}") }
        val video = mime(f).startsWith("video")
        var ready by remember { mutableStateOf(false) }
        var bitmap by remember { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(f) {
            withContext(Dispatchers.IO) {
                runCatching {
                    Vault.read(this@MainActivity, f).use { i -> tmp.outputStream().use { i.copyTo(it) } }
                    if (!video) bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(tmp)) { d, info, _ ->
                        d.setTargetSampleSize(maxOf(1, maxOf(info.size.width, info.size.height) / 2048))
                    }
                    ready = true
                }
            }
        }
        DisposableEffect(f) { onDispose { tmp.delete() } }
        Box(Modifier.fillMaxSize(), Alignment.Center) {
            if (!ready) CircularProgressIndicator()
            else if (video) AndroidView({ c ->
                VideoView(c).apply {
                    setMediaController(MediaController(c)); setVideoPath(tmp.path)
                    setOnPreparedListener { start() }
                }
            })
            else bitmap?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) }
        }
    }

    @Composable private fun Apps() {
        val prefs = remember { getSharedPreferences("lock", MODE_PRIVATE) }
        var locked by remember { mutableStateOf(prefs.getStringSet("apps", emptySet())!!.toSet()) }
        var query by remember { mutableStateOf("") }
        val apps by produceState(emptyList<App>()) {
            value = withContext(Dispatchers.IO) {
                packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .distinctBy { it.activityInfo.packageName }.filter { it.activityInfo.packageName != packageName }
                    .map { App(it.loadLabel(packageManager).toString(), it.activityInfo.packageName,
                        it.loadIcon(packageManager).toBitmap(96, 96).asImageBitmap()) }
                    .sortedWith(compareBy({ it.pkg !in locked }, { it.name }))
            }
        }
        Column(Modifier.padding(12.dp)) {
            Button({ startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }, Modifier.fillMaxWidth()) { Text("تفعيل خدمة القفل") }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), placeholder = { Text("بحث · المقفل: ${locked.size}") }, singleLine = true)
            LazyColumn {
                items(apps.filter { it.name.contains(query, true) }, key = { it.pkg }) { app ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Image(app.icon, null, Modifier.size(40.dp))
                        Text(app.name, Modifier.weight(1f).padding(horizontal = 12.dp))
                        Switch(app.pkg in locked, { on ->
                            locked = if (on) locked + app.pkg else locked - app.pkg
                            prefs.edit().putStringSet("apps", locked).apply()
                        })
                    }
                }
            }
        }
    }

    @Composable private fun Options() {
        var decoy by remember { mutableStateOf(false) }
        val calc = ComponentName(this, "$packageName.IconCalc")
        val normal = ComponentName(this, "$packageName.IconVault")
        var disguised by remember { mutableStateOf(packageManager.getComponentEnabledSetting(calc) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) }
        if (decoy) {
            NewPin("رمز الخزنة الوهمية") {
                if (Pin.check(this, "real", it)) toast("اختر رمزاً مختلفاً عن الأساسي") else { Pin.set(this, "decoy", it); toast("تم") }
                decoy = false
            }
            return
        }
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Button({ setup = true }, Modifier.fillMaxWidth()) { Text("تغيير الرمز") }
            Button({ decoy = true }, Modifier.fillMaxWidth()) { Text("رمز الخزنة الوهمية") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("تمويه الأيقونة على شكل حاسبة", Modifier.weight(1f))
                Switch(disguised, { on ->
                    fun set(c: ComponentName, enabled: Boolean) = packageManager.setComponentEnabledSetting(c,
                        if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP)
                    set(if (on) calc else normal, true); set(if (on) normal else calc, false)
                    disguised = on
                })
            }
        }
    }
}
