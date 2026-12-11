package com.example.aiglassesdirect

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream

enum class OpusPipelineState { Idle, Start, Recording, Stop }

/**
 * Opus Audio Stream Pipeline for RecordControl(4613) & RecordData(4614):
 * - State machine: Idle -> Start -> Recording -> Stop
 * - Decodes [index 2B BE][len 1B][opusFrame len B]
 * - Pluggable Opus->PCM decoder hook + optional debug dump (.opus.frames & .pcm)
 */
class OpusAudioPipeline(
    private val context: Context,
    private val enableDebugDump: Boolean = false,
) {
    private val _state = MutableStateFlow(OpusPipelineState.Idle)
    val state: StateFlow<OpusPipelineState> = _state.asStateFlow()

    private val _frameCount = MutableStateFlow(0)
    val frameCount: StateFlow<Int> = _frameCount.asStateFlow()

    private val _totalBytes = MutableStateFlow(0)
    val totalBytes: StateFlow<Int> = _totalBytes.asStateFlow()

    var opusDecoder: ((ByteArray) -> ShortArray)? = null
    var onPcmReady: ((ShortArray) -> Unit)? = null

    private var opusDumpStream: FileOutputStream? = null
    private var pcmDumpStream: FileOutputStream? = null

    @Synchronized
    fun onRecordControl(control: RecordControlState) {
        when (control) {
            RecordControlState.Start -> {
                closeDumpFiles()
                _frameCount.value = 0
                _totalBytes.value = 0
                _state.value = OpusPipelineState.Start
                if (enableDebugDump) openDumpFiles()
            }
            RecordControlState.Recording -> {
                _state.value = OpusPipelineState.Recording
            }
            RecordControlState.Stop, RecordControlState.Cancel -> {
                _state.value = OpusPipelineState.Stop
                closeDumpFiles()
            }
        }
    }

    @Synchronized
    fun onRecordData(frame: RecordDataFrame) {
        if (_state.value == OpusPipelineState.Idle || _state.value == OpusPipelineState.Start) {
            _state.value = OpusPipelineState.Recording
        }
        _frameCount.value += 1
        _totalBytes.value += frame.opusFrame.size

        // Optional length-prefixed .opus.frames debug dump
        opusDumpStream?.let { os ->
            os.write(byteArrayOf(((frame.index ushr 8) and 0xFF).toByte(), (frame.index and 0xFF).toByte(), frame.length.toByte()))
            os.write(frame.opusFrame)
        }

        // Plug native libopus / MediaCodec decoder to convert Opus frames to 16kHz PCM
        val pcm = opusDecoder?.invoke(frame.opusFrame)
        if (pcm != null) {
            pcmDumpStream?.let { ps ->
                val le = ByteArray(pcm.size * 2)
                for (i in pcm.indices) {
                    le[i * 2] = (pcm[i].toInt() and 0xFF).toByte()
                    le[i * 2 + 1] = ((pcm[i].toInt() ushr 8) and 0xFF).toByte()
                }
                ps.write(le)
            }
            onPcmReady?.invoke(pcm)
        }
    }

    @Synchronized
    fun reset() {
        closeDumpFiles()
        _state.value = OpusPipelineState.Idle
        _frameCount.value = 0
        _totalBytes.value = 0
    }

    private fun openDumpFiles() {
        val dir = File(context.filesDir, "opus_debug").apply { mkdirs() }
        val ts = System.currentTimeMillis()
        opusDumpStream = FileOutputStream(File(dir, "glass_$ts.opus.frames"))
        pcmDumpStream = FileOutputStream(File(dir, "glass_$ts.pcm"))
    }

    private fun closeDumpFiles() {
        runCatching { opusDumpStream?.flush(); opusDumpStream?.close() }
        runCatching { pcmDumpStream?.flush(); pcmDumpStream?.close() }
        opusDumpStream = null
        pcmDumpStream = null
    }
}
