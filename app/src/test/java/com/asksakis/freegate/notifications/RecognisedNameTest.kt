package com.asksakis.freegate.notifications

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Recognised names reach the notification from the review and from later classification updates. */
class RecognisedNameTest {

    private val filter = AlertFilter(allowAlerts = true, allowDetections = true, cameraAllowlist = emptySet())

    private fun review(subLabels: List<String>): JSONObject {
        val after = JSONObject()
            .put("id", "1764720000.0-abc")
            .put("camera", "backyard")
            .put("severity", "alert")
            .put("start_time", 1764720000.0)
            .put(
                "data",
                JSONObject()
                    .put("objects", JSONArray(listOf("dog")))
                    .put("sub_labels", JSONArray(subLabels))
                    .put("zones", JSONArray())
                    .put("detections", JSONArray(listOf("1764720000.0-obj"))),
            )
        return JSONObject()
            .put("topic", "reviews")
            .put("payload", JSONObject().put("type", "new").put("after", after))
    }

    private fun update(payload: JSONObject): JSONObject =
        JSONObject().put("topic", "tracked_object_update").put("payload", payload.toString())

    @Test
    fun `review sub_labels become the alert name`() {
        assertEquals("Sandy", filter.evaluate("reviews", review(listOf("Sandy")))?.subLabel)
    }

    @Test
    fun `several names are joined once each`() {
        assertEquals("Sandy, Rex", filter.evaluate("reviews", review(listOf("Sandy", "Rex", "Sandy")))?.subLabel)
    }

    @Test
    fun `a review without names has no sub label`() {
        assertNull(filter.evaluate("reviews", review(emptyList()))?.subLabel)
    }

    @Test
    fun `a classification update names the object`() {
        val frame = update(
            JSONObject()
                .put("type", "classification")
                .put("id", "1764720000.0-obj")
                .put("camera", "backyard")
                .put("model", "pets")
                .put("sub_label", "Sandy")
                .put("score", 0.91),
        )
        assertEquals(
            TrackedObjectEnrichments.Update.Name("1764720000.0-obj", "Sandy"),
            TrackedObjectEnrichments.parseFrame(frame),
        )
    }

    @Test
    fun `an attribute classification is ignored`() {
        val frame = update(
            JSONObject()
                .put("type", "classification")
                .put("id", "1764720000.0-obj")
                .put("model", "collar")
                .put("attribute", "red_collar")
                .put("score", 0.88),
        )
        assertNull(TrackedObjectEnrichments.parseFrame(frame))
    }
}
