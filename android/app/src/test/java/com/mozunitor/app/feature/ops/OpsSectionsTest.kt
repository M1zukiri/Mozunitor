package com.mozunitor.app.feature.ops

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpsSectionsTest {

    private val json = Json

    @Test
    fun `解析 kv table notes text 四种 section`() {
        val sections = OpsSections.parse(SECTIONS, json)!!
        assertEquals(4, sections.size)

        val kv = sections[0] as OpsSection.Kv
        assertEquals("摘要", kv.title)
        assertEquals(listOf("动作", "结果"), kv.rows.map { it.label })
        assertEquals(listOf("stop", "成功"), kv.rows.map { it.value })

        val table = sections[1] as OpsSection.Table
        assertEquals(listOf("时间", "动作", "结果"), table.cols)
        assertEquals(listOf("18:00", "stop", "成功"), table.rows[0])
        assertEquals(listOf("17:59", "restart", "失败"), table.rows[1])

        val notes = sections[2] as OpsSection.Notes
        assertEquals(listOf("warn", "info"), notes.items.map { it.level })
        assertEquals(listOf("注意", "完成"), notes.items.map { it.text })

        val text = sections[3] as OpsSection.Text
        assertEquals("line1\nline2", text.text)
        assertTrue(text.mono)
    }

    @Test
    fun `未知 kind 跳过而不影响其他 section`() {
        val sections = OpsSections.parse(UNKNOWN_KIND, json)!!
        assertEquals(1, sections.size)
        assertTrue(sections.single() is OpsSection.Notes)
    }

    @Test
    fun `table 支持 rows 为数组`() {
        val sections = OpsSections.parse(TABLE_ARRAYS, json)!!
        val table = sections.single() as OpsSection.Table
        assertEquals(listOf("a", "b"), table.cols)
        assertEquals(listOf("1", "2"), table.rows.single())
    }

    @Test
    fun `历史为空时保留 notes 提示`() {
        val sections = OpsSections.parse(EMPTY_HISTORY, json)!!
        val notes = sections.single() as OpsSection.Notes
        assertEquals("", notes.title)
        assertEquals("info", notes.items.single().level)
        assertEquals("还没有记录到任何动作", notes.items.single().text)
    }

    @Test
    fun `没有 sections 字段时返回空列表`() {
        assertTrue(OpsSections.parse("""{"id":"demo1"}""", json)!!.isEmpty())
        assertTrue(OpsSections.parse("""{"id":"demo1","sections":[]}""", json)!!.isEmpty())
    }

    @Test
    fun `非法 JSON 返回 null`() {
        assertNull(OpsSections.parse("not-json", json))
        assertNull(OpsSections.parse("[1,2,3]", json))
    }

    @Test
    fun `解析停止结果与步骤`() {
        val result = OpsResultParser.parse(STOP_RESULT, json, "停止")
        assertEquals("停止", result?.title)
        assertEquals(true, result?.ok)
        assertEquals(1.5, result?.elapsedSeconds)
        assertEquals(12.0, result?.freedMb)
        assertEquals(true, result?.needsElevation)
        assertEquals(listOf("执行", ""), result?.steps?.map { it.label })
        assertEquals(listOf("已停止", "完成"), result?.steps?.map { it.message })
        assertEquals(1, result?.sections?.size)
        assertTrue(result?.sections?.single() is OpsSection.Notes)
    }

    @Test
    fun `started 为 true 时视为成功`() {
        val result = OpsResultParser.parse("""{"started":true,"steps":[]}""", json, "运行")
        assertEquals(true, result?.ok)
        assertTrue(result?.steps?.isEmpty() == true)
        assertTrue(result?.sections?.isEmpty() == true)
        assertFalse(result?.needsElevation == true)
    }

    @Test
    fun `ok 为 false 时保留失败状态`() {
        val result = OpsResultParser.parse("""{"ok":false,"steps":[]}""", json, "写入")
        assertEquals(false, result?.ok)
    }

    @Test
    fun `202 的字符串 steps 逐条显示`() {
        val result = OpsResultParser.parse(
            """{"started":true,"steps":["创建任务","等待执行"],"at":"2026-11-27T10:00:00"}""",
            json,
            "运行",
        )!!

        assertTrue(result.ok)
        assertEquals(listOf("创建任务", "等待执行"), result.steps.map { it.message })
        assertTrue(result.steps.all { it.label.isEmpty() })
    }

    @Test
    fun `结果非法 JSON 返回 null`() {
        assertNull(OpsResultParser.parse("not-json", json, "停止"))
    }

    private companion object {
        val SECTIONS = """
            {
              "id": "demo1",
              "sections": [
                {"kind": "kv", "title": "摘要", "rows": [
                  {"label": "动作", "value": "stop"},
                  {"label": "结果", "value": {"t": "成功", "hot": true}}
                ]},
                {"kind": "table", "title": "最近 2 次",
                 "cols": ["时间", "动作", "结果"],
                 "rows": [
                   {"cells": ["18:00", "stop", {"t": "成功", "hot": true}]},
                   {"cells": ["17:59", "restart", "失败"]}
                 ]},
                {"kind": "notes", "title": "提示", "items": [
                  {"level": "warn", "text": "注意"},
                  {"level": "info", "text": "完成"}
                ]},
                {"kind": "text", "title": "详情", "text": "line1\nline2", "mono": true}
              ]
            }
        """.trimIndent()

        val UNKNOWN_KIND = """
            {
              "sections": [
                {"kind": "bogus", "title": "未知"},
                {"kind": "notes", "items": [{"level": "info", "text": "ok"}]}
              ]
            }
        """.trimIndent()

        val TABLE_ARRAYS = """
            {"sections": [
              {"kind": "table", "cols": ["a", "b"], "rows": [["1", "2"]]}
            ]}
        """.trimIndent()

        val EMPTY_HISTORY = """
            {"id": "demo1", "sections": [
              {"kind": "notes", "title": "", "items": [
                {"level": "info", "text": "还没有记录到任何动作"}
              ]}
            ]}
        """.trimIndent()

        val STOP_RESULT = """
            {
              "id": "demo1",
              "name": "演示一",
              "action": "stop",
              "ok": true,
              "steps": [
                {"t": "执行", "msg": "已停止"},
                "完成"
              ],
              "elapsed_s": 1.5,
              "freed_mb": 12.0,
              "needs_elevation": true,
              "at": "2026-11-27T10:00:00",
              "sections": [
                {"kind": "notes", "items": [{"level": "info", "text": "ok"}]}
              ]
            }
        """.trimIndent()
    }
}
