package com.videocompressor

import android.content.ContentValues
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.concurrent.thread

data class Preset(val title: String, val height: Int, val bitrate: Int)

private val PRESETS = listOf(
    Preset("Высокое качество (1080p)", 1080, 6_000_000),
    Preset("Среднее (720p)", 720, 2_500_000),
    Preset("Маленький размер (480p, для мессенджеров)", 480, 1_000_000),
)

class MainActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var transformer: Transformer? = null
    private var progressRunnable: Runnable? = null
    private var currentOut: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    CompressorScreen()
                }
            }
        }
    }

    override fun onDestroy() {
        cancelCompress()
        super.onDestroy()
    }

    // ---------- UI ----------

    @Composable
    private fun CompressorScreen() {
        var uri by remember { mutableStateOf<Uri?>(null) }
        var inSize by remember { mutableStateOf(0L) }
        var preset by remember { mutableStateOf(PRESETS[1]) }
        var working by remember { mutableStateOf(false) }
        var progress by remember { mutableStateOf(0) }
        var status by remember { mutableStateOf("") }
        var outSize by remember { mutableStateOf<Long?>(null) }

        val picker = rememberLauncherForActivityResult(
            ActivityResultContracts.PickVisualMedia()
        ) { picked ->
            if (picked != null) {
                uri = picked
                inSize = querySize(picked)
                outSize = null
                status = ""
            }
        }

        val current = uri

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("Сжатие видео", style = MaterialTheme.typography.headlineMedium)

            Button(
                onClick = {
                    picker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                    )
                },
                enabled = !working,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (current == null) "Выбрать видео" else "Выбрать другое видео")
            }

            if (current != null) {
                Text("Размер исходного файла: ${fmt(inSize)}")
                Text("Качество", style = MaterialTheme.typography.titleMedium)

                PRESETS.forEach { p ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(
                                selected = p == preset,
                                enabled = !working,
                                role = Role.RadioButton,
                                onClick = { preset = p }
                            ),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = p == preset, onClick = null, enabled = !working)
                        Text(p.title, modifier = Modifier.padding(start = 8.dp))
                    }
                }

                if (!working) {
                    Button(
                        onClick = {
                            working = true
                            progress = 0
                            status = ""
                            outSize = null
                            compress(
                                uri = current,
                                preset = preset,
                                onProgress = { progress = it },
                                onResult = { size, error ->
                                    working = false
                                    if (error != null) {
                                        status = "Ошибка: $error"
                                    } else {
                                        outSize = size
                                        status = "Готово! Видео сохранено в галерею (папка Movies/Compressed)"
                                    }
                                }
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Сжать")
                    }
                } else {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("Сжатие: $progress%")
                    OutlinedButton(
                        onClick = {
                            cancelCompress()
                            working = false
                            status = "Отменено"
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Отмена")
                    }
                }
            }

            val out = outSize
            if (out != null && inSize > 0) {
                val percent = 100 - (out * 100 / inSize)
                Text("Было: ${fmt(inSize)} → стало: ${fmt(out)} (−$percent%)")
            }
            if (status.isNotEmpty()) {
                Text(status)
            }
        }
    }

    // ---------- Compression ----------

    private fun compress(
        uri: Uri,
        preset: Preset,
        onProgress: (Int) -> Unit,
        onResult: (Long?, String?) -> Unit
    ) {
        val (srcHeight, srcBitrate) = readVideoInfo(uri)
        val outFile = File(cacheDir, "compressed_${System.currentTimeMillis()}.mp4")
        currentOut = outFile

        // Не увеличиваем разрешение, если исходное видео уже меньше
        val videoEffects = mutableListOf<Effect>()
        if (srcHeight > preset.height) {
            videoEffects.add(Presentation.createForHeight(preset.height))
        }

        // Не ставим битрейт выше исходного
        val targetBitrate = if (srcBitrate > 0) {
            minOf(preset.bitrate, (srcBitrate * 0.9).toInt())
        } else {
            preset.bitrate
        }

        val encoderFactory = DefaultEncoderFactory.Builder(this)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(targetBitrate).build()
            )
            .build()

        val edited = EditedMediaItem.Builder(MediaItem.fromUri(uri))
            .setEffects(Effects(emptyList(), videoEffects))
            .build()

        val t = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    stopProgress()
                    thread {
                        val size = outFile.length()
                        val saved = saveToGallery(outFile)
                        runOnUiThread {
                            if (saved) onResult(size, null)
                            else onResult(null, "не удалось сохранить файл в галерею")
                        }
                    }
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    stopProgress()
                    outFile.delete()
                    onResult(null, exportException.message ?: "неизвестная ошибка")
                }
            })
            .build()

        transformer = t
        t.start(edited, outFile.absolutePath)

        val holder = ProgressHolder()
        val r = object : Runnable {
            override fun run() {
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    onProgress(holder.progress)
                }
                handler.postDelayed(this, 500)
            }
        }
        progressRunnable = r
        handler.post(r)
    }

    private fun cancelCompress() {
        stopProgress()
        transformer?.cancel()
        transformer = null
        currentOut?.delete()
        cu
