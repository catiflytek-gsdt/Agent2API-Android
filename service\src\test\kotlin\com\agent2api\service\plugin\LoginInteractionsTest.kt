package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** `LoginInteractions` 的声明/提交校验（对齐桌面 plugin_host/wasm/login.rs 的行为）。 */
class LoginInteractionsTest {

    private val flow = "login-test"
    private val caps = setOf(
        "login.interaction.v1",
        "login.captcha.geetest.v1",
        "login.captcha.alicom4.v1",
        "login.captcha.aliyun.v1",
    )

    private fun cleanup() = LoginInteractions.remove(flow)

    private fun textOf(value: Any?, key: String): String =
        ((value as? JsonObject)?.get(key) as? JsonPrimitive)?.content.orEmpty()

    private fun result(interaction: JsonObject? = null, state: String? = null): JsonObject = buildJsonObject {
        interaction?.let { put("interaction", it) }
        state?.let { put("state", it) }
    }

    private fun geetestDecl(gt: String = "gt-value", challenge: String = "challenge-value"): JsonObject =
        buildJsonObject {
            put("id", "step-1")
            put("title", "登录")
            put("captcha", buildJsonObject {
                put("gt", gt)
                put("challenge", challenge)
                put("success", true)
                put("new_captcha", true)
            })
        }

    private fun geetestReply(challenge: String = "challenge-value"): JsonObject = buildJsonObject {
        put("geetest_challenge", "${challenge}001")
        put("geetest_validate", "v")
        put("geetest_seccode", "s")
    }

    @Test
    fun `声明合法的交互并按快照取回`() {
        try {
            LoginInteractions.remember(flow, result(geetestDecl()), caps)
            val snapshot = LoginInteractions.snapshot(flow)
            assertTrue(snapshot is JsonObject)
            assertEquals("step-1", textOf(snapshot, "id"))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `未声明交互能力时拒绝登记`() {
        try {
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.remember(flow, result(geetestDecl()), setOf("login.captcha.geetest.v1"))
            }
        } finally {
            cleanup()
        }
    }

    @Test
    fun `字段键形状与数量限制`() {
        try {
            val badKey = buildJsonObject {
                put("id", "step-1")
                put("fields", JsonArray(listOf(
                    buildJsonObject { put("key", "__proto__"); put("type", "text"); put("label", "字段") },
                )))
            }
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.remember(flow, result(badKey), caps)
            }
            val tooMany = buildJsonObject {
                put("id", "step-1")
                put("fields", JsonArray((1..17).map { index ->
                    buildJsonObject { put("key", "field$index"); put("type", "text"); put("label", "字段") }
                }))
            }
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.remember(flow, result(tooMany), caps)
            }
        } finally {
            cleanup()
        }
    }

    @Test
    fun `结束时清除旧步骤`() {
        try {
            LoginInteractions.remember(flow, result(geetestDecl()), caps)
            assertTrue(LoginInteractions.snapshot(flow) != null)
            LoginInteractions.remember(flow, result(state = "done"), caps)
            assertEquals(null, LoginInteractions.snapshot(flow))
        } finally {
            cleanup()
        }
    }

    @Test
    fun `提交时校验步骤归属与输入字段`() {
        try {
            val decl = buildJsonObject {
                put("id", "step-1")
                put("title", "登录")
                put("fields", JsonArray(listOf(
                    buildJsonObject { put("key", "phone"); put("type", "text"); put("label", "手机号") },
                    buildJsonObject {
                        put("key", "region"); put("type", "select"); put("label", "区域")
                        put("options", JsonArray(listOf(
                            buildJsonObject { put("value", "cn"); put("label", "中国") },
                        )))
                    },
                )))
            }
            LoginInteractions.remember(flow, result(decl), caps)
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-0"); put("inputs", buildJsonObject { put("phone", "1") })
                })
            }
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1")
                    put("inputs", buildJsonObject { put("phone", "13800000000"); put("extra", "x") })
                })
            }
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1")
                    put("inputs", buildJsonObject { put("region", "us") })
                })
            }
            LoginInteractions.check(flow, buildJsonObject {
                put("interaction", "step-1")
                put("inputs", buildJsonObject { put("phone", "13800000000"); put("region", "cn") })
            })
        } finally {
            cleanup()
        }
    }

    @Test
    fun `geetest 验证码结果必须与挑战对应`() {
        try {
            LoginInteractions.remember(flow, result(geetestDecl()), caps)
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1"); put("inputs", buildJsonObject { })
                    put("captcha", geetestReply("other-prefix"))
                })
            }
            LoginInteractions.check(flow, buildJsonObject {
                put("interaction", "step-1"); put("inputs", buildJsonObject { })
                put("captcha", geetestReply())
            })
        } finally {
            cleanup()
        }
    }

    @Test
    fun `alicom4 验证码结果必须恰四个键`() {
        try {
            LoginInteractions.remember(
                flow,
                result(buildJsonObject {
                    put("id", "step-1")
                    put("captcha", buildJsonObject {
                        put("engine", "alicom4")
                        put("captchaId", "bb7f810ecc9f6d21dcf72bcae120c8c5")
                    })
                }),
                caps,
            )
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1"); put("inputs", buildJsonObject { })
                    put("captcha", buildJsonObject {
                        put("lot_number", "1"); put("captcha_output", "x"); put("pass_token", "y")
                    })
                })
            }
            LoginInteractions.check(flow, buildJsonObject {
                put("interaction", "step-1"); put("inputs", buildJsonObject { })
                put("captcha", buildJsonObject {
                    put("lot_number", "1"); put("captcha_output", "x")
                    put("pass_token", "y"); put("gen_time", "t")
                })
            })
        } finally {
            cleanup()
        }
    }

    @Test
    fun `阿里云验证码结果必须是 engine 加 param`() {
        try {
            LoginInteractions.remember(
                flow,
                result(buildJsonObject {
                    put("id", "step-1")
                    put("captcha", buildJsonObject {
                        put("engine", "aliyun"); put("protocol", "v3")
                        put("prefix", "p"); put("sceneId", "s"); put("region", "cn")
                    })
                }),
                caps,
            )
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1"); put("inputs", buildJsonObject { })
                    put("captcha", buildJsonObject { put("engine", "aliyun"); put("param", " ") })
                })
            }
            LoginInteractions.check(flow, buildJsonObject {
                put("interaction", "step-1"); put("inputs", buildJsonObject { })
                put("captcha", buildJsonObject { put("engine", "aliyun"); put("param", "token") })
            })
        } finally {
            cleanup()
        }
    }

    @Test
    fun `无验证码步骤不接受验证码参数`() {
        try {
            LoginInteractions.remember(
                flow,
                result(buildJsonObject {
                    put("id", "step-1"); put("title", "登录")
                    put("fields", JsonArray(emptyList()))
                }),
                caps,
            )
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, buildJsonObject {
                    put("interaction", "step-1"); put("inputs", buildJsonObject { })
                    put("captcha", geetestReply())
                })
            }
        } finally {
            cleanup()
        }
    }

    @Test
    fun `提交被接受后步骤过期`() {
        try {
            LoginInteractions.remember(flow, result(geetestDecl()), caps)
            val submit = buildJsonObject {
                put("interaction", "step-1"); put("inputs", buildJsonObject { })
                put("captcha", geetestReply())
            }
            LoginInteractions.check(flow, submit)
            LoginInteractions.accepted(flow, submit)
            assertThrows(LoginInteractionException::class.java) {
                LoginInteractions.check(flow, submit)
            }
        } finally {
            cleanup()
        }
    }
}
