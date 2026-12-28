package com.aidx.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** With Android's real JSON classes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class OnlineSubtitlesTest {
    @Test fun answersAreRead() {
        val json = """{"total_count":3,"data":[
            {"attributes":{"language":"en","download_count":12,"hearing_impaired":true,"moviehash_match":true,"release":"Film.2020.WEB","ai_translated":false,"machine_translated":false,"files":[{"file_id":77,"file_name":"a.srt"}]}},
            {"attributes":{"language":"fr","download_count":5,"release":"","machine_translated":true,"files":[{"file_id":78,"file_name":"b.srt"}]}},
            {"attributes":{"language":"de","files":[]}}, {"other":1}]}"""
        val l = OnlineSubtitles.parse(json)
        assertEquals(listOf(FoundSubtitle(77, "en", "Film.2020.WEB", 12, true, false, true), FoundSubtitle(78, "fr", "b.srt", 5, false, true, false)), l)
        assertTrue(OnlineSubtitles.parse("{}").isEmpty())
    }
}
