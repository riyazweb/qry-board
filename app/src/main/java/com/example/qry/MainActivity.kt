package com.example.qry

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.*
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import androidx.compose.material3.ButtonDefaults
import androidx.compose.foundation.layout.PaddingValues

class MainActivity : ComponentActivity() {
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 0)
        }

        val sharedText = if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)
        } else null

        if (sharedText != null) {
            Toast.makeText(this, "Received shared text!", Toast.LENGTH_SHORT).show()
        }

        setContent { QryBoardApp(sharedText) }
    }

    override fun onDestroy() {
        super.onDestroy()
        cameraExecutor.shutdown()
    }

    @OptIn(ExperimentalGetImage::class)
    @Composable
    fun QryBoardApp(sharedText: String?) {
        var showWelcomeSplash by remember { mutableStateOf(true) }
        var showScannerSplash by remember { mutableStateOf(true) }

        LaunchedEffect(Unit) { delay(1000); showWelcomeSplash = false }
        LaunchedEffect(showWelcomeSplash) {
            if (!showWelcomeSplash) { delay(3000); showScannerSplash = false }
        }

        val context = LocalContext.current
        val lifecycleOwner = LocalLifecycleOwner.current
        val previewView = remember { PreviewView(context) }
        val prefs = remember { context.getSharedPreferences("qryboard", Context.MODE_PRIVATE) }

        var scannedText by remember { mutableStateOf("") }
        var inputText by rememberSaveable { mutableStateOf(sharedText ?: "") }
        var isProcessing by remember { mutableStateOf(false) }

        // Both saved permanently in SharedPreferences
        var targetUsername by remember { mutableStateOf(prefs.getString("target_username", "") ?: "") }
        var targetClipId   by remember { mutableStateOf(prefs.getString("target_clipid",   "") ?: "") }
        var baseUrl        by remember { mutableStateOf(prefs.getString("base_url",         "") ?: "") }
        var isEditingTarget by remember { mutableStateOf(false) }

        LaunchedEffect(Unit) {
            val cameraProvider = ProcessCameraProvider.getInstance(context).get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            val barcodeScanner = BarcodeScanning.getClient()
            val imageAnalysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy ->
                if (showScannerSplash || showWelcomeSplash) { imageProxy.close(); return@setAnalyzer }
                val mediaImage = imageProxy.image
                if (mediaImage != null) {
                    val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
                    barcodeScanner.process(image)
                        .addOnSuccessListener { barcodes ->
                            for (barcode in barcodes) {
                                val rawValue = barcode.rawValue
                                if (rawValue != null && rawValue != scannedText) {
                                    scannedText = rawValue
                                    // Auto-save baseUrl from QR scan
                                    val urlRegex = Regex("(.+)/post/([a-zA-Z0-9_-]+)/([a-zA-Z0-9]+)")
                                    urlRegex.find(rawValue)?.let { match ->
                                        baseUrl = match.groupValues[1]
                                        prefs.edit().putString("base_url", baseUrl).apply()
                                    }
                                }
                            }
                        }
                        .addOnCompleteListener { imageProxy.close() }
                } else { imageProxy.close() }
            }

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageAnalysis
                )
            } catch (exc: Exception) { Log.e("Camera", "Error: ${exc.message}") }
        }

        // ── Original send logic ──────────────────────────────────────────────
        fun sendWith(sourceText: String) {
            if (isProcessing) return
            val trimmed = sourceText.trim()
            val regex = Regex(".*/post/([a-zA-Z0-9_-]+)/([a-zA-Z0-9]+)")
            val matchResult = regex.find(trimmed)
            if (matchResult != null) {
                val username = matchResult.groupValues[1]
                val clipId   = matchResult.groupValues[2]
                val base     = trimmed.substringBefore("/post/")
                val url      = "$base/post/$username/$clipId"
                if (inputText.isNotBlank()) {
                    isProcessing = true
                    val formBody = FormBody.Builder().add("text", inputText.trim()).build()
                    val request  = Request.Builder().url(url).post(formBody).build()
                    client.newCall(request).enqueue(object : Callback {
                        override fun onFailure(call: Call, e: IOException) {
                            CoroutineScope(Dispatchers.Main).launch {
                                Toast.makeText(context, "❌ Error: ${e.message}", Toast.LENGTH_SHORT).show()
                                isProcessing = false
                            }
                        }
                        override fun onResponse(call: Call, response: Response) {
                            CoroutineScope(Dispatchers.Main).launch {
                                if (response.isSuccessful) {
                                    Toast.makeText(context, "✅ Sent!", Toast.LENGTH_SHORT).show()
                                    inputText = ""
                                } else {
                                    Toast.makeText(context, "❌ Failed: ${response.code}", Toast.LENGTH_SHORT).show()
                                }
                                isProcessing = false
                            }
                        }
                    })
                } else {
                    Toast.makeText(context, "⚠ Enter content first", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "❌ Invalid URL format", Toast.LENGTH_SHORT).show()
            }
        }

        fun onSendClicked() {
            when {
                // Direct send — username + fixed clipId both set
                targetUsername.isNotBlank() && targetClipId.isNotBlank() && baseUrl.isNotBlank() ->
                    sendWith("$baseUrl/post/$targetUsername/$targetClipId")

                targetUsername.isNotBlank() && targetClipId.isBlank() ->
                    Toast.makeText(context, "⚠ Set the fixed Clip ID too", Toast.LENGTH_SHORT).show()

                targetUsername.isNotBlank() && baseUrl.isBlank() ->
                    Toast.makeText(context, "⚠ Scan any QR once to save server URL", Toast.LENGTH_SHORT).show()

                // QR fallback
                scannedText.isNotBlank() -> sendWith(scannedText)

                else ->
                    Toast.makeText(context, "⚠ Set a Direct Target or scan a QR", Toast.LENGTH_SHORT).show()
            }
        }
        // ────────────────────────────────────────────────────────────────────

        if (showWelcomeSplash) {
            Image(
                painter = painterResource(id = R.drawable.spl),
                contentDescription = "Welcome Screen",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFFF0F0F0)) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.weight(0.5f))

                    Image(
                        painter = painterResource(id = R.drawable.title),
                        contentDescription = "QryBoard Title",
                        modifier = Modifier.height(50.dp).width(140.dp).align(Alignment.Start)
                    )

                    Spacer(modifier = Modifier.height(24.dp))

                    Box(
                        modifier = Modifier.fillMaxWidth().weight(4f).clip(RoundedCornerShape(24.dp))
                    ) {
                        if (showScannerSplash) {
                            Image(
                                painter = painterResource(id = R.drawable.scan),
                                contentDescription = "Placeholder",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // ── Direct Send Bar ──────────────────────────────────────
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.White)
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (isEditingTarget) {
                            // Username field
                            BasicTextField(
                                value = targetUsername,
                                onValueChange = { targetUsername = it },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                textStyle = TextStyle(fontSize = 13.sp, color = Color.Black),
                                decorationBox = { inner ->
                                    if (targetUsername.isEmpty()) Text("username", fontSize = 12.sp, color = Color.LightGray)
                                    inner()
                                }
                            )

                            Text("/", fontSize = 13.sp, color = Color.Gray)

                            // Fixed ClipId field
                            BasicTextField(
                                value = targetClipId,
                                onValueChange = { targetClipId = it },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                textStyle = TextStyle(fontSize = 13.sp, color = Color.Black),
                                decorationBox = { inner ->
                                    if (targetClipId.isEmpty()) Text("fixed-clip-id", fontSize = 12.sp, color = Color.LightGray)
                                    inner()
                                }
                            )

                            // Save both to prefs
                            IconButton(
                                onClick = {
                                    prefs.edit()
                                        .putString("target_username", targetUsername)
                                        .putString("target_clipid", targetClipId)
                                        .apply()
                                    isEditingTarget = false
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Check, contentDescription = "Save", tint = Color(0xFF4CAF50))
                            }
                        } else {
                            // Display saved target
                            Text(
                                text = if (targetUsername.isNotBlank() && targetClipId.isNotBlank())
                                    "→ $targetUsername/$targetClipId"
                                else if (targetUsername.isNotBlank())
                                    "→ $targetUsername / ⚠ set clip-id"
                                else
                                    "Direct target (tap ✏ to set)...",
                                fontSize = 13.sp,
                                color = when {
                                    targetUsername.isNotBlank() && targetClipId.isNotBlank() -> Color(0xFF222222)
                                    targetUsername.isNotBlank() -> Color(0xFFFF9800)
                                    else -> Color.LightGray
                                },
                                modifier = Modifier.weight(1f)
                            )
                            IconButton(
                                onClick = { isEditingTarget = true },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = "Edit", tint = Color.Gray)
                            }
                        }
                    }
                    // ────────────────────────────────────────────────────────

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth().weight(3f),
                        horizontalArrangement = Arrangement.spacedBy(20.dp)
                    ) {
                        Column(
                            modifier = Modifier.weight(2f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = inputText,
                                onValueChange = { inputText = it },
                                modifier = Modifier.weight(1f).fillMaxWidth()
                                    .clip(RoundedCornerShape(20.dp)).background(Color.White),
                                shape = RoundedCornerShape(20.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    unfocusedContainerColor = Color.White,
                                    focusedContainerColor = Color.White,
                                    unfocusedBorderColor = Color.Transparent,
                                    focusedBorderColor = Color.Transparent,
                                    cursorColor = Color.Black
                                ),
                                placeholder = { Text("Edit Text here now...") }
                            )
                            Button(
                                onClick = { inputText = "" },
                                modifier = Modifier.fillMaxWidth().height(55.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                                contentPadding = PaddingValues(0.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.tarea),
                                    contentDescription = "Clear",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.weight(1.2f).fillMaxHeight(),
                            verticalArrangement = Arrangement.spacedBy(20.dp)
                        ) {
                            Button(
                                onClick = {
                                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    val clipData: ClipData? = clipboard.primaryClip
                                    if (clipData != null && clipData.itemCount > 0) {
                                        inputText = clipData.getItemAt(0).text.toString()
                                    }
                                },
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                                contentPadding = PaddingValues(0.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.paste),
                                    contentDescription = "Paste",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }

                            Button(
                                onClick = { onSendClicked() },
                                enabled = !isProcessing,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
                                contentPadding = PaddingValues(0.dp),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Image(
                                    painter = painterResource(id = R.drawable.send),
                                    contentDescription = "Send",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.weight(0.5f))
                }
            }
        }
    }
}