package com.mozunitor.app.feature.ops

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpsModelsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun service(
        stoppable: Boolean = true,
        restartKind: String = "exe",
        restartWhy: String = "",
        ops: List<OpsDefinition> = emptyList(),
    ) = OpsService(
        id = "demo1",
        name = "演示一",
        status = "up",
        restartKind = restartKind,
        restartWhy = restartWhy,
        stoppable = stoppable,
        stopWarn = null,
        ops = ops,
    )

    private fun op(id: String, kind: OpsKind, level: OpsLevel) = OpsDefinition(
        id = id,
        name = id,
        kind = kind,
        level = level,
    )

    @Test
    fun `解析服务声明与操作定义`() {
        val state = json.decodeFromString(OpsState.serializer(), STATE)
        val service = OpsMapper.service(state, "demo1")
        assertNotNull(service)
        service!!

        assertEquals("演示一", service.name)
        assertEquals("exe", service.restartKind)
        assertTrue(service.stoppable)
        assertEquals("会断开当前连接", service.stopWarn)

        assertEquals(
            listOf("web", "status", "set_note", "cleanup", "root", "model_restart"),
            service.ops.map { it.id },
        )
        assertEquals(OpsLevel.READ, service.ops.first { it.id == "status" }.level)
        assertEquals(OpsLevel.WRITE, service.ops.first { it.id == "set_note" }.level)
        assertEquals(OpsLevel.WRITE, service.ops.first { it.id == "cleanup" }.level)
        assertEquals(OpsLevel.ADMIN, service.ops.first { it.id == "root" }.level)
        assertEquals(OpsLevel.WRITE, service.ops.first { it.id == "model_restart" }.level)

        val setNote = service.ops.first { it.id == "set_note" }
        assertEquals(listOf("note", "count"), setNote.fields.map { it.name })
        assertEquals("备注", setNote.fields.first().label)
        val count = setNote.fields.first { it.name == "count" }
        assertEquals(1.0, count.min)
        assertEquals(10.0, count.max)
        assertEquals(2.0, count.step)

        val run = service.ops.first { it.id == "model_restart" }
        assertEquals("/api/model", run.endpoint)
        assertEquals("fixed", run.body?.get("q")?.jsonPrimitive?.content)
    }

    @Test
    fun `未知 kind 与缺少 id 的操作被跳过`() {
        val state = json.decodeFromString(OpsState.serializer(), STATE)
        val ids = OpsMapper.service(state, "demo1")!!.ops.map { it.id }
        assertFalse(ids.contains("bogus"))
        assertEquals(6, ids.size)
        assertNull(OpsKind.from("deploy"))
        assertNull(OpsKind.from(null))
        assertEquals(OpsKind.ACTION, OpsKind.from(" ACTION "))
    }

    @Test
    fun `只读会话看不到写操作且不显示链接类操作`() {
        val state = json.decodeFromString(OpsState.serializer(), STATE)
        val service = OpsMapper.service(state, "demo1")!!

        assertEquals(listOf("status"), OpsPolicy.visible(service, "read").map { it.id })
        assertEquals(
            listOf("status", "set_note", "cleanup", "model_restart"),
            OpsPolicy.visible(service, "write").map { it.id },
        )
        assertEquals(
            listOf("status", "set_note", "cleanup", "root", "model_restart"),
            OpsPolicy.visible(service, "admin").map { it.id },
        )
    }

    @Test
    fun `缺少 stoppable 时停止禁用并给出原因`() {
        val buttons = OpsPolicy.buttons(service(stoppable = false), "admin")
        assertFalse(buttons.canStop)
        assertTrue(buttons.canRestart)
        assertEquals("该服务未声明停止方式", buttons.stopReason)
        assertNull(buttons.restartReason)
    }

    @Test
    fun `restart_kind 为 none 或缺省时重启禁用`() {
        val none = OpsPolicy.buttons(
            service(restartKind = "none", restartWhy = "服务未配置重启"),
            "admin",
        )
        assertFalse(none.canRestart)
        assertEquals("服务未配置重启", none.restartReason)

        val blank = OpsPolicy.buttons(service(restartKind = ""), "admin")
        assertFalse(blank.canRestart)
        assertEquals("该服务未声明重启方式", blank.restartReason)
    }

    @Test
    fun `只读会话禁用停止重启`() {
        val buttons = OpsPolicy.buttons(service(), "read")
        assertTrue(buttons.readOnly)
        assertFalse(buttons.canStop)
        assertFalse(buttons.canRestart)
        assertEquals("当前会话是只读权限", buttons.stopReason)
    }

    @Test
    fun `表单默认值按类型回退`() {
        val definition = OpsDefinition(
            id = "advance",
            name = "高级操作",
            kind = OpsKind.ACTION,
            level = OpsLevel.WRITE,
            fields = listOf(
                OpsField("on", "启用", OpsFieldType.BOOL, default = "true"),
                OpsField("mode", "模式", OpsFieldType.CHOICE, choices = listOf("a", "b"), default = "b"),
                OpsField("other", "其他", OpsFieldType.CHOICE, choices = listOf("x", "y"), default = "z"),
                OpsField("n", "数量", OpsFieldType.INT, default = "3"),
                OpsField("text", "文本", OpsFieldType.TEXT),
            ),
        )

        assertEquals(
            mapOf("on" to "true", "mode" to "b", "other" to "", "n" to "3", "text" to ""),
            OpsFormDefaults.values(definition),
        )
    }

    @Test
    fun `空字段不拦截且有值才校验格式`() {
        val definition = OpsDefinition(
            id = "advance",
            name = "高级操作",
            kind = OpsKind.ACTION,
            level = OpsLevel.WRITE,
            fields = listOf(
                OpsField("on", "启用", OpsFieldType.BOOL),
                OpsField("note", "备注", OpsFieldType.STRING),
                OpsField(
                    "count", "数量", OpsFieldType.INT,
                    min = 1.0, max = 10.0, step = 2.0,
                ),
                OpsField("ratio", "比例", OpsFieldType.FLOAT, min = 0.0, max = 1.0),
                OpsField("mode", "模式", OpsFieldType.CHOICE, choices = listOf("a", "b")),
            ),
        )

        assertNull(OpsFormValidator.validate(definition, emptyMap()))
        assertNull(
            OpsFormValidator.validate(
                definition,
                mapOf("on" to "", "note" to " ", "count" to "", "ratio" to "", "mode" to ""),
            ),
        )

        assertEquals(
            OpsFieldIssue.NUMBER,
            OpsFormValidator.validate(definition, mapOf("count" to "abc"))?.issue,
        )
        assertEquals(
            OpsFieldIssue.RANGE,
            OpsFormValidator.validate(definition, mapOf("count" to "11"))?.issue,
        )
        assertEquals(
            OpsFieldIssue.STEP,
            OpsFormValidator.validate(definition, mapOf("count" to "4"))?.issue,
        )
        assertEquals(
            OpsFieldIssue.CHOICE,
            OpsFormValidator.validate(definition, mapOf("mode" to "z"))?.issue,
        )
        assertNull(
            OpsFormValidator.validate(
                definition,
                mapOf("count" to "3", "ratio" to "0.5", "mode" to "a", "note" to "x"),
            ),
        )
    }

    @Test
    fun `可选字段为空时不进入提交体`() {
        val definition = OpsDefinition(
            id = "set",
            name = "设置",
            kind = OpsKind.ACTION,
            level = OpsLevel.WRITE,
            fields = listOf(
                OpsField("note", "备注", OpsFieldType.STRING),
                OpsField("count", "数量", OpsFieldType.INT),
                OpsField("mode", "模式", OpsFieldType.CHOICE, choices = listOf("a", "b")),
            ),
        )
        val body = json.parseToJsonElement(
            OpPayload.formBody(
                definition,
                mapOf("note" to " ", "count" to "", "mode" to ""),
            ),
        ).jsonObject

        assertTrue(body.isEmpty())
    }

    @Test
    fun `表单只提交声明字段且数字转成数字`() {
        val definition = OpsDefinition(
            id = "set",
            name = "设置",
            kind = OpsKind.ACTION,
            level = OpsLevel.WRITE,
            fields = listOf(
                OpsField("note", "备注", OpsFieldType.STRING),
                OpsField("count", "数量", OpsFieldType.INT),
                OpsField("flag", "开关", OpsFieldType.BOOL),
                OpsField("blank", "空值", OpsFieldType.TEXT),
            ),
        )
        val body = json.parseToJsonElement(
            OpPayload.formBody(
                definition,
                mapOf(
                    "note" to "hello",
                    "count" to "5",
                    "flag" to "true",
                    "blank" to " ",
                    "ignored" to "x",
                ),
            ),
        ).jsonObject

        assertEquals("hello", body["note"]!!.jsonPrimitive.content)
        assertEquals(5, body["count"]!!.jsonPrimitive.int)
        assertTrue(body["flag"]!!.jsonPrimitive.boolean)
        assertFalse(body.containsKey("blank"))
        assertFalse(body.containsKey("ignored"))
    }

    @Test
    fun `run 操作的固定 body 覆盖同名表单值`() {
        val definition = OpsDefinition(
            id = "model_restart",
            name = "重启模型",
            kind = OpsKind.RUN,
            level = OpsLevel.WRITE,
            body = buildJsonObject {
                put("q", "fixed")
                put("n", 1)
            },
            fields = listOf(
                OpsField("q", "查询", OpsFieldType.STRING),
                OpsField("n", "数量", OpsFieldType.INT),
            ),
        )
        val body = json.parseToJsonElement(
            OpPayload.formBody(definition, mapOf("q" to "form", "n" to "7")),
        ).jsonObject

        assertEquals("fixed", body["q"]!!.jsonPrimitive.content)
        assertEquals(1, body["n"]!!.jsonPrimitive.int)
    }

    @Test
    fun `停止 body 与操作地址使用服务 id`() {
        val stop = json.parseToJsonElement(OpPayload.stopBody("demo1")).jsonObject
        assertEquals("demo1", stop["id"]!!.jsonPrimitive.content)
        assertEquals("/api/op?id=demo1&op=set_note", OpPayload.opPath("demo1", "set_note"))
        assertEquals("/api/history?id=demo1", OpPayload.historyPath("demo1"))
        assertTrue(OpPayload.opPath("a b", "c d").contains("id=a+b&op=c+d"))
    }

    private companion object {
        val STATE = """
            {
              "groups": [
                {
                  "id": "main",
                  "title": "主要服务",
                  "items": [
                    {
                      "id": "demo1",
                      "name": "演示一",
                      "status": "up",
                      "restart_kind": "exe",
                      "restart_why": null,
                      "stoppable": true,
                      "stop_warn": "会断开当前连接",
                      "ops": [
                        {"id": "web", "name": "打开首页", "kind": "link", "url": "https://127.0.0.1:18543/"},
                        {"id": "status", "name": "查看状态", "kind": "view"},
                        {"id": "set_note", "name": "写入备注", "kind": "action", "fields": [
                          {"name": "note", "label": "备注", "type": "string"},
                          {"name": "count", "label": "数量", "type": "int",
                           "min": 1, "max": 10, "step": 2},
                          {"name": "from_field", "from": "server", "type": "string"}
                        ]},
                        {"id": "cleanup", "name": "清理", "kind": "script", "level": "write"},
                        {"id": "root", "name": "管理员操作", "kind": "action", "level": "admin"},
                        {"id": "model_restart", "name": "重启模型", "kind": "run",
                         "endpoint": "/api/model", "body": {"q": "fixed"},
                         "fields": [{"name": "q", "type": "string"}]},
                        {"id": "bogus", "name": "未知", "kind": "bogus"},
                        {"name": "无 id", "kind": "action"}
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
    }
}
