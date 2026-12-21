package app.iduanju.novel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** U9：句子切分纯函数用例，与 iOS `NovelSpeaker.sentences(_:from:)` 同规则。
 * 只覆盖纯函数；依赖 Android 框架的部分（`TextToSpeech` 回调、声音列表、`MediaSession`、
 * 高亮跟随）不在 JVM 单测里硬编造，需真机验证，见 `ANDROID-BATCH2-U9-NOTES.md`。 */
class NovelSentenceSplitterTest {

    private fun sentencesOf(text: String, fromOffset: Int = 0): List<String> {
        val ranges = NovelSentenceSplitter.sentences(text, fromOffset)
        return ranges.map { text.substring(it.first, it.last + 1) }
    }

    @Test
    fun chinesePunctuationSplits() {
        assertEquals(
            listOf("你好世界。", "这是第二句！", "第三句？", "结束了"),
            sentencesOf("你好世界。这是第二句！第三句？结束了"),
        )
    }

    @Test
    fun semicolonSplits() {
        assertEquals(
            listOf("分句一；", "分句二。"),
            sentencesOf("分句一；分句二。"),
        )
    }

    @Test
    fun ellipsisStaysWithItsSentence() {
        // 省略号 "……" 是两个 …，连续句末标点都归属本句，不会切成空句。
        assertEquals(
            listOf("他沉默了……", "然后开口说。"),
            sentencesOf("他沉默了……然后开口说。"),
        )
    }

    @Test
    fun punctuationInsideQuotesStaysWithItsSentence() {
        // 引号内的句末标点 + 闭合引号都归属本句。
        assertEquals(
            listOf("他说：“你好。”", "然后走了。"),
            sentencesOf("他说：“你好。”然后走了。"),
        )
        assertEquals(
            listOf("她轻声说‘进来吧。’", "门开了。"),
            sentencesOf("她轻声说‘进来吧。’门开了。"),
        )
    }

    @Test
    fun newlineSplits() {
        // 换行符本身是句末标点，含在句内（与 iOS 一致；TTS 会忽略它）。
        assertEquals(
            listOf("第一行\n", "第二行\n"),
            sentencesOf("第一行\n第二行\n"),
        )
    }

    @Test
    fun emptyAndWhitespaceOnlyProduceNothing() {
        assertTrue(NovelSentenceSplitter.sentences("").isEmpty())
        assertTrue(NovelSentenceSplitter.sentences("   \n  ").isEmpty())
        // 只有标点没有空白也会成句：iOS 只丢弃“纯空白”段，标点段会保留。
        assertEquals(listOf("。。。"), sentencesOf("。。。"))
    }

    @Test
    fun tailWithoutTerminatorIsOneSentence() {
        assertEquals(
            listOf("没有标点的一句话"),
            sentencesOf("没有标点的一句话"),
        )
        assertEquals(
            listOf("第一句。", "没有标点的尾巴"),
            sentencesOf("第一句。没有标点的尾巴"),
        )
    }

    @Test
    fun fromOffsetResumesMidChapter() {
        val text = "第一句。第二句。第三句。"
        assertEquals(
            listOf("第二句。", "第三句。"),
            sentencesOf(text, fromOffset = 4),
        )
        // offset 越界时夹到文本末尾，不抛错、不返回空句。
        assertTrue(NovelSentenceSplitter.sentences(text, fromOffset = 999).isEmpty())
        assertTrue(NovelSentenceSplitter.sentences(text, fromOffset = -5).isNotEmpty())
    }

    @Test
    fun englishPunctuationSplits() {
        assertEquals(
            listOf("Hello!", " World?"),
            sentencesOf("Hello! World?"),
        )
    }

    @Test
    fun chunkSplitsLongSentenceAtMaxLength() {
        assertEquals(listOf("abcd", "ef"), NovelSentenceSplitter.chunk("abcdef", 4))
        assertEquals(listOf("abc"), NovelSentenceSplitter.chunk("abc", 4000))
        assertTrue(NovelSentenceSplitter.chunk("", 4).isEmpty())
    }

    @Test
    fun sleepFromKeyFallsBackToOff() {
        assertEquals(NovelTtsSleep.MIN_30, NovelTtsSleep.fromKey("MIN_30"))
        assertEquals(NovelTtsSleep.OFF, NovelTtsSleep.fromKey(null))
        assertEquals(NovelTtsSleep.OFF, NovelTtsSleep.fromKey("UNKNOWN"))
    }
}
