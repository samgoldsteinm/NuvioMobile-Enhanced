package com.nuvio.app.features.livetv

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveTvCategoriesTest {

    private val channels = listOf(
        channel("a", " Sports "), channel("b", "sports"), channel("c", "News"), channel("d", null),
        channel("e", "My TV", "My TV"), channel("f", "My TV", "My TV"), channel("g", "Single", "Single"),
    )

    @Test
    fun hiddenCategoriesLeaveTheList() {
        val hidden = setOf(liveTvCategoryKey("SPORTS"), liveTvCategoryKey(null))
        assertEquals(
            listOf("", "", "News", "", "My TV", "My TV", "Single"),
            channels.map { it.shownLiveTvCategories(hidden, "Other").joinToString() },
        )
        assertTrue(isLiveTvCategoryHidden("Sports", hidden, "Other"))
        assertTrue(isLiveTvCategoryHidden("Other", hidden, "Other"))
        assertFalse(isLiveTvCategoryHidden("News", hidden, "Other"))
    }

    @Test
    fun aMergedChannelIsListedUnderEveryShownCategory() {
        val merged = channels[0].copy(otherSources = listOf(channels[2]))
        assertEquals(listOf("Sports", "News"), merged.shownLiveTvCategories(emptySet(), "Other"))
        assertEquals(listOf("News"), merged.shownLiveTvCategories(setOf("sports"), "Other"))
        assertEquals(emptyList(), merged.shownLiveTvCategories(setOf("sports", "news"), "Other"))
    }

    @Test
    fun everyCategoryIsListedOnce() {
        val all = liveTvCategories(channels, "Other")
        assertEquals(listOf("My TV", "Single", "News", "Sports", "Other"), all.map { it.name })
        assertEquals(listOf(2, 1, 1, 2, 1), all.map { it.channelCount })
        assertEquals("", all.last().key)
    }

    @Test
    fun anAddonIsOneCategory() {
        assertEquals(listOf("My TV", "Single"), liveTvAddonCategories(channels))
        assertEquals(listOf("e", "f"), channels.filter { it.isInLiveTvCategory("my tv", "Other") }.map { it.id })
        assertTrue(channels[3].isInLiveTvCategory("Other", "Other"))
        assertFalse(channels[2].isInLiveTvCategory("My TV", "Other"))
    }

    private fun channel(id: String, group: String?, addon: String? = null) = LiveTvChannel(
        id = id, name = id, streamUrl = id, group = group,
        addon = addon?.let { LiveTvAddonVideo(manifestUrl = "http://$it", addonName = it, type = "tv", id = id) },
    )
}
