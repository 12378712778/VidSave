package com.vidsave.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.vidsave.app.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PrefsGraphqlTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("vidsave_prefs", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun defaultQueryId_isUsableBeforeAnySniff() {
        assertEquals(Prefs.DEFAULT_X_GRAPHQL_QUERY_ID, Prefs.xGraphqlQueryId(context))
    }

    @Test
    fun capture_updatesQueryIdFromRealXGraphqlRequest() {
        val url = "https://x.com/i/api/graphql/AbC-123_xyz/TweetResultByRestId" +
            "?variables=%7B%22tweetId%22%3A%221%22%7D&features=%7B%7D"
        assertTrue(Prefs.captureXGraphqlQueryId(context, url))
        assertEquals("AbC-123_xyz", Prefs.xGraphqlQueryId(context))
    }

    @Test
    fun capture_ignoresOtherGraphqlOperationsAndDomains() {
        assertFalse(
            Prefs.captureXGraphqlQueryId(
                context,
                "https://x.com/i/api/graphql/SomeId/HomeTimeline?variables=%7B%7D"
            )
        )
        assertFalse(
            Prefs.captureXGraphqlQueryId(
                context,
                "https://example.com/i/api/graphql/SomeId/TweetResultByRestId"
            )
        )
        assertEquals(Prefs.DEFAULT_X_GRAPHQL_QUERY_ID, Prefs.xGraphqlQueryId(context))
    }
}
