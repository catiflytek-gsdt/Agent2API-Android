package com.agent2api.core

/**
 * 模型映射的校验与排序规则。
 *
 * 对应源项目 `modelRules.mappings` 的语义：一个**对外名**（`alias`）可以挂在任意提供商上，
 * 同一对外名允许多条候选（按 `priority` 升序做 provider 级 failover，见 [ModelCatalog.resolve]）。
 * 这里只放不依赖存储的纯规则，便于单测覆盖对话框的校验与列表排序。
 */
object ModelBindingRules {

    const val MAX_NAME = 128

    /**
     * 候选能否落盘；返回给用户的错误文案，`null` 表示可以保存。
     *
     * [existing] 是**除当前正在编辑那条以外**的全部映射（新增时传全部）。
     */
    fun conflict(existing: List<ModelBinding>, candidate: ModelBinding): String? {
        val name = candidate.model.trim()
        if (name.isBlank()) return "对外模型名不能为空"
        if (name.length > MAX_NAME) return "对外模型名最多 $MAX_NAME 个字符"
        if (candidate.provider.isBlank()) return "请选择提供商"
        val upstream = candidate.upstreamModel.trim().ifBlank { name }
        if (upstream.length > MAX_NAME) return "上游模型名最多 $MAX_NAME 个字符"
        val same = existing.firstOrNull {
            it.model == name && it.provider == candidate.provider && it.upstreamModel == upstream
        }
        return same?.let {
            "该提供商下已有同名映射（$name → ${it.upstreamModel}），可直接调它的优先级或先删除"
        }
    }

    /**
     * 对外名 → 有序候选（仅启用项，按 `priority` 升序；同优先级保持配置顺序）。
     *
     * 目录页按这个顺序展示，实际路由也按这个顺序尝试。
     */
    fun failoverOrder(bindings: List<ModelBinding>): Map<String, List<ModelBinding>> =
        bindings.withIndex()
            .filter { it.value.enabled }
            .sortedWith(compareBy({ it.value.priority }, { it.index }))
            .groupBy({ it.value.model }, { it.value })
}
