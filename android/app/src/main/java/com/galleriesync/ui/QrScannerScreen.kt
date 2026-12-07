package com.galleriesync.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/**
 * Camera preview plus a QR decoder. Deliberately the smallest thing that
 * works: the Y plane is already greyscale, zxing finds the code in any
 * orientation, and the first decoded frame wins. No Play Services, no
 * analytics, nothing that leaves the phone.
 */
@Composable
fun QrScannerScreen(activity: ComponentActivity, onResult: (String) -> Unit, onCancel: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }

    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(Manifest.permission.CAMERA)
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .padding(24.dp),
    ) {
        Text("Scan the pairing QR", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(8.dp))
        Text(
            "In the Windows app, open the pairing QR and point the camera at it. " +
                "The URL, key and email are filled in for you; you still type the password.",
            style = MaterialTheme.typography.bodyMedium,
        )
        Spacer(Modifier.height(16.dp))

        if (granted) {
            CameraPreview(activity = activity, onResult = onResult, modifier = Modifier.fillMaxWidth().height(420.dp))
        } else {
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
        }

        Spacer(Modifier.height(16.dp))
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun CameraPreview(activity: ComponentActivity, onResult: (String) -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val previewView = remember { PreviewView(context) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    var delivered by remember { mutableStateOf(false) }

    AndroidView(factory = { previewView }, modifier = modifier)

    LaunchedEffect(Unit) {
        val provider = withContext(Dispatchers.IO) { ProcessCameraProvider.getInstance(context).get() }

        val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also {
                it.setAnalyzer(
                    executor,
                    QrAnalyzer { text ->
                        if (delivered) return@QrAnalyzer
                        delivered = true
                        activity.runOnUiThread { onResult(text) }
                    },
                )
            }

        provider.unbindAll()
        provider.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
    }

    DisposableEffect(Unit) {
        onDispose {
            executor.shutdown()
        }
    }
}

/**
 * The decode half of the scanner, kept separate from the camera so it can be
 * tested on the JVM: a generated QR goes in as a luma frame and must come back
 * as the same text.
 */
internal object QrDecoding {

    private val reader = MultiFormatReader().apply {
        setHints(mapOf(DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE)))
    }

    /** Null when this frame holds no readable QR. */
    @Synchronized
    fun decode(luminance: ByteArray, width: Int, height: Int): String? = try {
        val source = PlanarYUVLuminanceSource(luminance, width, height, 0, 0, width, height, false)
        reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
    } catch (exception: ReaderException) {
        // No QR in this frame; the next one is 33 ms away.
        null
    } finally {
        reader.reset()
    }

    /**
     * The luma plane, compacted to `width × height` bytes. Rows can be padded
     * (rowStride) and pixels interleaved (pixelStride), so neither can be
     * blitted straight through.
     */
    fun luminance(
        buffer: java.nio.ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        width: Int,
        height: Int,
    ): ByteArray {
        val out = ByteArray(width * height)
        val row = ByteArray(rowStride)
        var written = 0

        for (y in 0 until height) {
            val available = minOf(rowStride, buffer.remaining())
            if (available <= 0) break
            buffer.get(row, 0, available)

            var index = 0
            for (x in 0 until width) {
                if (index >= available) break
                out[written++] = row[index]
                index += pixelStride
            }
        }

        return out
    }
}

private class QrAnalyzer(private val onDecoded: (String) -> Unit) : ImageAnalysis.Analyzer {

    override fun analyze(image: ImageProxy) {
        try {
            val plane = image.planes[0]
            val data = QrDecoding.luminance(
                plane.buffer,
                plane.rowStride,
                plane.pixelStride,
                image.width,
                image.height,
            )
            QrDecoding.decode(data, image.width, image.height)?.let(onDecoded)
        } catch (exception: Exception) {
            // A malformed frame is not worth crashing the scanner over.
        } finally {
            image.close()
        }
    }
}
