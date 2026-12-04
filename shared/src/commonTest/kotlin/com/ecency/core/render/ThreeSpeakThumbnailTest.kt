package com.ecency.core.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #3787: render-helper 2.6.0's 3Speak thumbnail helpers (vision-web#2232), pinned by fixtures from the published
 * package (tools/render/generate-three-speak-fixtures.mjs).
 */
class ThreeSpeakThumbnailTest {
    @Test
    fun theVideoIdMatchesRenderHelper() {
        for ((src, expected) in ThreeSpeakFixtures.videoIds) assertEquals(expected, ThreeSpeakThumbnail.videoId(src), src)
    }

    @Test
    fun theMetadataChoiceMatchesRenderHelper() {
        for ((imagesJson, src, expected) in ThreeSpeakFixtures.picks) {
            // json_metadata.image as the client reads it: a list (strings kept, anything else as null), else nothing
            val images = (Json.parseToJsonElement(imagesJson) as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            assertEquals(expected, ThreeSpeakThumbnail.pick(images, src), imagesJson)
        }
    }

    @Test
    fun theWatchApiAddressMatchesRenderHelper() {
        for ((id, expected) in ThreeSpeakFixtures.watchUrls) assertEquals(expected, ThreeSpeakThumbnail.watchApiUrl(id), id)
    }

    @Test
    fun theAnswerReadingMatchesRenderHelper() {
        for ((answerJson, expected) in ThreeSpeakFixtures.answers) {
            val answer = Json.parseToJsonElement(answerJson).takeIf { it !is JsonNull }
            assertEquals(expected, ThreeSpeakThumbnail.readThumbnail(answer), answerJson)
        }
    }
}
