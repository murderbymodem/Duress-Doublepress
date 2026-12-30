package app.grapheneos.camera.duress

import java.io.File
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Mp4Test {
    @get:Rule val folder = TemporaryFolder()

    private class Sample(val ptsUs: Long, val key: Boolean, val data: ByteArray)

    private val random = Random(1)
    /** 5 seconds with a key frame each second, at an uneven pace as cameras have, and sound that starts later. */
    private val video = List(150) {
        Sample(it * 33_333L + random.nextLong(3000), it % 30 == 0, random.nextBytes(500 + it))
    }.also { it.first() }.mapIndexed { i, s -> if (i == 0) Sample(0, true, s.data) else s }
    private val audio = List(230) { Sample(20_000 + it * 21_333L, true, random.nextBytes(90 + it % 7)) }

    private fun trak(id: Int, scale: Int) = Mp4.box("trak") {
        write(Mp4.box("tkhd") { write(ByteBuffer.allocate(84).putInt(12, id).array()) })
        write(Mp4.box("mdia") {
            write(Mp4.box("mdhd") { write(ByteBuffer.allocate(24).putInt(12, scale).array()) })
            write(Mp4.box("minf") { write(Mp4.box("stbl") { write(Mp4.box("stsd") { writeLong(0) }) }) })
        })
    }

    private fun header(note: String = "") = Mp4.box("moov") {
        write(Mp4.box("mvhd") { write(ByteBuffer.allocate(100).putInt(12, 10_000).array()) })
        write(Mp4.box("meta") { writeBytes(note) })
        write(trak(1, 90_000))
        write(trak(2, 48_000))
        write(Mp4.box("mvex") {})
    }

    private class Recording(val file: File, val writer: FragmentWriter, val channel: java.nio.channels.FileChannel)

    private fun record(onKey: (Long, Long) -> Unit = { _, _ -> }): Recording {
        val file = folder.newFile()
        val channel = RandomAccessFile(file, "rw").channel
        val writer = FragmentWriter(channel, channel, header())
        (video.map { 0 to it } + audio.map { 1 to it }).sortedBy { it.second.ptsUs }.forEach { (track, sample) ->
            if (writer.write(track, ByteBuffer.wrap(sample.data), sample.ptsUs, sample.key)) {
                onKey(sample.ptsUs, writer.position)
            }
        }
        return Recording(file, writer, channel)
    }

    /** Reads an ordinary MP4 the way a player does. */
    private fun read(bytes: ByteArray): List<List<Sample>> {
        val all = ByteBuffer.wrap(bytes)
        val top = ArrayList<Triple<String, Int, Int>>()
        var at = 0
        while (at < bytes.size) {
            val size = if (all.getInt(at) == 1) all.getLong(at + 8).toInt() else all.getInt(at)
            top.add(Triple(String(bytes, at + 4, 4), at, size))
            at += size
        }
        assertEquals("boxes must fill the file exactly", bytes.size, at)
        assertEquals("$top", setOf("ftyp", "mdat", "moov"), top.map { it.first }.toSet())
        assertEquals(3, top.size)
        val moov = Mp4.moovIn(bytes.copyOfRange(top[2].second, bytes.size).takeIf { top[2].first == "moov" } ?: bytes.copyOf(top[2].second))
        val data = ByteBuffer.wrap(moov)
        val root = Mp4.root(data)
        val movie = data.getInt(Mp4.find(data, root, "mvhd")!!.body + 16)
        assertTrue("$movie", movie in 1..60_000)
        return Mp4.children(data, root.body, root.end).filter { it.type == "trak" }.map { trak ->
            val scale = data.getInt(Mp4.find(data, trak, "mdia", "mdhd")!!.body + 12).toLong()
            fun table(name: String) = Mp4.find(data, trak, "mdia", "minf", "stbl", name)
            fun entries(name: String, width: Int) = table(name)!!.let { box ->
                List(data.getInt(box.body + 4)) { i -> List(width) { data.getInt(box.body + 8 + (i * width + it) * 4) } }
            }
            val durations = entries("stts", 2).flatMap { (count, value) -> List(count) { value } }
            val sizes = table("stsz")!!.let { box -> List(data.getInt(box.body + 8)) { data.getInt(box.body + 12 + it * 4) } }
            assertEquals(sizes.size, durations.size)
            val keys = if (table("stss") == null) null else entries("stss", 1).map { it[0] - 1 }.toSet()
            val chunks = entries("co64", 2).map { (it[0].toLong() shl 32) or (it[1].toLong() and 0xffffffffL) }
            val perChunk = entries("stsc", 3)
            val delay = Mp4.find(data, trak, "edts", "elst")?.let { data.getInt(it.body + 8) * scale / 10_000 } ?: 0
            var n = 0
            var time = delay
            chunks.flatMapIndexed { c, offset ->
                var position = offset.toInt()
                List(perChunk.last { it[0] <= c + 1 }[1]) {
                    Sample(time * 1_000_000 / scale, keys == null || n in keys, bytes.copyOfRange(position, position + sizes[n])).also {
                        position += sizes[n]
                        time += durations[n++]
                    }
                }
            }
        }
    }

    private fun assertSame(expected: List<Sample>, actual: List<Sample>, startUs: Long = 0) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (a, b) ->
            assertArrayEquals(a.data, b.data)
            assertEquals(a.key, b.key)
            assertEquals((a.ptsUs - startUs).toDouble(), b.ptsUs.toDouble(), 150.0)
        }
    }

    @Test
    fun finishedFileHasEverySampleInItsPlace() {
        val recording = record()
        recording.writer.finish()
        val (pictures, sound) = read(recording.file.readBytes())
        assertSame(video, pictures)
        assertSame(audio, sound)
    }

    @Test
    fun cutOffFileKeepsWhatWasWrittenAndCanBeFinished() {
        val recording = record()
        val whole = recording.writer.position
        // Died while writing the next fragment
        recording.channel.write(ByteBuffer.wrap(Mp4.box("moof") { write(ByteArray(50)) }.copyOf(30)), whole)
        assertEquals(whole, Mp4.finish(recording.channel, recording.channel))
        val finished = recording.file.readBytes()
        val (pictures, sound) = read(finished)
        assertSame(video.take(120), pictures)
        assertSame(audio.take(sound.size), sound)
        assertTrue(sound.last().ptsUs > 3_800_000)

        assertEquals("doing it again changes nothing", whole, Mp4.finish(recording.channel, recording.channel))
        assertArrayEquals(finished, recording.file.readBytes())
    }

    @Test
    fun finishingCanItselfBeCutOff() {
        val recording = record()
        val whole = recording.writer.position
        recording.channel.write(ByteBuffer.wrap(Mp4.box("free") { write(ByteArray(500)) }), whole)
        Mp4.finish(recording.channel, recording.channel)
        assertSame(video.take(120), read(recording.file.readBytes())[0])
    }

    @Test
    fun piecesAreVideosOfTheirOwn() {
        val cuts = ArrayList<Pair<Long, Long>>()
        val recording = record { us, position -> cuts.add(us to position) }
        val before = cuts.zipWithNext().map { (a, b) -> Mp4.pieceHeader(recording.channel, a.second, b.second, header("p")) }
        recording.writer.finish()
        val bytes = recording.file.readBytes()
        assertEquals(listOf(30, 60, 90, 120).map { video[it].ptsUs }, cuts.map { it.first })
        cuts.zipWithNext().forEachIndexed { i, (a, b) ->
            val head = Mp4.pieceHeader(recording.channel, a.second, b.second, header("p"))
            assertArrayEquals("an upload must be able to resume after the recording has ended", before[i], head)
            val (pictures, sound) = read(head + bytes.copyOfRange(a.second.toInt(), b.second.toInt()))
            val expected = video.filter { it.ptsUs in a.first until b.first }
            val first = audio.indexOfFirst { it.data.contentEquals(sound[0].data) }
            val start = minOf(expected[0].ptsUs, audio[first].ptsUs)
            assertSame(expected, pictures, start)
            assertSame(audio.subList(first, first + sound.size), sound, start)
        }
        assertThrows(FileNotFoundException::class.java) {
            Mp4.pieceHeader(recording.channel, cuts[0].second, cuts[1].second - 1, header())
        }
    }

    @Test
    fun metadataFoundLaterEndsUpInTheFile() {
        val recording = record()
        recording.writer.replaceHeader(header("somewhere"))
        assertTrue("before it's finished", "somewhere" in String(recording.file.readBytes().copyOf(4000), Charsets.ISO_8859_1))
        val position = recording.writer.position
        recording.writer.finish()
        assertTrue(position > 0)
        assertTrue("somewhere" in String(Mp4.moovIn(recording.file.readBytes().let { all ->
            // The mdat before it has a 64-bit size
            val start = Mp4.FTYP.size
            all.copyOfRange(start + ByteBuffer.wrap(all).getLong(start + 8).toInt(), all.size)
        }), Charsets.ISO_8859_1))
        assertSame(video, read(recording.file.readBytes())[0])
    }
}
