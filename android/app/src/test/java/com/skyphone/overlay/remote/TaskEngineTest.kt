package com.skyphone.overlay.remote

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskEngineTest {
    /** Plays back one reply for each `response.create`. A null reply is a lost connection. */
    private inner class FakeModel : ModelSession {
        private val inbox = ArrayDeque<JSONObject>().apply { add(JSONObject().put("type", "session.created")) }
        var closed = false
        var dead = false

        override fun send(event: JSONObject) {
            if (closed || dead) throw ModelLost("closed")
            log += event
            when (event.getString("type")) {
                "session.update" -> inbox += JSONObject().put("type", "session.updated")
                "response.create" -> replies.removeFirst()?.let { inbox += it }
            }
        }

        override suspend fun receive() = inbox.removeFirstOrNull() ?: throw ModelLost("gone")

        override fun close() {
            closed = true
        }

        override suspend fun diagnose() = " [numbers]"
    }

    private val log = ArrayList<JSONObject>()
    private val replies = ArrayDeque<List<JSONObject>?>()
    private val models = ArrayList<FakeModel>()
    private var video = 0
    private val performed = ArrayList<PhoneCall>()

    private fun reply(vararg calls: Pair<String, String>, tokens: Int = 500, blind: Boolean = false): List<JSONObject> =
        calls.mapIndexed { i, (name, arguments) ->
            JSONObject().put("type", "response.function_call_arguments.done")
                .put("call_id", "c$i").put("name", name).put("arguments", arguments)
        } + JSONObject().put("type", "response.done").put("response", JSONObject().put("status", "completed")
            .put("usage", JSONObject().put("input_tokens", tokens)
                .put("input_tokens_details", JSONObject().put("video_tokens", if (blind) 0 else ++video * 72))))

    private val tap = "tap" to """{"point":[1,2],"target":"设置"}"""
    private val done = "finish" to """{"success":true,"answer":"好了"}"""

    private fun engine(perform: suspend (PhoneCall) -> JSONObject = {
        performed += it
        JSONObject().put("ok", true).put("result", "已执行")
    }) = TaskEngine({ FakeModel().also { models += it } }, perform, pause = {})

    private fun outputs() = said().filter { it.startsWith("操作结果") }

    private fun said() = log.mapNotNull { it.optJSONObject("item") }.filter { it.getString("type") == "message" }
        .map { (it.getJSONArray("content") as JSONArray).getJSONObject(0).getString("text") }

    @Test
    fun finishesOnlyAfterAnotherLookAtTheScreen() = runBlocking {
        replies += listOf(reply(tap), reply(done), reply(done))
        assertEquals(TaskResult("succeeded", "好了", null), engine().run("打开设置", 10))
        assertEquals(1, performed.size)
        assertTrue(outputs()[1].contains("先核对"))
        assertTrue(models.single().closed)
        // It would freeze the video.
        assertFalse(log.toString().contains("function_call_output"))
        val session = log.first().getJSONObject("session")
        assertTrue(session.isNull("turn_detection"))
        assertEquals("[\"text\"]", session.getJSONArray("modalities").toString())
    }

    @Test
    fun waitingDoesNotStartTheCheckAgainButAnActionDoes() = runBlocking {
        replies += listOf(reply(done), reply("wait" to """{"seconds":1}"""), reply(done))
        assertEquals("succeeded", engine().run("x", 10).status)
        replies += listOf(reply(done), reply(tap), reply(done), reply(done))
        assertEquals("succeeded", engine().run("x", 10).status)
        assertTrue(replies.isEmpty())
    }

    @Test
    fun givingUpNeedsNoSecondLook() = runBlocking {
        replies += reply("finish" to """{"success":false,"answer":"需要密码"}""")
        assertEquals(TaskResult("failed", "需要密码", "not_possible"), engine().run("登录", 10))
    }

    @Test
    fun doesOneActionPerPictureAndExplainsBadCalls() = runBlocking {
        replies += listOf(reply(tap, tap), reply("tap" to "{}"), reply(done), reply(done))
        assertEquals("succeeded", engine().run("x", 10).status)
        assertEquals(1, performed.size)
        assertTrue(outputs()[0].contains("一次只能做一个操作"))
        assertTrue(outputs()[1].contains("point"))
    }

    @Test
    fun remindsAModelThatOnlyTalksAndStopsIfItKeepsTalking() = runBlocking {
        replies += List(4) { reply() }
        assertEquals("model_did_not_act", engine().run("x", 10).error)
        assertEquals(3, said().count { it.contains("请直接调用工具") })
    }

    @Test
    fun aLostConnectionIsReplacedWithARecordAndNoActionIsRepeated() = runBlocking {
        replies += listOf(reply(tap), null, reply(done), reply(done))
        assertEquals("succeeded", engine().run("打开设置", 10).status)
        assertEquals(1, performed.size)
        assertEquals(2, models.size)
        assertTrue(models.all { it.closed })
        val record = said().single { it.contains("记录如下") }
        assertTrue(record.contains("tap 设置 → 已执行"))
        assertTrue(record.contains("不要重复"))
    }

    @Test
    fun survivesLosingTheConnectionDuringAnAction() = runBlocking {
        replies += listOf(reply(tap), reply(done), reply(done))
        assertEquals("succeeded", engine {
            models.last().dead = true
            JSONObject().put("ok", true).put("result", "已执行")
        }.run("x", 10).status)
        assertEquals(2, models.size)
        assertEquals(1, said().count { it.contains("记录如下") })
    }

    @Test
    fun givesUpWhenTheModelStaysAway() = runBlocking {
        replies += listOf(null, null, null)
        assertTrue(engine().run("x", 10).error!!.startsWith("model_unavailable"))
        assertEquals(3, models.size)
    }

    @Test
    fun neverActsOnAnAnswerGivenWithoutVideo() = runBlocking {
        replies += List(3) { reply(tap, blind = true) }
        val error = engine().run("x", 10).error!!
        assertTrue(error.contains("no new video"))
        assertTrue(error.contains("[numbers]"))
        assertTrue(performed.isEmpty())
    }

    @Test
    fun startsAFreshSessionBeforeTheVideoGetsExpensive() = runBlocking {
        replies += listOf(reply(tap, tokens = TaskEngine.RENEW_TOKENS + 1), reply(done), reply(done))
        assertEquals("succeeded", engine().run("x", 10).status)
        assertEquals(2, models.size)
    }

    @Test
    fun stopsAtTheStepLimitAndWhenCancelled() = runBlocking {
        replies += List(3) { reply(tap) }
        assertEquals("too_many_steps", engine().run("x", 3).error)

        val started = CompletableDeferred<Unit>()
        replies += reply(tap)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            engine { started.complete(Unit); awaitCancellation() }.run("x", 3)
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(models.last().closed)
    }
}
