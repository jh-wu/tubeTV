package com.tubetv.app.ui

import com.tubetv.app.ui.common.thumbnailCandidates
import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailTest {
    @Test fun fallsBackToStandardPictures() {
        val given = "https://i.ytimg.com/vi/abcdefghijk/hq720.jpg?sqp=x"
        assertEquals(
            listOf(given, "https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg", "https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg", given),
            thumbnailCandidates("https://www.youtube.com/watch?v=abcdefghijk", given),
        )
        assertEquals(
            listOf("https://i.ytimg.com/vi/abcdefghijk/hqdefault.jpg", "https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg"),
            thumbnailCandidates("https://www.youtube.com/shorts/abcdefghijk", null),
        )
    }
}
