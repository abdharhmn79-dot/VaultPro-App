package com.vault.secure

import android.content.ContentUris
import android.media.MediaScannerConnection
import android.os.Environment
import android.content.Context
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.graphics.*
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.*
import java.security.*
import javax.crypto.*
import javax.crypto.spec.*

/** الملفات تُشفَّر AES-CTR داخل مساحة التطبيق الخاصة، ومفتاحها محمي بـ Android Keystore */
object Vault {
    var space = "vault" // أو decoy للخزنة الوهمية
    private fun dir(c: Context) = File(c.filesDir, space).apply { mkdirs() }
    fun files(c: Context) = dir(c).listFiles().orEmpty().filter { !it.name.endsWith(".tmp") }.sortedByDescending { it.name }
    fun name(f: File) = f.name.substringAfter('_')

    @Synchronized private fun key(c: Context): SecretKeySpec {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val wrap = ks.getKey("wrap", null) as SecretKey?
            ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(KeyGenParameterSpec.Builder("wrap", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
                generateKey()
            }
        val prefs = c.getSharedPreferences("key", Context.MODE_PRIVATE)
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        val saved = prefs.getString("k", null)
        val raw = if (saved == null) {
            val r = ByteArray(32).also { SecureRandom().nextBytes(it) }
            gcm.init(Cipher.ENCRYPT_MODE, wrap)
            check(prefs.edit().putString("k", Base64.encodeToString(gcm.iv + gcm.doFinal(r), Base64.NO_WRAP)).commit())
            r
        } else {
            val b = Base64.decode(saved, Base64.NO_WRAP)
            gcm.init(Cipher.DECRYPT_MODE, wrap, GCMParameterSpec(128, b, 0, 12))
            gcm.doFinal(b, 12, b.size - 12)
        }
        return SecretKeySpec(raw, "AES")
    }

    private fun cipher(c: Context, mode: Int, iv: ByteArray) =
        Cipher.getInstance("AES/CTR/NoPadding").apply { init(mode, key(c), IvParameterSpec(iv)) }

    fun read(c: Context, f: File): InputStream {
        val input = f.inputStream()
        val iv = ByteArray(16).also { DataInputStream(input).readFully(it) }
        return CipherInputStream(input, cipher(c, Cipher.DECRYPT_MODE, iv))
    }

    private fun InputStream.hash(): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(65536)
        while (true) { val n = read(buf); if (n < 0) break; md.update(buf, 0, n) }
        return md.digest()
    }

    /** يعيد true إذا حُذف الملف الأصلي. لا يحذفه إلا بعد التأكد من سلامة النسخة المشفرة */
    fun add(c: Context, uri: Uri): Boolean {
        val cr = c.contentResolver
        val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: uri.lastPathSegment ?: "file"
        val source = realPath(c, uri, name)?.let { File(it) }
        val out = File(dir(c), "${System.currentTimeMillis()}_${name.replace('/', '_').takeLast(80)}")
        val tmp = File(out.path + ".tmp")
        try {
            val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
            cr.openInputStream(uri)!!.use { input ->
                FileOutputStream(tmp).use { fos ->
                    fos.write(iv)
                    val enc = CipherOutputStream(fos, cipher(c, Cipher.ENCRYPT_MODE, iv))
                    input.copyTo(enc); enc.flush(); fos.fd.sync()
                }
            }
            val original = cr.openInputStream(uri)!!.use { it.hash() }
            check(read(c, tmp).use { it.hash() }.contentEquals(original))
            check(tmp.renameTo(out))
            runCatching { saveThumb(c, uri, out) }

        } finally { tmp.delete() }
        // احذف الأصل فقط إذا طابق محتواه النسخة المشفرة
        if (source != null && runCatching { source.inputStream().use { it.hash() }.contentEquals(read(c, out).use { it.hash() }) }.getOrDefault(false)) {
            c.getSharedPreferences("origin", 0).edit().putString(out.name, source.parent)
                .putLong("t_" + out.name, source.lastModified()).apply()
            if (source.delete()) { scan(c, source); return true }
        }
        return runCatching { DocumentsContract.deleteDocument(cr, uri) }.getOrDefault(false)
    }

    private fun scan(c: Context, f: File) = MediaScannerConnection.scanFile(c, arrayOf(f.path), null, null)

    private fun thumbFile(c: Context, f: File) = File(c.filesDir, "thumbs/${f.name}")

    private fun saveThumb(c: Context, uri: Uri, f: File) {
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: return
        val bmp = if (type.startsWith("image")) ImageDecoder.decodeBitmap(ImageDecoder.createSource(c.contentResolver, uri)) { d, i, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize(maxOf(1, minOf(i.size.width, i.size.height) / 300))
        } else if (type.startsWith("video")) MediaMetadataRetriever().let { r ->
            try { r.setDataSource(c, uri); r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 300, 300) }
            finally { r.release() }
        } else null
        val bytes = ByteArrayOutputStream().also { (bmp ?: return).compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        thumbFile(c, f).apply { parentFile!!.mkdirs(); writeBytes(iv + cipher(c, Cipher.ENCRYPT_MODE, iv).doFinal(bytes)) }
    }

    fun thumb(c: Context, f: File): Bitmap? = runCatching {
        val b = read(c, thumbFile(c, f)).use { it.readBytes() }
        BitmapFactory.decodeByteArray(b, 0, b.size)
    }.getOrNull()

    fun delete(c: Context, f: File) { f.delete(); thumbFile(c, f).delete() }

    fun mediaUri(uri: Uri): Uri? = runCatching {
        val (type, id) = when (uri.authority) {
            "com.android.providers.media.documents" -> DocumentsContract.getDocumentId(uri).split(':').let { it[0] to it[1] }
            MediaStore.AUTHORITY -> (if ("video" in uri.pathSegments) "video" else if ("images" in uri.pathSegments) "image" else "") to uri.lastPathSegment!!
            else -> return null
        }
        val base = when (type) { "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI; "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI; else -> return null }
        ContentUris.withAppendedId(base, id.toLong())
    }.getOrNull()

    /** المسار الحقيقي للملف الأصلي (يحتاج صلاحية الوصول لكل الملفات) */
    @Suppress("DEPRECATION")
    private fun realPath(c: Context, uri: Uri, name: String): String? = runCatching {
        fun query(u: Uri, column: String, where: String? = null, args: Array<String>? = null) =
            c.contentResolver.query(u, arrayOf(column), where, args, null)
                ?.use { if (it.count == 1 && it.moveToFirst()) it.getString(0) else null }
        fun search() = query(uri, OpenableColumns.SIZE)?.let {
            query(MediaStore.Files.getContentUri("external"), MediaStore.MediaColumns.DATA, "_display_name=? AND _size=?", arrayOf(name, it))
        }
        when {
            uri.scheme == "file" -> uri.path
            uri.authority == "com.android.externalstorage.documents" -> DocumentsContract.getDocumentId(uri)
                .takeIf { it.startsWith("primary:") }
                ?.let { File(Environment.getExternalStorageDirectory(), it.substringAfter(':')).path }
            else -> mediaUri(uri)?.let { query(it, MediaStore.MediaColumns.DATA) } ?: search()
        }
    }.getOrNull()

    /** يعيد true إذا عاد الملف إلى مجلده الأصلي، و false إذا وُضع في التنزيلات */
    fun restore(c: Context, f: File, toDownloads: Boolean): Boolean {
        val root = Environment.getExternalStorageDirectory()
        val fallback = File(root, "Download/Vault")
        val prefs = c.getSharedPreferences("origin", 0)
        // النسخة السابقة حفظت مساراً نسبياً
        val original = prefs.getString(f.name, null)?.let { if (it.startsWith("/")) File(it) else File(root, it) }
        var back = !toDownloads && original != null
        val target = if (!back) write(c, f, fallback) else runCatching { write(c, f, original!!) }
            .getOrElse { back = false; write(c, f, fallback) }
        prefs.getLong("t_" + f.name, 0).let { if (it > 0) target.setLastModified(it) }
        scan(c, target)
        delete(c, f)
        return back
    }

    private fun write(c: Context, f: File, dir: File): File {
        dir.mkdirs()
        var target = File(dir, name(f))
        var n = 1
        while (target.exists()) target = File(dir, "${n++}_${name(f)}")
        try { read(c, f).use { i -> target.outputStream().use { i.copyTo(it) } } }
        catch (e: Exception) { target.delete(); throw e }
        return target
    }

    /** صورة المتسلل تُحفظ مشفرة في الخزنة الحقيقية دائماً */
    fun saveIntruder(c: Context, jpeg: ByteArray) {
        val f = File(File(c.filesDir, "vault").apply { mkdirs() }, "${System.currentTimeMillis()}_intruder_${System.currentTimeMillis()}.jpg")
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        f.writeBytes(iv + cipher(c, Cipher.ENCRYPT_MODE, iv).doFinal(jpeg))
        val small = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = 8 })
        val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        val tiv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        thumbFile(c, f).apply { parentFile!!.mkdirs(); writeBytes(tiv + cipher(c, Cipher.ENCRYPT_MODE, tiv).doFinal(bytes)) }
    }
}
