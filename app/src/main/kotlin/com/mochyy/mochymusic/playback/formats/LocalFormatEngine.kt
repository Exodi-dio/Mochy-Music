// LocalFormatEngine.kt

// the local format engine: opens the audio files media3 has no extractor for (aiff, ape, wavpack, dsd dsf/dff,
// tta, musepack, wave64, caf, au, amr...) with the kiteaudio decoder and hands them to the player as a seekable
// pcm stream (a synthetic float32 WAV over the decoded samples, rf64 when the data passes 4 gib). anything
// media3 or ffmpeg already opens stays on those.

package com.mochyy.mochymusic.playback.formats

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import io.github.yuroyami.kiteaudio.codec.AudioDecoder
import io.github.yuroyami.kiteaudio.codec.AudioFrame
import io.github.yuroyami.kiteaudio.codec.AudioKodec
import io.github.yuroyami.kiteaudio.codec.AudioSource
import io.github.yuroyami.kiteaudio.codec.DecodeOptions
import io.github.yuroyami.kiteaudio.codec.tag.TagBundle
import io.github.yuroyami.kiteaudio.codec.tag.TagField
import io.github.yuroyami.kiteaudio.core.AudioFormat as KiteAudioFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** what the engine knows about a file before playing it */
data class LocalFormatInfo(
    val container: String,
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val bitDepth: Int?,
    val durationMs: Long,
    val lossless: Boolean,
)

/** what the engine reads out of an exotic file's tags, for the importer */
data class LocalFormatTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val albumArtist: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
    val artwork: ByteArray?,
    val lyrics: String?,
    val sampleRate: Int?,
    val channels: Int?,
    val bitDepth: Int?,
    val durationMs: Long,
    val codec: String,
    val container: String,
    val lossless: Boolean,
)

/**
 * Decides whether a local file is one media3 (even with ffmpeg) cannot open and the kiteaudio engine should.
 * The check is by extension and by sniffing the first bytes, so an aiff named .bin still routes here.
 */
object LocalFormatEngine {
    // containers media3 has no extractor for. anything else is left to media3/ffmpeg.
    private val ExoticExtensions = setOf(
        "aif", "aiff", "aifc", "ape", "wv", "wvc", "dsf", "dff", "tta", "mpc", "mp+", "tak",
        "w64", "caf", "au", "snd", "awb", "lbc", "ofr", "shn",
    )

    // media3 opens these itself, so never route them to the engine (even if a name says otherwise)
    private val NativeExtensions = setOf(
        "mp3", "m4a", "m4b", "aac", "mp4", "flac", "ogg", "oga", "opus", "wav", "mkv", "mka", "webm",
        "ac3", "eac3", "ec3", "dts", "ts", "m2ts", "3gp",
    )

    /** true when [uri] names a file the engine should open instead of media3 */
    fun handles(context: Context, uri: Uri): Boolean {
        if (uri.scheme != "content" && uri.scheme != "file") return false
        val name = displayName(context, uri)
        val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext in NativeExtensions) return false
        if (ext in ExoticExtensions) return true
        // sniff a few bytes for the file's real container
        return runCatching {
            openFileSource(context, uri).use { source ->
                val head = ByteArray(64)
                val n = source.readAt(0, head, 0, head.size)
                if (n > 0) head.copyOf(n).sniffExotic() else false
            }
        }.getOrDefault(false)
    }

    // the file's real name: a file uri's last segment, or a content uri's display name (its last segment is just a row id)
    private fun displayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment?.substringAfterLast('/')
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { '.' in it }
    }

    private fun ByteArray.sniffExotic(): Boolean {
        fun ascii(off: Int, s: String) = size >= off + s.length && s.indices.all { this[off + it] == s[it].code.toByte() }
        return when {
            ascii(0, "wvpk") || ascii(0, "DSD ") || ascii(0, "DSF ") -> true
            ascii(0, "RIFF") && ascii(8, "dff") -> true
            ascii(0, "caff") -> true // CAF
            ascii(0, "TTA1") -> true
            ascii(0, "MPCK") || ascii(0, "MP+") || ascii(0, "mpp") -> true // musepack
            ascii(0, "tak") -> true
            ascii(0, "FORM") && (ascii(8, "AIF") || ascii(8, "AIFC") || ascii(8, "AIFF")) -> true
            ascii(0, "#!AMR") -> true
            ascii(0, "MAC ") -> true // monkey's audio
            else -> false
        }
    }

    /** reads the header info of a file the engine handles, or null when kiteaudio cannot decode it */
    fun probe(context: Context, uri: Uri): LocalFormatInfo? = runCatching {
        openFileSource(context, uri).use { src ->
            val info = AudioKodec.probe(src)
            if (!info.container.isDecodable) return@use null
            LocalFormatInfo(
                container = info.container.displayName,
                codec = info.codec.displayName,
                sampleRate = info.format.sampleRate,
                channels = info.format.channels,
                bitDepth = info.bitDepth,
                durationMs = info.durationFrames?.let { it * 1000L / info.format.sampleRate } ?: 0L,
                lossless = info.codec.isLossless,
            )
        }
    }.getOrNull()

    /** reads the tags of an exotic file with kiteaudio (media3's retriever can't open these containers) */
    fun readTags(context: Context, uri: Uri): LocalFormatTags? = runCatching {
        openFileSource(context, uri).use { src ->
            val info = AudioKodec.probe(src)
            if (!info.container.isDecodable) return@use null
            val tags: TagBundle = runCatching { AudioKodec.readTags(src, DecodeOptions(tolerant = true)) }.getOrDefault(TagBundle.EMPTY)
            val year = tags[TagField.DATE]?.take(4)?.toIntOrNull() ?: tags[TagField.ORIGINAL_DATE]?.take(4)?.toIntOrNull()
            LocalFormatTags(
                title = tags[TagField.TITLE],
                artist = tags[TagField.ARTIST],
                album = tags[TagField.ALBUM],
                albumArtist = tags[TagField.ALBUM_ARTIST],
                trackNumber = tags.number(TagField.TRACK_NUMBER),
                discNumber = tags.number(TagField.DISC_NUMBER),
                year = year,
                genre = tags[TagField.GENRE],
                artwork = tags.cover?.bytes,
                lyrics = tags[TagField.LYRICS],
                sampleRate = info.format.sampleRate,
                channels = info.format.channels,
                bitDepth = info.bitDepth,
                durationMs = info.durationFrames?.let { it * 1000L / info.format.sampleRate } ?: 0L,
                codec = info.codec.displayName,
                container = info.container.displayName,
                lossless = info.codec.isLossless,
            )
        }
    }.getOrNull()
}

private fun openFileSource(context: Context, uri: Uri): AudioSource {
    val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
        ?: throw IOException("cannot open $uri")
    val statSize = runCatching { pfd.statSize }.getOrDefault(-1L)
    val input = ParcelFileDescriptor.AutoCloseInputStream(pfd)
    val channel = input.channel
    val size = if (statSize > 0) statSize else runCatching { channel.size() }.getOrDefault(-1L)
    return object : AudioSource {
        override val size: Long = size
        override fun readAt(position: Long, into: ByteArray, offset: Int, count: Int): Int {
            if (count == 0) return 0
            if (position < 0 || (size >= 0 && position >= size)) return -1
            val buf = ByteBuffer.wrap(into, offset, count)
            var read = 0
            while (read < count) {
                val r = channel.read(buf, position + read)
                if (r <= 0) break
                read += r
            }
            return if (read == 0) -1 else read
        }

        override fun close() {
            runCatching { channel.close() }
            runCatching { input.close() }
        }
    }
}

/**
 * A DataSource that presents a kiteaudio-decodable file to media3 as a seekable float32 WAV stream.
 * The first bytes are a synthetic WAV header; the rest are decoded float32 samples.
 * Seeks are sample-accurate through the decoder's own seek.
 */
@OptIn(UnstableApi::class)
class DecodedAudioDataSource(private val context: Context) : BaseDataSource(/* isNetwork= */ false) {
    private var uri: Uri? = null
    private var decoder: AudioDecoder? = null
    private var format: KiteAudioFormat? = null
    private var totalFrames: Long = -1L
    private var header: ByteArray = ByteArray(0)
    private var channels: Int = 2
    private var bytesPerFrame: Int = 8
    private var position: Long = 0 // byte position in the synthetic WAV stream
    private var eof = false
    private var pending: ByteArray? = null
    private var pendingPos = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        val source = openFileSource(context, dataSpec.uri)
        // the duration is needed for the WAV header, probe first, the stream has no length field of its own
        val probedFrames = runCatching { AudioKodec.probe(source).durationFrames }.getOrNull()
        val opened = try {
            AudioKodec.open(source, DecodeOptions(tolerant = true, allowSlowSeek = true))
        } catch (e: Exception) {
            runCatching { source.close() }
            throw IOException("local format engine: cannot open ${dataSpec.uri}", e)
        }
        decoder = opened
        val f = opened.format
        format = f
        channels = f.channels
        bytesPerFrame = channels * 4
        totalFrames = opened.durationFrames ?: probedFrames ?: -1L
        header = buildWavHeader(f, totalFrames)
        position = dataSpec.position
        eof = false
        pending = null
        pendingPos = 0
        val dataStart = header.size.toLong()
        if (position > dataStart) {
            val frame = ((position - dataStart) / bytesPerFrame).coerceAtLeast(0L)
            runCatching { opened.seek(frame) }
        }
        if (totalFrames >= 0 && position >= streamLength()) eof = true
        transferStarted(dataSpec)
        return if (totalFrames >= 0) (streamLength() - dataSpec.position).coerceAtLeast(0L) else C.LENGTH_UNSET.toLong()
    }

    private fun streamLength(): Long = header.size + totalFrames * bytesPerFrame

    private fun buildWavHeader(f: KiteAudioFormat, framesIn: Long): ByteArray {
        val ch = f.channels
        val blockAlign = ch * 4
        // an unknown duration cannot size the header's data chunk: read to end of stream, capped at 0xffff0000
        val frames = if (framesIn > 0) framesIn else 0xFFFFFFFFL / blockAlign
        val dataBytes = frames * blockAlign
        val byteRate = f.sampleRate * blockAlign
        val big = dataBytes + 36 > 0xFFFFFFFFL
        if (big) {
            // rf64: a ds64 chunk carries the real 64-bit sizes, the riff/data size fields stay 0xffffffff
            val out = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
            out.put("RF64".toByteArray(Charsets.US_ASCII))
            out.putInt(-1)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("ds64".toByteArray(Charsets.US_ASCII))
            out.putInt(28)
            out.putLong(36 + dataBytes) // riffSize
            out.putLong(dataBytes) // dataSize
            out.putLong(frames) // sampleCount
            out.putInt(0) // tableLength
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16)
            out.putShort(3)
            out.putShort(ch.toShort())
            out.putInt(f.sampleRate)
            out.putInt(byteRate)
            out.putShort(blockAlign.toShort())
            out.putShort(32)
            out.put("data".toByteArray(Charsets.US_ASCII))
            out.putInt(-1)
            return out.array()
        }
        val out = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt((36 + dataBytes).toInt())
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(3) // WAVE_FORMAT_IEEE_FLOAT
        out.putShort(ch.toShort())
        out.putInt(f.sampleRate)
        out.putInt(byteRate)
        out.putShort(blockAlign.toShort())
        out.putShort(32)
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(dataBytes.toInt())
        return out.array()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (eof) return C.RESULT_END_OF_INPUT
        if (totalFrames >= 0 && position >= streamLength()) return C.RESULT_END_OF_INPUT
        var written = 0
        val headerSize = header.size
        if (position < headerSize) {
            val n = min(length, (headerSize - position).toInt())
            System.arraycopy(header, position.toInt(), buffer, offset, n)
            position += n
            written += n
            if (written == length) return written
        }
        val dec = decoder ?: return if (written > 0) written else C.RESULT_END_OF_INPUT
        while (written < length) {
            val pend = pending
            if (pend == null || pendingPos >= pend.size) {
                val frame: AudioFrame? = try {
                    dec.nextFrame()
                } catch (e: Exception) {
                    throw IOException("local format engine: decode failed at $uri", e)
                }
                if (frame == null) {
                    eof = true
                    break
                }
                val samples = frame.samples
                val count = frame.frameCount * channels
                val bytes = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until count) bytes.putFloat(samples[i])
                pending = bytes.array()
                pendingPos = 0
            }
            val p = pending ?: break
            val n = min(length - written, p.size - pendingPos)
            System.arraycopy(p, pendingPos, buffer, offset + written, n)
            pendingPos += n
            written += n
            position += n
        }
        if (written > 0) bytesTransferred(written)
        return if (written > 0) written else C.RESULT_END_OF_INPUT
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        runCatching { decoder?.close() }
        decoder = null
        pending = null
        transferEnded()
    }

    /** a factory that gives media3 this engine's data source */
    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = DecodedAudioDataSource(context)
    }
}
