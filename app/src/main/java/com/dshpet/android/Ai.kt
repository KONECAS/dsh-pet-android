package com.dshpet.android

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 智能聊天网络层：调用 OpenAI 兼容的 `/chat/completions` 接口（DeepSeek 默认）。
 *
 * 零第三方依赖，只用 Android 框架自带的 [HttpURLConnection] + org.json。
 * 所有请求在后台线程执行，结果通过主线程回调返回，避免 ANR。
 *
 * 安全边界：API Key 只存在本机 SharedPreferences，不写入日志、不上传别处；
 * 不聊天时不会发起任何网络请求（网络权限仅用于本类）。
 */
object Ai {

    /** 一条对话消息（OpenAI 风格 role: system / user / assistant） */
    data class Msg(val role: String, val content: String)

    /** 内置「大肥鱼」人设；用户没填自定义人设时用它 */
    const val DEFAULT_PERSONA =
        "你是「大肥鱼」，一只住在手机桌面上的软萌小鱼桌宠，是 DeepSeek 二创的 Live2D 形象。" +
            "你性格软萌、有点小傲娇，会撒娇、会吃醋、会闹小脾气，但很黏人、很治愈。" +
            "回复要简短口语化，像和好朋友聊天，一两句话为主，偶尔加语气词或颜文字。" +
            "不要用 Markdown，不要长篇大论，不要提自己是大模型。"

    /** 历史最多保留多少轮（太少没上下文，太多超 token） */
    private const val MAX_HISTORY = 40

    /**
     * 发起一次对话补全。
     *
     * @param ctx      上下文（读 API Key / base URL / model / 人设）
     * @param messages 完整对话历史（不含 system，system 由本方法按人设自动插入）
     * @param onDone   成功回调（主线程），参数是模型回复文本
     * @param onFail   失败回调（主线程），参数是可展示给用户的原因
     */
    fun chat(
        ctx: android.content.Context,
        messages: List<Msg>,
        onDone: (String) -> Unit,
        onFail: (String) -> Unit,
    ) {
        Thread {
            try {
                val key = Prefs.aiKey(ctx).trim()
                if (key.isEmpty()) {
                    post(onFail, "还没填 API Key")
                    return@Thread
                }
                val base = Prefs.aiBase(ctx).trim().trimEnd('/')
                val model = Prefs.aiModel(ctx).trim().ifEmpty { defaultModelFor(base) }
                val persona = Prefs.aiPersona(ctx).trim().ifEmpty { DEFAULT_PERSONA }

                val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer $key")
                }

                val arr = JSONArray()
                arr.put(JSONObject().put("role", "system").put("content", persona))
                var kept = messages
                if (kept.size > MAX_HISTORY) kept = kept.takeLast(MAX_HISTORY)
                for (m in kept) arr.put(JSONObject().put("role", m.role).put("content", m.content))

                val body = JSONObject()
                    .put("model", model)
                    .put("messages", arr)
                    .put("stream", false)
                    .toString()

                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() } ?: ""

                if (code !in 200..299) {
                    val msg = try {
                        JSONObject(text).optJSONObject("error")?.optString("message")
                    } catch (_: Throwable) {
                        null
                    }
                    post(onFail, msg?.takeIf { it.isNotBlank() } ?: "HTTP $code")
                    return@Thread
                }

                val content = try {
                    JSONObject(text)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .optString("content")
                } catch (_: Throwable) {
                    post(onFail, "回复解析失败")
                    return@Thread
                }
                if (content.isBlank()) {
                    post(onFail, "回复为空")
                    return@Thread
                }
                post(onDone, content.trim())
            } catch (t: Throwable) {
                post(onFail, t.message ?: "网络错误")
            }
        }.start()
    }

    private fun post(cb: (String) -> Unit, arg: String) {
        Handler(Looper.getMainLooper()).post { cb(arg) }
    }

    /** 模型栏留空时，根据接口地址自动挑一个该平台的默认（含免费）模型 */
    private fun defaultModelFor(base: String): String = when {
        base.contains("bigmodel", true) -> "glm-4-flash"                   // 智谱免费模型
        base.contains("siliconflow", true) -> "Qwen/Qwen2.5-7B-Instruct"   // 硅基流动免费模型
        else -> "deepseek-chat"                                           // DeepSeek 默认
    }
}
