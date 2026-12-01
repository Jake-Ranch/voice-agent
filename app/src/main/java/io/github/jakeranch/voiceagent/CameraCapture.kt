package io.github.jakeranch.voiceagent

import android.content.Context
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * 后台静默拍照（CameraX）：不弹预览、不用按快门。
 * CameraX 的初始化/绑定/拍照都要求主线程，所以整段跑在主线程上，
 * 等待用的是挂起而不是阻塞，不会卡住界面。
 */
object CameraCapture {

    private class MiniOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
        fun resume() { registry.currentState = Lifecycle.State.RESUMED }
        fun destroy() { registry.currentState = Lifecycle.State.DESTROYED }
    }

    @Volatile
    var lastError: String? = null
        private set

    suspend fun capture(ctx: Context, useFront: Boolean = false, maxWaitMs: Long = 10000): File? =
        withContext(Dispatchers.Main) {
            val owner = MiniOwner()
            var provider: ProcessCameraProvider? = null
            try {
                val future = ProcessCameraProvider.getInstance(ctx)
                provider = suspendCancellableCoroutine { cont ->
                    future.addListener(
                        { cont.resume(runCatching { future.get() }.getOrNull()) },
                        ContextCompat.getMainExecutor(ctx),
                    )
                }
                if (provider == null) {
                    lastError = "相机初始化失败"
                    return@withContext null
                }
                val selector = CameraSelector.Builder()
                    .requireLensFacing(
                        if (useFront) CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK,
                    )
                    .build()
                if (!provider.hasCamera(selector)) {
                    lastError = "没有可用的摄像头"
                    return@withContext null
                }
                val imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                // 有些机型不给纯 ImageCapture 建会话，必须挂一个看不见的预览表面
                val preview = Preview.Builder().build()
                preview.setSurfaceProvider { request ->
                    runCatching {
                        val st = android.graphics.SurfaceTexture(0)
                        st.setDefaultBufferSize(640, 480)
                        val surface = android.view.Surface(st)
                        request.provideSurface(surface, ContextCompat.getMainExecutor(ctx)) {
                            runCatching { surface.release() }
                            runCatching { st.release() }
                        }
                    }
                }
                owner.resume()
                provider.unbindAll()
                provider.bindToLifecycle(owner, selector, imageCapture, preview)

                val file = File(ctx.cacheDir, "shot_" + System.currentTimeMillis() + ".jpg")
                val done = CompletableDeferred<Boolean>()
                val opts = ImageCapture.OutputFileOptions.Builder(file).build()
                imageCapture.takePicture(
                    opts,
                    ContextCompat.getMainExecutor(ctx),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                            if (!done.isCompleted) done.complete(true)
                        }

                        override fun onError(exception: ImageCaptureException) {
                            lastError = exception.message ?: exception.javaClass.simpleName
                            if (!done.isCompleted) done.complete(false)
                        }
                    },
                )
                val ok = withTimeoutOrNull(maxWaitMs) { done.await() } == true
                if (!ok) lastError = lastError ?: "拍照超时"
                if (ok && file.exists() && file.length() > 0) file else null
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                LogBus.log("拍照失败：" + lastError)
                null
            } finally {
                runCatching { provider?.unbindAll() }
                runCatching { owner.destroy() }
            }
        }
}
