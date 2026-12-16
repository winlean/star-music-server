package com.zxhhyj.taglib

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 句柄 API 的运行时验证：需要先构建 taglib_bridge_jni 并把所在目录放进 java.library.path。 */
class TagLibFileJvmTest {

    private val fixture: File? = File(System.getProperty("taglib.fixture", "")).takeIf { it.isFile }

    @Test
    fun readsTagsPropertiesLyricsAndCover() {
        val file = fixture ?: return
        TagLibFile.open(file.absolutePath).use { handle ->
            val tag = assertNotNull(handle.tag, "tag should be readable")
            assertEquals("句柄测试", tag.title)
            assertEquals("歌手A", tag.artist)

            val audio = assertNotNull(handle.audioProperties, "audio properties should be readable")
            assertEquals(1000, audio.lengthMs)
            assertEquals(44100, audio.sampleRateHz)
            assertEquals(16, audio.bitDepth)

            assertTrue(handle.property("LYRICS")!!.contains("第一句"))
            assertNotNull(handle.coverBytes())
            assertEquals("image/png", handle.coverMimeType())
        }
    }
}
