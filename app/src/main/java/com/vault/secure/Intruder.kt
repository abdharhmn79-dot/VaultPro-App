package com.vault.secure

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity

/** يلتقط صورة بالكاميرا الأمامية بعد 3 محاولات خاطئة */
fun intruder(a: FragmentActivity) {
    if (!a.getSharedPreferences("opt", 0).getBoolean("selfie", false)) return
    if (a.getSharedPreferences("pin", 0).getInt("fails", 0) < 3) return
    if (a.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
    val main = ContextCompat.getMainExecutor(a)
    val future = ProcessCameraProvider.getInstance(a)
    future.addListener({
        runCatching {
            val provider = future.get()
            val shot = ImageCapture.Builder().build()
            provider.unbindAll()
            provider.bindToLifecycle(a, CameraSelector.DEFAULT_FRONT_CAMERA, shot)
            // مهلة قصيرة لضبط الإضاءة
            Handler(Looper.getMainLooper()).postDelayed({
                shot.takePicture(main, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        val b = image.planes[0].buffer
                        val bytes = ByteArray(b.remaining()).also { b.get(it) }
                        image.close(); provider.unbindAll()
                        runCatching { Vault.saveIntruder(a.applicationContext, bytes) }
                    }
                    override fun onError(e: ImageCaptureException) = provider.unbindAll()
                })
            }, 700)
        }
    }, main)
}
