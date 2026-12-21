package zeppbridge.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WeightsTest {
    @Test
    fun onlyNewWeighingsAreSent() {
        val t = 1_797_000_000L
        val health = listOf(
            WeightEntry(t, 82.7), // Zepp has it (2 minutes apart)
            WeightEntry(t + 86_400, 82.4, 24.0),
            WeightEntry(t + 86_400 + 60, 82.4), // same weighing written twice
            WeightEntry(t + 2 * 86_400, 0.0), // broken
        )
        val out = Weights.missing(health, listOf(t + 120))
        assertEquals(listOf(t + 86_400), out.map { it.timeSec })
    }

    @Test
    fun recordsCopyTheUsersScaleAndGoInTheRightShape() {
        val old = Json.parseToJsonElement(
            """{"items":[{"generatedTime":"100","deviceId":"OLD","deviceSource":102,"weightType":0,"summary":{"weight":"80","deviceType":1,"source":1}},
               {"generatedTime":"200","deviceId":"C80F10AABBCC","deviceSource":7,"weightType":0,"summary":{"weight":"82.7","deviceType":9,"source":3}},
               {"generatedTime":"300","deviceId":"X","weightType":1,"summary":{"weight":"1"}}]}""",
        ).jsonObject
        val src = Weights.sourceFrom(Weights.items(old), "MINE")
        assertEquals(WeightSource("C80F10AABBCC", 7, 9, 3), src)
        assertEquals("MINE", Weights.sourceFrom(emptyList(), "MINE").deviceId)

        val arr = Json.parseToJsonElement(Weights.body("555", listOf(WeightEntry(1_797_000_000, 82.44, 23.96)), src)).jsonArray
        val o = arr[0].jsonObject
        assertEquals(1, o["dataSource"]!!.jsonPrimitive.int)
        assertEquals("-1", o["memberId"]!!.jsonPrimitive.content)
        assertEquals("555", o["userId"]!!.jsonPrimitive.content)
        assertEquals(0, o["weightType"]!!.jsonPrimitive.int)
        val s = o["summary"]!!.jsonObject
        assertEquals(82.4, s["weight"]!!.jsonPrimitive.double)
        assertEquals(24.0, s["fatRate"]!!.jsonPrimitive.double)
        assertEquals(9, s["deviceType"]!!.jsonPrimitive.int)
    }

    @Test
    fun addWeightsPostsJson() {
        var seen: Triple<String, String, String?>? = null
        val fake = object : HttpTransport {
            override fun request(method: String, url: String, headers: Map<String, String>, body: String?, followRedirects: Boolean): HttpResponse {
                seen = Triple(method, url, body)
                assertEquals("application/json", headers["content-type"])
                return HttpResponse(200, emptyMap(), "{}")
            }
        }
        ZeppClient(fake).addWeights(ZeppSession("A", "555"), listOf(WeightEntry(1, 70.0)), WeightSource("D"))
        assertEquals("POST", seen!!.first)
        assertTrue(seen!!.second.endsWith("/users/555/members/-1/weightRecords"))
        assertTrue(seen!!.third!!.startsWith("[{"))
    }
}
