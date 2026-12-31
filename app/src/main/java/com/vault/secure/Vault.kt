package com.vault.secure

import android.content.ContentUris
import android.content.ContentValues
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
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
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
            origin(c, uri)?.let { c.getSharedPreferences("origin", 0).edit().putString(out.name, it).apply() }
        } finally { tmp.delete() }
        return runCatching { DocumentsContract.deleteDocument(cr, uri) }.getOrDefault(false)
    }

    private fun thumbFile(c: Context, f: File) = File(c.filesDir, "thumbs/${f.name}")

    private fun saveThumb(c: Context, uri: Uri, f: File) {
        val type = c.contentResolver.getType(uri) ?: return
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

    /** مجلد الملف الأصلي، مثل DCIM/Camera/ */
    private fun origin(c: Context, uri: Uri): String? = runCatching {
        if (uri.authority == "com.android.externalstorage.documents") {
            val id = DocumentsContract.getDocumentId(uri)
            id.substringAfter(':').substringBeforeLast('/', "").takeIf { id.startsWith("primary:") && it.isNotEmpty() }?.plus("/")
        } else c.contentResolver.query(mediaUri(uri) ?: uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    fun restore(c: Context, f: File, toDownloads: Boolean) {
        val down = "Download/Vault/"
        val saved = c.getSharedPreferences("origin", 0).getString(f.name, null)
        val target = if (toDownloads || saved == null) down else saved
        runCatching { write(c, f, target) }.getOrElse { write(c, f, down) }
        delete(c, f) // لا نصل هنا إلا بعد نجاح الكتابة
    }

    private fun write(c: Context, f: File, path: String) {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "application/octet-stream"
        val collection = when {
            path.startsWith("Download/") -> MediaStore.Downloads.EXTERNAL_CONTENT_URI
            mime.startsWith("image") -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            mime.startsWith("video") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else -> MediaStore.Files.getContentUri("external")
        }
        val cr = c.contentResolver
        val uri = cr.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name(f)); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path); put(MediaStore.MediaColumns.IS_PENDING, 1)
        })!!
        try {
            read(c, f).use { i -> cr.openOutputStream(uri)!!.use { i.copyTo(it) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { cr.delete(uri, null, null); throw e }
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
