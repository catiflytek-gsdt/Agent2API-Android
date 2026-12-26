package com.agent2api.http

import com.agent2api.core.GatewayError

/** 图片入口的两种操作（自动挑模型时决定用哪条能力判定）。 */
internal enum class ImageModelOperation(val label: String) {
    Generate("图片生成"),
    Edit("图片编辑"),
}

/**
 * 缺省 `model` 时的图片模型自动挑选（对齐源 `api/images.rs::resolve_model`）。
 *
 * 源项目的做法：按 `GET /v1/models`（按 Key 名单过滤后）的顺序，找第一个
 * 「模型能力标记是图片 + 该操作有获准使用的通道」的模型。Android 的模型绑定没有
 * provider 清单里的图片能力元数据，因此用适配器能力代替：候选模型必须已启用绑定，
 * 且至少有一条候选 Provider 已启用、适配器声明支持该操作。
 *
 * @throws GatewayError 503（对齐源项目文案）当目录里没有任何可用候选。
 */
internal fun selectImageModel(
    deps: GatewayDeps,
    operation: ImageModelOperation,
    scopeModels: List<String>?,
): String {
    val catalog = deps.catalogProvider.current()
    for (id in catalog.openModelIds) {
        if (scopeModels != null && id !in scopeModels) continue
        val resolved = runCatching { catalog.resolve(id) }.getOrNull() ?: continue
        for (target in resolved.targets) {
            val adapter = deps.providers.byId(target.provider) ?: continue
            val config = deps.configs.get(target.provider)
            if (!config.enabled) continue
            val supported = when (operation) {
                ImageModelOperation.Generate -> adapter.supportsImageGeneration(config)
                ImageModelOperation.Edit -> adapter.supportsImageEditing(config)
            }
            if (supported) return id
        }
    }
    throw GatewayError(
        503,
        "没有可用的${operation.label}模型：请添加并启用支持该能力的账号，并更新提供商插件和模型目录",
    )
}
