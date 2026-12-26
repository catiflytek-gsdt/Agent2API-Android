package com.agent2api.provider

/**
 * 决策模型双协议（源 `core/protocol/decisions.rs`）：
 * OpenAI Decisions（`POST /v1/decisions`）与 TypeSafe System One（`POST /v1/systemone`）。
 *
 * 放在 provider-api：Provider 适配器需要按客户端协议选择翻译方向，而 gateway-core 依赖本模块。
 */
enum class DecisionProtocol(val wire: String, val endpointPath: String) {
    DECISIONS("decisions", "/v1/decisions"),
    SYSTEM_ONE("systemone", "/v1/systemone");

    companion object {
        fun fromCustomProtocol(value: String?): DecisionProtocol? = when (value?.trim()?.lowercase()) {
            "decisions" -> DECISIONS
            "systemone" -> SYSTEM_ONE
            else -> null
        }
    }
}
