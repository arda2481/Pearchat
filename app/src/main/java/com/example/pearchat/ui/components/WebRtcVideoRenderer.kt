package com.example.pearchat.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoTrack

private class TrackSinkHolder(
    var attachedTrack: VideoTrack? = null
)

/**
 * WebRTC SurfaceViewRenderer yasam dongusunu guvenle yonetir:
 * - Audio-only gecisinde veya arama kapandiginda removeSink(...) -> clearImage() -> release()
 *   sirasini deterministik olarak uygular, EGL cokmelerini ve siyah ekran kalintisini onler.
 */
@Composable
fun WebRtcVideoRenderer(
    videoTrack: VideoTrack?,
    eglBaseContext: EglBase.Context,
    modifier: Modifier = Modifier,
    isMirror: Boolean = false,
    isOverlay: Boolean = false,
    scalingType: RendererCommon.ScalingType = RendererCommon.ScalingType.SCALE_ASPECT_FILL
) {
    val context = LocalContext.current
    val sinkHolder = remember { TrackSinkHolder() }

    val renderer = remember(eglBaseContext) {
        SurfaceViewRenderer(context).apply {
            init(eglBaseContext, null)
            setScalingType(scalingType)
            setEnableHardwareScaler(true)
            setMirror(isMirror)
            setZOrderMediaOverlay(isOverlay)
        }
    }

    // 1. Genel renderer serbest birakma etkisi (Composable agactan ciktiginda son adimda release eder)
    DisposableEffect(renderer) {
        onDispose {
            sinkHolder.attachedTrack?.let { track ->
                runCatching { track.removeSink(renderer) }
            }
            sinkHolder.attachedTrack = null
            runCatching { renderer.clearImage() }
            runCatching { renderer.release() }
        }
    }

    // 2. VideoTrack baglama/ayirma etkisi (Track degistiginde veya audio-only oldugunda once sink ayrilir)
    DisposableEffect(renderer, videoTrack) {
        val previous = sinkHolder.attachedTrack
        if (previous != null && previous !== videoTrack) {
            runCatching { previous.removeSink(renderer) }
            runCatching { renderer.clearImage() }
            sinkHolder.attachedTrack = null
        }

        if (videoTrack != null && sinkHolder.attachedTrack !== videoTrack) {
            runCatching {
                videoTrack.addSink(renderer)
                sinkHolder.attachedTrack = videoTrack
            }
        }

        onDispose {
            sinkHolder.attachedTrack?.let { track ->
                runCatching { track.removeSink(renderer) }
            }
            sinkHolder.attachedTrack = null
            runCatching { renderer.clearImage() }
        }
    }

    AndroidView(
        factory = { renderer },
        update = { view ->
            view.setMirror(isMirror)
            view.setScalingType(scalingType)
        },
        modifier = modifier
    )
}
