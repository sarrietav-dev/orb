package dev.orb.app

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat

/**
 * Minimal Phase 0 spike Activity validating:
 * - Native `SurfaceView` layered behind a Compose floating orb
 * - Orb taps never leak through to the video surface beneath
 * - App-owned [RemoteImeProxyView] handles composing + commits + password flags
 * - Floating orb stays above `WindowInsets.ime` when the soft keyboard opens
 */
class ImeVideoSpikeActivity : ComponentActivity() {
    var surfaceTaps by mutableIntStateOf(0)
    var orbTaps by mutableIntStateOf(0)
    var surfaceCreated: Boolean = false
    lateinit var imeProxyView: RemoteImeProxyView
    val committedLog = mutableListOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        imeProxyView = RemoteImeProxyView(this).apply {
            onTextCommitted = { committedLog.add(it) }
        }

        setContent {
            MaterialTheme {
                Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                    // Underlying video surface layer
                    AndroidView(
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("video_surface"),
                        factory = { ctx ->
                            SurfaceView(ctx).apply {
                                holder.addCallback(object : SurfaceHolder.Callback {
                                    override fun surfaceCreated(holder: SurfaceHolder) {
                                        surfaceCreated = true
                                    }
                                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
                                    override fun surfaceDestroyed(holder: SurfaceHolder) {
                                        surfaceCreated = false
                                    }
                                })
                                setOnClickListener { surfaceTaps++ }
                            }
                        },
                    )

                    // Zero-visual focusable IME proxy anchored behind orb
                    AndroidView(
                        modifier = Modifier.size(1.dp).align(Alignment.TopStart),
                        factory = { imeProxyView },
                    )

                    // Floating Orb overlay obeying safeDrawing + IME insets
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime))
                            .padding(16.dp)
                            .size(56.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF4F8CFF))
                            .testTag("floating_orb")
                            .clickable {
                                orbTaps++
                                imeProxyView.requestFocus()
                                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                                imm.showSoftInput(imeProxyView, InputMethodManager.SHOW_IMPLICIT)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "ORB", color = Color.White)
                    }
                }
            }
        }
    }
}
