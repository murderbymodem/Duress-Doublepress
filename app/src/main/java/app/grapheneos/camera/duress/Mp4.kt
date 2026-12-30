package app.grapheneos.camera.duress

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/*
 * An MP4 that is playable however suddenly it ends, and an ordinary one once it's finished.
 *
 * While recording it's a fragmented MP4: a header (moov), then a moof + mdat pair about every second.
 * Players take those, but many can't skip through them. So finishing appends an ordinary index of the
 * whole file, and relabels everything before it as one big block of data. No video is copied or moved.
 *
 * The header itself, with the codec's details and the metadata, comes from media3. Its own fragmented
 * muxer isn't used beyond that, as it doesn't write when each fragment begins: sound and picture would
 * drift apart over hours.
 *
 * Free of Android types, for unit tests.
 */
object Mp4 {
    val FTYP = box("ftyp") {
        writeBytes("isom")
        writeInt(0x200)
        writeBytes("isomiso6mp42")
    }

    internal class Box(val type: String, val start: Int, val body: Int, val end: Int)

    internal fun box(type: String, content: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).apply {
            writeInt(0)
            writeBytes(type)
            content()
        }
        return bytes.toByteArray().also { ByteBuffer.wrap(it).putInt(0, it.size) }
    }

    private fun type(value: Int) = String(ByteBuffer.allocate(4).putInt(value).array(), Charsets.ISO_8859_1)

    internal fun children(data: ByteBuffer, from: Int, to: Int): List<Box> {
        val boxes = ArrayList<Box>()
        var at = from
        while (at + 8 <= to) {
            val size = data.getInt(at)
            if (size < 8 || size > to - at) throw IOException("bad box at $at")
            boxes.add(Box(type(data.getInt(at + 4)), at, at + 8, at + size))
            at += size
        }
        return boxes
    }

    internal fun find(data: ByteBuffer, parent: Box, vararg path: String): Box? =
        path.fold(parent as Box?) { box, name ->
            box?.let { b -> children(data, b.body, b.end).find { it.type == name } }
        }

    /** Out of a file that has one near its start. */
    fun moovIn(file: ByteArray): ByteArray {
        val moov = children(ByteBuffer.wrap(file), 0, file.size).first { it.type == "moov" }
        return file.copyOfRange(moov.start, moov.end)
    }

    internal fun root(box: ByteBuffer) = children(box, 0, box.limit()).first()

    internal fun read(input: FileChannel, at: Long, size: Int): ByteBuffer {
        val data = ByteBuffer.allocate(size)
        while (data.hasRemaining()) {
            if (input.read(data, at + data.position()) < 0) throw IOException("the file ends early")
        }
        data.flip()
        return data
    }

    internal fun write(output: FileChannel, at: Long, data: ByteBuffer) {
        var position = at
        while (data.hasRemaining()) position += output.write(data, position)
    }

    /** A size and type as they are at the head of a box, for boxes that may not fit in memory. */
    private fun bigHeader(type: String, size: Long): ByteArray =
        ByteBuffer.allocate(16).putInt(1).put(type.toByteArray()).putLong(size).array()

    /** Calls [onFragment] for each complete fragment and returns where the last one ends. */
    private fun scan(input: FileChannel, from: Long, to: Long, onFragment: (ByteBuffer, Long) -> Unit): Long {
        var at = from
        while (at + 16 <= to) {
            val head = read(input, at, 8)
            val moofSize = head.getInt(0)
            if (type(head.getInt(4)) != "moof" || moofSize !in 8..MAX_BOX || at + moofSize + 8 > to) break
            val mdat = read(input, at + moofSize, 8)
            val mdatSize = mdat.getInt(0).toLong() and 0xffffffffL
            if (type(mdat.getInt(4)) != "mdat" || mdatSize < 8 || at + moofSize + mdatSize > to) break
            onFragment(read(input, at, moofSize), at)
            at += moofSize + mdatSize
        }
        return at
    }

    /**
     * Turns a recording into an ordinary MP4, whether it was stopped or cut off. Harmless to repeat.
     * Whatever goes wrong on the way, the file stays as playable as it was.
     *
     * @return where the recorded data ends
     */
    fun finish(input: FileChannel, output: FileChannel, header: ByteArray? = null): Long {
        val size = input.size()
        val first = read(input, 0, 8)
        if (type(first.getInt(4)) != "ftyp") throw IOException("not one of our files")
        val start = first.getInt(0).toLong()
        val head = read(input, start, 16)
        if (type(head.getInt(4)) == "mdat") return start + head.getLong(8)

        val moov = read(input, start, head.getInt(0))
        val free = read(input, start + moov.limit(), 8).getInt(0)
        val index = Index()
        val end = scan(input, start + moov.limit() + free, size, index::add)
        if (index.isEmpty) return end

        val last = index.moov(header?.let(ByteBuffer::wrap) ?: moov, 0)
        try {
            // Not called an index until all of it is there
            System.arraycopy("free".toByteArray(), 0, last, 4, 4)
            if (size > end) output.truncate(end)
            write(output, end, ByteBuffer.wrap(last))
            output.force(false)
        } catch (e: IOException) {
            runCatching { output.truncate(end) }
            throw e
        }
        write(output, end + 4, ByteBuffer.wrap("moov".toByteArray()))
        write(output, start, ByteBuffer.wrap(bigHeader("mdat", end - start)))
        output.force(false)
        return end
    }

    /**
     * What to put in front of the bytes from [start] to [end], which must be whole fragments, to make
     * them an ordinary MP4 of their own. Always the same for the same input, so uploads can resume.
     */
    fun pieceHeader(input: FileChannel, start: Long, end: Long, header: ByteArray): ByteArray {
        val index = Index()
        if (scan(input, start, end, index::add) != end || index.isEmpty) {
            // Trying again wouldn't help, as with a file that's gone
            throw FileNotFoundException("incomplete piece")
        }
        val moov = ByteBuffer.wrap(header)
        val size = FTYP.size + index.moov(moov, 0).size + 16
        return FTYP + index.moov(moov, size - start) + bigHeader("mdat", 16 + end - start)
    }

    private const val MAX_BOX = 16 * 1024 * 1024

    private class Ints {
        var values = IntArray(1024)
        var size = 0
        fun add(value: Int) {
            if (size == values.size) values = values.copyOf(size * 2)
            values[size++] = value
        }
    }

    private class Track {
        val sizes = Ints()
        val durations = Ints()
        val keys = Ints()
        val chunkSizes = Ints()
        val chunks = ArrayList<Long>()
        var start = 0L
        var end = 0L
    }

    /** Where every sample is, gathered from the fragments. */
    private class Index {
        private val tracks = HashMap<Int, Track>()
        val isEmpty get() = tracks.isEmpty()

        fun add(moof: ByteBuffer, at: Long) {
            val root = root(moof)
            for (traf in children(moof, root.body, root.end).filter { it.type == "traf" }) {
                val track = tracks.getOrPut(moof.getInt(find(moof, traf, "tfhd")!!.body + 4)) { Track() }
                val time = moof.getLong(find(moof, traf, "tfdt")!!.body + 4)
                if (track.sizes.size == 0) {
                    track.start = time
                } else {
                    val last = track.durations.size - 1
                    track.durations.values[last] =
                        (track.durations.values[last] + time - track.end).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                }
                track.end = time
                val trun = find(moof, traf, "trun")!!.body
                val count = moof.getInt(trun + 4)
                track.chunks.add(at + moof.getInt(trun + 8))
                track.chunkSizes.add(count)
                for (i in 0 until count) {
                    val sample = trun + 12 + i * 12
                    track.durations.add(moof.getInt(sample))
                    track.end += moof.getInt(sample)
                    track.sizes.add(moof.getInt(sample + 4))
                    if (moof.getInt(sample + 8) == KEY) track.keys.add(track.sizes.size)
                }
            }
        }

        /** The [header] with this index in it. Positions in the file are moved by [shift]. */
        fun moov(header: ByteBuffer, shift: Long): ByteArray {
            val root = root(header)
            val boxes = children(header, root.body, root.end)
            val movieScale = header.getInt(boxes.first { it.type == "mvhd" }.body + 12).toLong()
            val traks = boxes.filter { it.type == "trak" }.mapNotNull { trak ->
                tracks[header.getInt(find(header, trak, "tkhd")!!.body + 12)]?.let { trak to it }
            }.toMap()
            val scales = traks.keys.associateWith {
                header.getInt(find(header, it, "mdia", "mdhd")!!.body + 12).toLong()
            }
            fun movieTime(trak: Box, time: Long) = time * movieScale / scales[trak]!!
            val begin = traks.minOf { (trak, track) -> movieTime(trak, track.start) }
            val duration = traks.maxOf { (trak, track) -> movieTime(trak, track.end) } - begin

            return box("moov") {
                for (box in boxes) when (box.type) {
                    "mvhd" -> write(patched(header, box, 16, duration))
                    "mvex" -> {}
                    "trak" -> traks[box]?.let { track ->
                        val length = movieTime(box, track.end - track.start)
                        write(trak(header, box, track, movieTime(box, track.start) - begin, length, shift))
                    }
                    else -> write(copy(header, box))
                }
            }
        }

        private fun trak(header: ByteBuffer, trak: Box, track: Track, delay: Long, length: Long, shift: Long) = box("trak") {
            for (box in children(header, trak.body, trak.end)) when (box.type) {
                "tkhd" -> {
                    write(patched(header, box, 20, delay + length))
                    // Sound and picture don't begin at exactly the same moment
                    if (delay > 0) write(box("edts") {
                        write(box("elst") {
                            writeInt(0)
                            writeInt(2)
                            listOf(delay.toInt() to -1, length.toInt() to 0).forEach { (duration, time) ->
                                writeInt(duration)
                                writeInt(time)
                                writeInt(0x10000)
                            }
                        })
                    })
                }
                "edts" -> {}
                "mdia" -> write(box("mdia") {
                    for (inner in children(header, box.body, box.end)) when (inner.type) {
                        "mdhd" -> write(patched(header, inner, 16, track.end - track.start))
                        "minf" -> write(box("minf") {
                            for (part in children(header, inner.body, inner.end)) {
                                write(if (part.type == "stbl") stbl(header, part, track, shift) else copy(header, part))
                            }
                        })
                        else -> write(copy(header, inner))
                    }
                })
                else -> write(copy(header, box))
            }
        }

        private fun stbl(header: ByteBuffer, stbl: Box, track: Track, shift: Long) = box("stbl") {
            write(copy(header, find(header, stbl, "stsd")!!))
            write(runs("stts", track.durations) { from, to ->
                writeInt(to - from)
                writeInt(track.durations.values[from])
            })
            // Every sample of a track without pictures stands alone, which is what no table means
            if (track.keys.size < track.sizes.size) {
                write(table("stss", track.keys.values.take(track.keys.size)) { writeInt(it) })
            }
            write(runs("stsc", track.chunkSizes) { from, _ ->
                writeInt(from + 1)
                writeInt(track.chunkSizes.values[from])
                writeInt(1)
            })
            write(box("stsz") {
                writeInt(0)
                writeInt(0)
                writeInt(track.sizes.size)
                for (i in 0 until track.sizes.size) writeInt(track.sizes.values[i])
            })
            write(table("co64", track.chunks) { writeLong(it + shift) })
        }

        private fun <T> table(type: String, entries: List<T>, entry: DataOutputStream.(T) -> Unit) = box(type) {
            writeInt(0)
            writeInt(entries.size)
            entries.forEach { entry(it) }
        }

        /** A table with an entry for each stretch of equal values. There can be a million of them. */
        private fun runs(type: String, ints: Ints, entry: DataOutputStream.(Int, Int) -> Unit) = box(type) {
            val starts = Ints()
            for (i in 0 until ints.size) {
                if (i == 0 || ints.values[i] != ints.values[i - 1]) starts.add(i)
            }
            writeInt(0)
            writeInt(starts.size)
            for (i in 0 until starts.size) {
                entry(starts.values[i], if (i + 1 < starts.size) starts.values[i + 1] else ints.size)
            }
        }

        private fun copy(data: ByteBuffer, box: Box) = data.array().copyOfRange(box.start, box.end)

        private fun patched(data: ByteBuffer, box: Box, field: Int, value: Long): ByteArray {
            // media3 writes version 0 of these boxes, which has 32 bits for this
            if (data.get(box.body).toInt() != 0) throw IOException("unexpected version of ${box.type}")
            return copy(data, box).also {
                ByteBuffer.wrap(it).putInt(8 + field, value.coerceAtMost(0xffffffffL).toInt())
            }
        }
    }

    internal const val KEY = 0x02000000
    internal const val NOT_KEY = 0x01010000
}

/** Writes the growing form of the file that [Mp4] describes. The video's samples must come in order. */
class FragmentWriter(
    private val input: FileChannel,
    private val output: FileChannel,
    moov: ByteArray,
    /** Called after samples have been handed to the file system. */
    private val onWritten: () -> Unit = {},
) {
    private class Sample(val data: ByteBuffer, val time: Long, val key: Boolean)

    private inner class Track(val id: Int, val scale: Long) {
        val waiting = ArrayList<Sample>()
        var lastTime = -1L
        var lastDuration = (scale / 30).toInt()
    }

    private val tracks: List<Track>
    private val space = moov.size + SPARE
    private var header = moov
    private var sequence = 0

    /** Where the next fragment goes. Everything before is complete. */
    var position = 0L
        private set

    init {
        val data = ByteBuffer.wrap(moov)
        val root = Mp4.root(data)
        tracks = Mp4.children(data, root.body, root.end).filter { it.type == "trak" }.map {
            Track(
                data.getInt(Mp4.find(data, it, "tkhd")!!.body + 12),
                data.getInt(Mp4.find(data, it, "mdia", "mdhd")!!.body + 12).toLong()
            )
        }
        Mp4.write(output, 0, ByteBuffer.wrap(Mp4.FTYP))
        writeHeader()
        position = Mp4.FTYP.size.toLong() + space
    }

    /** New metadata for the same tracks, such as a location that has only just been found. */
    fun replaceHeader(moov: ByteArray) {
        if (moov.size + 8 > space) return
        header = moov
        writeHeader()
    }

    private fun writeHeader() {
        val data = ByteBuffer.allocate(space)
        data.put(header).putInt(space - header.size).put("free".toByteArray())
        data.clear()
        Mp4.write(output, Mp4.FTYP.size.toLong(), data)
    }

    /**
     * @param track in the order that the header has them, the picture first
     * @param data as it goes into the file. Kept until it's written.
     * @return whether [position] is now right before this sample, and it's a key frame
     */
    fun write(track: Int, data: ByteBuffer, ptsUs: Long, key: Boolean): Boolean {
        val target = tracks[track]
        val time = maxOf((ptsUs * target.scale + 500_000) / 1_000_000, target.lastTime + 1)
        var atKey = false
        if (track == 0 && target.waiting.isNotEmpty()) {
            val length = (time - target.waiting.first().time) * 1000 / target.scale
            // The first soon, so that it's known early on that recording works
            if (key || length >= (if (sequence == 0) FIRST_MS else LONGEST_MS)) {
                flush(time)
                atKey = key
            }
        }
        target.lastTime = time
        target.waiting.add(Sample(data, time, key))
        return atKey
    }

    /** Writes what's waiting: all pictures up to [until], or everything if this is the end. */
    private fun flush(until: Long?) {
        val parts = tracks.mapIndexed { i, track ->
            // How long the last sound lasts is known once the next one arrives
            val ready = if (i == 0 || until == null) track.waiting.toList() else track.waiting.dropLast(1)
            val next = when {
                until == null -> null
                i == 0 -> until
                else -> track.waiting.lastOrNull()?.time
            }
            val durations = ready.indices.map { n ->
                val end = ready.getOrNull(n + 1)?.time ?: next
                if (end != null) track.lastDuration = (end - ready[n].time).toInt()
                track.lastDuration
            }
            Triple(track, ready, durations)
        }.filter { it.second.isNotEmpty() }
        if (parts.isEmpty()) return

        val moofSize = 8 + 16 + parts.sumOf { 8 + 16 + 20 + 20 + 12 * it.second.size }
        var offset = moofSize + 8
        val moof = Mp4.box("moof") {
            write(Mp4.box("mfhd") {
                writeInt(0)
                writeInt(++sequence)
            })
            for ((track, samples, durations) in parts) write(Mp4.box("traf") {
                write(Mp4.box("tfhd") {
                    writeInt(0x020000) // offsets count from this moof
                    writeInt(track.id)
                })
                write(Mp4.box("tfdt") {
                    writeInt(0x01000000)
                    writeLong(samples.first().time)
                })
                write(Mp4.box("trun") {
                    writeInt(0x000701) // has an offset, and per sample a duration, size and flags
                    writeInt(samples.size)
                    writeInt(offset)
                    samples.forEachIndexed { n, sample ->
                        writeInt(durations[n])
                        writeInt(sample.data.remaining())
                        writeInt(if (sample.key) Mp4.KEY else Mp4.NOT_KEY)
                    }
                })
                offset += samples.sumOf { it.data.remaining() }
            })
        }
        check(moof.size == moofSize)
        val samples = parts.flatMap { it.second }
        val end = position + offset
        // One copy costs less than a system call per sample
        val data = ByteBuffer.allocateDirect(offset)
        data.put(moof).putInt(offset - moofSize).put("mdat".toByteArray())
        samples.forEach { data.put(it.data.duplicate()) }
        data.flip()
        Mp4.write(output, position, data)
        position = end
        parts.forEach { (track, written, _) -> track.waiting.subList(0, written.size).clear() }
        onWritten()
    }

    /** Writes what's waiting and makes the file an ordinary MP4. */
    fun finish() {
        try {
            flush(null)
        } finally {
            Mp4.finish(input, output, header)
        }
    }

    private companion object {
        const val SPARE = 2048
        const val FIRST_MS = 300
        const val LONGEST_MS = 3000
    }
}
