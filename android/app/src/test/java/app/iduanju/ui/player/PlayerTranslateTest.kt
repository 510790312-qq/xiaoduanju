package app.iduanju.ui.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTranslateTest {
    @Test fun similarityDedupesOcrJitter() {
        assertEquals(1f, textSimilarity("Hello, world!", "hello world"), 0.001f)
        assertTrue(textSimilarity("I will come back tomorrow", "I will come back tomorrov") > 0.85f)
        assertTrue(textSimilarity("Where are you going", "Dinner is ready now") < 0.5f)
        assertEquals(0f, textSimilarity("", "anything"), 0.001f)
    }

    @Test fun detectLangByScript() {
        assertEquals(TranslateLang.Ja, detectLang("こんにちは、元気ですか"))
        assertEquals(TranslateLang.Ko, detectLang("안녕하세요"))
        assertEquals(TranslateLang.En, detectLang("Hello there"))
    }

    @Test fun chineseLinesSkipTranslation() {
        assertTrue(isMostlyChinese("你好，世界"))
        assertFalse(isMostlyChinese("こんにちは世界"))
        assertFalse(isMostlyChinese("Hello 世界"))
        assertFalse(isMostlyChinese("12345"))
    }

    @Test fun stereo48kConvertsToMono16k() {
        // 100 ms of constant stereo PCM16 (left=3000, right=1000) -> 1600 mono samples of 2000.
        val input = ByteArray(19_200)
        for (i in 0 until 4_800) {
            input[i * 4] = (3000 and 0xFF).toByte(); input[i * 4 + 1] = (3000 shr 8).toByte()
            input[i * 4 + 2] = (1000 and 0xFF).toByte(); input[i * 4 + 3] = (1000 shr 8).toByte()
        }
        val out = convertStereo48kToMono16k(input, input.size)
        assertEquals(3_200, out.size)
        val sample = ((out[0].toInt() and 0xFF) or (out[1].toInt() shl 8)).toShort().toInt()
        assertEquals(2000, sample)
        assertTrue(pcm16Rms(out) > 0.05)
        assertEquals(0.0, pcm16Rms(ByteArray(3_200)), 0.0001)
    }

    @Test fun longLinesSplitAtSentences() {
        val long = (1..20).joinToString(" ") { "Sentence number $it is here." }
        val parts = splitForTranslate(long, 120)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= 120 })
        assertEquals(listOf("short"), splitForTranslate("short"))
    }

    @Test fun detectLatinLanguagesByDiacritics() {
        assertEquals(TranslateLang.Es, detectLang("¿Dónde está la estación?"))
        assertEquals(TranslateLang.De, detectLang("Die Straße ist lang"))
        assertEquals(TranslateLang.Fr, detectLang("Où est la gare ?"))
    }

    @Test fun senseVoiceCoversAutoEnglishJapaneseKorean() {
        assertEquals(AsrModels.senseVoice, AsrModels.of(TranslateLang.Auto))
        assertEquals(AsrModels.senseVoice, AsrModels.of(TranslateLang.En))
        assertEquals(AsrModels.senseVoice, AsrModels.of(TranslateLang.Ja))
        assertEquals(AsrModels.senseVoice, AsrModels.of(TranslateLang.Ko))
    }

    @Test fun whisperCoversSpanishFrenchGerman() {
        assertEquals(AsrModels.whisperBase, AsrModels.of(TranslateLang.Es))
        assertEquals(AsrModels.whisperBase, AsrModels.of(TranslateLang.Fr))
        assertEquals(AsrModels.whisperBase, AsrModels.of(TranslateLang.De))
        assertTrue(AsrModels.senseVoice.sizeMb in 230..250)
        assertTrue(AsrModels.whisperBase.sizeMb in 150..170)
    }

    @Test fun cleanAsrTextStripsSenseVoiceTags() {
        assertEquals("hello world", cleanAsrText("<|en|><|NEUTRAL|>hello   world"))
        assertEquals("", cleanAsrText("<|ja|>"))
    }

    @Test fun quietAudioIsBoostedSilenceIsNot() {
        fun constant(v: Int): ByteArray {
            val out = ByteArray(3_200)
            for (i in 0 until 1_600) { out[i*2] = (v and 0xFF).toByte(); out[i*2+1] = (v shr 8).toByte() }
            return out
        }
        val quiet = constant(300) // RMS ~0.009, well below target
        assertTrue(pcm16Rms(normalizePcm16(quiet)) > pcm16Rms(quiet) * 3)
        val silence = ByteArray(3_200)
        assertEquals(0.0, pcm16Rms(normalizePcm16(silence)), 0.0001)
        val loud = constant(12_000)
        assertEquals(pcm16Rms(loud), pcm16Rms(normalizePcm16(loud)), 0.0001)
    }

    @Test fun asrRuntimeSliceTableSane() {
        // 按需下载的运行时切片表：两 ABI、偏移递增、校验和格式正确。
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), AsrRuntime.libsByAbi.keys)
        for ((_, libs) in AsrRuntime.libsByAbi) {
            assertEquals(listOf("libonnxruntime.so", "libsherpa-onnx-jni.so"), libs.map { it.name })
            assertTrue(libs[0].dataOffset + libs[0].compSize <= libs[1].dataOffset)
            for (lib in libs) {
                assertTrue(lib.sha256.matches(Regex("[0-9a-f]{64}")))
                assertTrue(lib.compSize < lib.sizeBytes)
            }
        }
    }

    @Test fun inflateRawRoundTrip() {
        val data = ByteArray(100_000) { (it * 31 % 251).toByte() }
        val deflater = java.util.zip.Deflater(9, true)
        deflater.setInput(data); deflater.finish()
        val comp = ByteArray(data.size + 1024)
        val n = deflater.deflate(comp); deflater.end()
        val src = java.io.File.createTempFile("slice", ".deflate")
        val dest = java.io.File.createTempFile("lib", ".so")
        try {
            src.writeBytes(comp.copyOf(n))
            AsrRuntime.inflateRaw(src, dest)
            assertTrue(data.contentEquals(dest.readBytes()))
        } finally { src.delete(); dest.delete() }
    }
}
