package com.agent2api.core

import com.agent2api.provider.DecisionProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * 决策模型双协议（源 `core/protocol/decisions.rs`）：
 * OpenAI Decisions（`POST /v1/decisions`）与 TypeSafe System One（`POST /v1/systemone`）。
 *
 * 两套协议的核心差异：
 *  - 证据字段：Decisions 用 `input`，System One 用 `state`；
 *  - 问题集合：Decisions 用带 `name` 的数组，System One 用以 `name` 为键的对象；
 *  - 是非题：`predicate` / `probability` ↔ `noul` / `noul`；
 *  - 选择题：`choices: [{value, description}]` ↔ `criteria: {value: description}`；
 *  - 打分题：`levels: [{label, description?}]` ↔ `criteria: [label]` 或 `{index: label}`。
 *
 * 本文件同时承载请求校验、请求翻译与响应翻译，行为逐条对齐源项目。
 */
/** 跨协议转换上下文：记住原始问题顺序、选项顺序与分档标签，回程翻译时原样还原。 */
data class DecisionQuestionMeta(
    val name: String,
    val choiceValues: List<String> = emptyList(),
    val scoreLabels: List<String> = emptyList(),
)

data class DecisionContext(
    val client: DecisionProtocol,
    val upstream: DecisionProtocol,
    val questions: List<DecisionQuestionMeta> = emptyList(),
) {
    fun metaFor(name: String): DecisionQuestionMeta? = questions.firstOrNull { it.name == name }

    companion object {
        fun passthrough(protocol: DecisionProtocol) = DecisionContext(protocol, protocol)
    }
}

/** 请求/响应校验失败（网关层映射为 400 或 502）。 */
class DecisionProtocolException(message: String) : IllegalArgumentException(message)

/** 一次跨协议请求翻译的结果：出站请求体 + 回程翻译上下文。 */
data class DecisionOutbound(val payload: JsonObject, val context: DecisionContext)

object DecisionProtocolCodec {
    const val MAX_MODEL_CHARS = 256

    // ───────────────────────── 请求校验 ─────────────────────────

    fun validate(protocol: DecisionProtocol, payload: JsonObject): JsonObject = when (protocol) {
        DecisionProtocol.DECISIONS -> validateDecisions(payload)
        DecisionProtocol.SYSTEM_ONE -> validateSystemOne(payload)
    }

    private fun validateDecisions(payload: JsonObject): JsonObject {
        val objectMap = LinkedHashMap(payload)
        normalizeModel(objectMap)
        validateEvidence(objectMap["input"], "input")

        val questions = objectMap["questions"] as? JsonArray
            ?: throw DecisionProtocolException("questions 必须是非空数组")
        if (questions.isEmpty()) throw DecisionProtocolException("questions 不能为空数组")

        val seen = HashSet<String>()
        questions.forEachIndexed { index, item ->
            val question = item as? JsonObject
                ?: throw DecisionProtocolException("questions[$index] 必须是 JSON 对象")
            val name = question.str("name")?.trim().orEmpty()
            if (name.isEmpty()) throw DecisionProtocolException("questions[$index] 缺少非空 name 字段")
            if (!seen.add(name)) throw DecisionProtocolException("questions 中存在重复的 name: $name")
            val kind = canonicalQuestionType(question.str("type").orEmpty())
                ?: throw DecisionProtocolException("问题 '$name' 的 type 不受支持（支持 predicate / choice / score）")
            readInstructions(question, name)
            when (kind) {
                "choice" -> {
                    val choices = extractChoicePairs(question["choices"] ?: question["criteria"])
                    if (choices.isEmpty()) throw DecisionProtocolException("选择题 '$name' 的 choices 不能为空")
                }

                "score" -> {
                    val levels = extractScoreLevels(question["levels"] ?: question["criteria"])
                    if (levels.size < 2) throw DecisionProtocolException("打分题 '$name' 的 levels 至少需要 2 个档位")
                }
            }
        }
        return JsonObject(objectMap)
    }

    private fun validateSystemOne(payload: JsonObject): JsonObject {
        val objectMap = LinkedHashMap(payload)
        normalizeModel(objectMap)
        validateEvidence(objectMap["state"], "state")

        val questions = objectMap["questions"] as? JsonObject
            ?: throw DecisionProtocolException("questions 必须是非空对象")
        if (questions.isEmpty()) throw DecisionProtocolException("questions 不能为空对象")

        questions.forEach { (rawName, item) ->
            if (rawName.trim().isEmpty()) throw DecisionProtocolException("questions 中存在空问题名")
            val question = item as? JsonObject
                ?: throw DecisionProtocolException("问题 '$rawName' 必须是 JSON 对象")
            val kind = canonicalQuestionType(question.str("type").orEmpty())
                ?: throw DecisionProtocolException("问题 '$rawName' 的 type 不受支持（支持 noul / choice / score / box）")
            readInstructions(question, rawName)
            when (kind) {
                "choice" -> {
                    val choices = extractChoicePairs(question["criteria"] ?: question["choices"])
                    if (choices.isEmpty()) throw DecisionProtocolException("选择题 '$rawName' 的 criteria 不能为空")
                }

                "score" -> {
                    val levels = extractScoreLevels(question["criteria"] ?: question["levels"])
                    if (levels.size < 2) throw DecisionProtocolException("打分题 '$rawName' 的 criteria 至少需要 2 个档位")
                }
            }
        }
        return JsonObject(objectMap)
    }

    private fun normalizeModel(objectMap: MutableMap<String, JsonElement>) {
        val raw = (objectMap["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
        val model = raw.trim()
        if (model.isEmpty()) throw DecisionProtocolException("model 必须是非空字符串")
        if (model.length > MAX_MODEL_CHARS) throw DecisionProtocolException("model 最多 $MAX_MODEL_CHARS 个字符")
        objectMap["model"] = JsonPrimitive(model)
    }

    private fun validateEvidence(value: JsonElement?, field: String) {
        when (value) {
            is JsonPrimitive -> {
                if (value is JsonNull) throw DecisionProtocolException("$field 必须是非空文本、数组或对象")
                if (value.isString && value.content.trim().isEmpty()) {
                    throw DecisionProtocolException("$field 不能为空字符串")
                }
            }

            is JsonArray -> if (value.isEmpty()) throw DecisionProtocolException("$field 数组不能为空")
            is JsonObject -> if (value.isEmpty()) throw DecisionProtocolException("$field 对象不能为空")
            else -> throw DecisionProtocolException("$field 必须是非空文本、数组或对象")
        }
    }

    private fun readInstructions(question: JsonObject, name: String): String {
        val text = (question.str("instructions") ?: question.str("description"))?.trim().orEmpty()
        if (text.isEmpty()) throw DecisionProtocolException("问题 '$name' 缺少非空 instructions 字段")
        return text
    }

    private fun canonicalQuestionType(raw: String): String? = when (raw.trim().lowercase()) {
        "predicate", "noul" -> "predicate"
        "choice" -> "choice"
        "score" -> "score"
        "box" -> "box"
        else -> null
    }

    private fun extractChoicePairs(value: JsonElement?): List<Pair<String, String>> {
        if (value == null) throw DecisionProtocolException("选择题缺少选项定义（choices / criteria）")
        return when (value) {
            is JsonObject -> {
                if (value.isEmpty()) throw DecisionProtocolException("选择题选项不能为空")
                value.map { (key, description) ->
                    val trimmed = key.trim()
                    if (trimmed.isEmpty()) throw DecisionProtocolException("选择题选项值不能为空")
                    val text = (description as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                        ?.takeIf { it.isNotEmpty() } ?: trimmed
                    trimmed to text
                }
            }

            is JsonArray -> {
                if (value.isEmpty()) throw DecisionProtocolException("选择题选项数组不能为空")
                value.map { item ->
                    when (item) {
                        is JsonPrimitive -> {
                            if (!item.isString) throw DecisionProtocolException("选择题选项元素必须是字符串或对象")
                            val trimmed = item.content.trim()
                            if (trimmed.isEmpty()) throw DecisionProtocolException("选择题选项值不能为空")
                            trimmed to trimmed
                        }

                        is JsonObject -> {
                            val key = (item.str("value") ?: item.str("label") ?: item.str("name"))
                                ?.trim().orEmpty()
                            if (key.isEmpty()) throw DecisionProtocolException("选择题选项对象缺少非空 value 字段")
                            val text = item.str("description")?.trim()?.takeIf { it.isNotEmpty() } ?: key
                            key to text
                        }

                        else -> throw DecisionProtocolException("选择题选项元素必须是字符串或对象")
                    }
                }
            }

            else -> throw DecisionProtocolException("选择题选项必须是对象或数组")
        }
    }

    private fun extractScoreLevels(value: JsonElement?): List<Pair<String, String?>> {
        if (value == null) throw DecisionProtocolException("打分题缺少分档定义（levels / criteria）")
        return when (value) {
            is JsonPrimitive -> {
                if (value.isString) throw DecisionProtocolException("打分题分档必须是数组、对象或档位整数")
                val count = value.content.toIntOrNull()
                    ?: throw DecisionProtocolException("打分题档位数量必须是 2~20 的整数")
                if (count !in 2..20) throw DecisionProtocolException("打分题档位数量必须是 2~20 的整数")
                (0 until count).map { it.toString() to null }
            }

            is JsonArray -> {
                if (value.size < 2) throw DecisionProtocolException("打分题分档数组至少需要 2 个元素")
                value.map { item ->
                    when (item) {
                        is JsonPrimitive -> {
                            if (!item.isString) throw DecisionProtocolException("打分题分档元素必须是字符串或对象")
                            val label = item.content.trim()
                            if (label.isEmpty()) throw DecisionProtocolException("打分题分档标签不能为空")
                            label to null
                        }

                        is JsonObject -> {
                            val label = (item.str("label") ?: item.str("name") ?: item.str("value"))
                                ?.trim().orEmpty()
                            if (label.isEmpty()) throw DecisionProtocolException("打分题分档对象缺少非空 label 字段")
                            label to item.str("description")?.trim()?.takeIf { it.isNotEmpty() }
                        }

                        else -> throw DecisionProtocolException("打分题分档元素必须是字符串或对象")
                    }
                }
            }

            is JsonObject -> {
                if (value.size < 2) throw DecisionProtocolException("打分题分档映射至少需要 2 个档位")
                value.entries
                    .mapIndexed { fallbackIndex, (key, labelValue) ->
                        val order = key.trim().toIntOrNull() ?: fallbackIndex
                        val label = (labelValue as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: key
                        order to label
                    }
                    .sortedBy { it.first }
                    .map { it.second to null }
            }

            else -> throw DecisionProtocolException("打分题分档必须是数组、对象或档位整数")
        }
    }

    // ───────────────────────── 请求翻译 ─────────────────────────

    fun translateRequest(
        body: JsonObject,
        client: DecisionProtocol,
        upstream: DecisionProtocol,
        wireModel: String,
    ): DecisionOutbound {
        if (client == upstream) {
            val outbound = LinkedHashMap<String, JsonElement>()
            body.forEach { (key, value) -> if (!key.startsWith("_wb_")) outbound[key] = value }
            if (wireModel.isNotEmpty()) outbound["model"] = JsonPrimitive(wireModel)
            return DecisionOutbound(JsonObject(outbound), DecisionContext.passthrough(client))
        }
        return when (client) {
            DecisionProtocol.DECISIONS -> decisionsToSystemOne(body, wireModel)
            DecisionProtocol.SYSTEM_ONE -> systemOneToDecisions(body, wireModel)
        }
    }

    private fun decisionsToSystemOne(body: JsonObject, wireModel: String): DecisionOutbound {
        val model = if (wireModel.isNotEmpty()) wireModel else body.str("model")?.trim().orEmpty()
        val state = body["input"] ?: throw DecisionProtocolException("Decisions 请求缺少 input 字段")
        val questionsArray = body["questions"] as? JsonArray
            ?: throw DecisionProtocolException("Decisions 请求缺少 questions 数组")

        val questionsMap = LinkedHashMap<String, JsonElement>()
        val metas = ArrayList<DecisionQuestionMeta>(questionsArray.size)
        questionsArray.forEach { item ->
            val question = item as? JsonObject ?: throw DecisionProtocolException("questions 元素必须是对象")
            val name = question.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw DecisionProtocolException("问题缺少 name 字段")
            val rawType = question.str("type").orEmpty()
            val kind = canonicalQuestionType(rawType)
                ?: throw DecisionProtocolException("问题 '$name' 的 type '$rawType' 不受支持")
            val instructions = readInstructions(question, name)
            when (kind) {
                "predicate" -> {
                    val entry = buildJsonObject {
                        put("type", "noul")
                        put("instructions", instructions)
                        question["criteria"]?.takeIf { it !is JsonNull }?.let { put("criteria", it) }
                    }
                    questionsMap[name] = entry
                    metas += DecisionQuestionMeta(name)
                }

                "choice" -> {
                    val pairs = extractChoicePairs(question["choices"] ?: question["criteria"])
                    val criteria = LinkedHashMap<String, JsonElement>()
                    val values = ArrayList<String>(pairs.size)
                    pairs.forEach { (value, description) ->
                        values += value
                        criteria[value] = JsonPrimitive(description)
                    }
                    questionsMap[name] = buildJsonObject {
                        put("type", "choice")
                        put("instructions", instructions)
                        put("criteria", JsonObject(criteria))
                    }
                    metas += DecisionQuestionMeta(name, choiceValues = values)
                }

                "score" -> {
                    val levels = extractScoreLevels(question["levels"] ?: question["criteria"])
                    val labels = ArrayList<String>(levels.size)
                    val criteria = buildJsonArray {
                        levels.forEach { (label, description) ->
                            labels += label
                            val text = if (description != null && !description.equals(label, ignoreCase = true)) {
                                "$label: $description"
                            } else {
                                label
                            }
                            add(JsonPrimitive(text))
                        }
                    }
                    questionsMap[name] = buildJsonObject {
                        put("type", "score")
                        put("instructions", instructions)
                        put("criteria", criteria)
                    }
                    metas += DecisionQuestionMeta(name, scoreLabels = labels)
                }

                else -> {
                    questionsMap[name] = buildJsonObject {
                        put("type", "box")
                        put("instructions", instructions)
                    }
                    metas += DecisionQuestionMeta(name)
                }
            }
        }

        val outbound = buildJsonObject {
            put("model", model)
            put("state", state)
            put("questions", JsonObject(questionsMap))
        }
        return DecisionOutbound(
            outbound,
            DecisionContext(DecisionProtocol.DECISIONS, DecisionProtocol.SYSTEM_ONE, metas),
        )
    }

    private fun systemOneToDecisions(body: JsonObject, wireModel: String): DecisionOutbound {
        val model = if (wireModel.isNotEmpty()) wireModel else body.str("model")?.trim().orEmpty()
        val state = body["state"] ?: throw DecisionProtocolException("System One 请求缺少 state 字段")
        val questionsObject = body["questions"] as? JsonObject
            ?: throw DecisionProtocolException("System One 请求缺少 questions 对象")

        val metas = ArrayList<DecisionQuestionMeta>(questionsObject.size)
        val questionsArray = buildJsonArray {
            questionsObject.forEach { (name, item) ->
                val question = item as? JsonObject
                    ?: throw DecisionProtocolException("问题 '$name' 必须是对象")
                val rawType = question.str("type").orEmpty()
                val kind = canonicalQuestionType(rawType)
                    ?: throw DecisionProtocolException("问题 '$name' 的 type '$rawType' 不受支持")
                val instructions = readInstructions(question, name)
                when (kind) {
                    "predicate" -> {
                        add(
                            buildJsonObject {
                                put("type", "predicate")
                                put("name", name)
                                put("instructions", appendNoulCriteriaHint(instructions, question["criteria"]))
                            },
                        )
                        metas += DecisionQuestionMeta(name)
                    }

                    "choice" -> {
                        val pairs = extractChoicePairs(question["criteria"] ?: question["choices"])
                        val values = ArrayList<String>(pairs.size)
                        add(
                            buildJsonObject {
                                put("type", "choice")
                                put("name", name)
                                put("instructions", instructions)
                                put(
                                    "choices",
                                    buildJsonArray {
                                        pairs.forEach { (value, description) ->
                                            values += value
                                            add(
                                                buildJsonObject {
                                                    put("value", value)
                                                    put("description", description)
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                        metas += DecisionQuestionMeta(name, choiceValues = values)
                    }

                    "score" -> {
                        val levels = extractScoreLevels(question["criteria"] ?: question["levels"])
                        val labels = ArrayList<String>(levels.size)
                        add(
                            buildJsonObject {
                                put("type", "score")
                                put("name", name)
                                put("instructions", instructions)
                                put(
                                    "levels",
                                    buildJsonArray {
                                        levels.forEach { (label, description) ->
                                            labels += label
                                            add(
                                                buildJsonObject {
                                                    put("label", label)
                                                    if (description != null) put("description", description)
                                                },
                                            )
                                        }
                                    },
                                )
                            },
                        )
                        metas += DecisionQuestionMeta(name, scoreLabels = labels)
                    }

                    else -> throw DecisionProtocolException(
                        "OpenAI Decisions 协议暂不支持 box 题型转换，请改用 System One 协议上游模型",
                    )
                }
            }
        }

        val outbound = buildJsonObject {
            put("model", model)
            put("input", stateToDecisionsInput(state))
            put("questions", questionsArray)
        }
        return DecisionOutbound(
            outbound,
            DecisionContext(DecisionProtocol.SYSTEM_ONE, DecisionProtocol.DECISIONS, metas),
        )
    }

    private fun appendNoulCriteriaHint(instructions: String, criteria: JsonElement?): String {
        val map = criteria as? JsonObject ?: return instructions
        val parts = map.entries.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() }?.let { "$key: $it" }
        }
        return if (parts.isEmpty()) instructions else "$instructions\n(${parts.joinToString("; ")})"
    }

    private fun stateToDecisionsInput(state: JsonElement): JsonElement = when (state) {
        is JsonPrimitive -> state
        is JsonArray -> {
            val looksLikeMessages = state.isNotEmpty() && state.all { item ->
                item is JsonObject && (item.containsKey("role") || item.containsKey("type"))
            }
            if (looksLikeMessages) state else JsonPrimitive(state.toString())
        }

        is JsonObject -> JsonPrimitive(state.toString())
        else -> JsonPrimitive(state.toString())
    }

    // ───────────────────────── 响应翻译 ─────────────────────────

    fun translateResponse(body: JsonObject, context: DecisionContext, requestedModel: String): JsonObject {
        if (context.client == context.upstream) {
            when (context.upstream) {
                DecisionProtocol.DECISIONS -> {
                    if (body["answers"] !is JsonArray) {
                        throw DecisionProtocolException("上游 Decisions 响应缺少有效的 answers 数组")
                    }
                }

                DecisionProtocol.SYSTEM_ONE -> {
                    if (body["answers"] !is JsonObject) {
                        throw DecisionProtocolException("上游 System One 响应缺少有效的 answers 对象")
                    }
                }
            }
            if (requestedModel.isEmpty()) return body
            val out = LinkedHashMap(body)
            out["model"] = JsonPrimitive(requestedModel)
            return JsonObject(out)
        }
        return when (context.upstream) {
            DecisionProtocol.SYSTEM_ONE -> systemOneToDecisionsResponse(body, context, requestedModel)
            DecisionProtocol.DECISIONS -> decisionsToSystemOneResponse(body, context, requestedModel)
        }
    }

    private fun systemOneToDecisionsResponse(
        body: JsonObject,
        context: DecisionContext,
        requestedModel: String,
    ): JsonObject {
        val answersMap = body["answers"] as? JsonObject
            ?: throw DecisionProtocolException("上游 System One 响应缺少有效的 answers 对象")

        val orderedNames = LinkedHashSet<String>()
        context.questions.forEach { orderedNames += it.name }
        answersMap.keys.forEach { orderedNames += it }

        val answers = buildJsonArray {
            orderedNames.forEach { name ->
                val answer = answersMap[name] as? JsonObject ?: return@forEach
                val meta = context.metaFor(name)
                when (answer.str("type").orEmpty()) {
                    "noul", "predicate" -> {
                        add(
                            buildJsonObject {
                                put("type", "predicate")
                                put("name", name)
                                put("probability", answer["noul"] ?: answer["probability"] ?: JsonNull)
                            },
                        )
                    }

                    "choice" -> {
                        val probabilityMap = answer["probabilities"] as? JsonObject
                        val probabilities = buildJsonArray {
                            if (probabilityMap != null) {
                                val emitted = HashSet<String>()
                                meta?.choiceValues?.forEach { value ->
                                    probabilityMap[value]?.let {
                                        add(
                                            buildJsonObject {
                                                put("value", value)
                                                put("probability", it)
                                            },
                                        )
                                        emitted += value
                                    }
                                }
                                probabilityMap.forEach { (value, probability) ->
                                    if (value !in emitted) {
                                        add(
                                            buildJsonObject {
                                                put("value", value)
                                                put("probability", probability)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        val confidence = (answer["confidence"] as? JsonPrimitive)?.doubleOrNull
                            ?: probabilityMap?.maxProbability()
                        add(
                            buildJsonObject {
                                put("type", "choice")
                                put("name", name)
                                put("choice", answer["choice"] ?: JsonNull)
                                if (confidence != null) put("confidence", confidence)
                                put("probabilities", probabilities)
                            },
                        )
                    }

                    "score" -> {
                        val legend = answer["legend"] as? JsonObject
                        val probabilityMap = answer["probabilities"] as? JsonObject
                        val probabilities = buildJsonArray {
                            if (probabilityMap != null) {
                                probabilityMap.entries
                                    .map { (key, probability) ->
                                        val order = key.trim().toIntOrNull() ?: Int.MAX_VALUE
                                        Triple(order, key, probability)
                                    }
                                    .sortedBy { it.first }
                                    .forEach { (order, key, probability) ->
                                        val index = if (order == Int.MAX_VALUE) probabilityMap.size else order
                                        val label = meta?.scoreLabels?.getOrNull(index)
                                            ?: (legend?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
                                            ?: key
                                        add(
                                            buildJsonObject {
                                                put("value", index)
                                                put("label", label)
                                                put("probability", probability)
                                            },
                                        )
                                    }
                            }
                        }
                        val confidence = (answer["confidence"] as? JsonPrimitive)?.doubleOrNull
                            ?: probabilityMap?.maxProbability()
                        add(
                            buildJsonObject {
                                put("type", "score")
                                put("name", name)
                                put("score", answer["score"] ?: JsonNull)
                                if (confidence != null) put("confidence", confidence)
                                put("probabilities", probabilities)
                            },
                        )
                    }

                    else -> {
                        val entry = LinkedHashMap(answer)
                        entry["name"] = JsonPrimitive(name)
                        add(JsonObject(entry))
                    }
                }
            }
        }

        return buildJsonObject {
            val model = requestedModel.ifEmpty { body.str("model").orEmpty() }
            if (model.isNotEmpty()) put("model", model)
            put("answers", answers)
            body["usage"]?.let { usage -> normalizeUsageFor(usage, DecisionProtocol.DECISIONS)?.let { put("usage", it) } }
        }
    }

    private fun decisionsToSystemOneResponse(
        body: JsonObject,
        context: DecisionContext,
        requestedModel: String,
    ): JsonObject {
        val answersArray = body["answers"] as? JsonArray
            ?: throw DecisionProtocolException("上游 Decisions 响应缺少有效的 answers 数组")

        val answers = LinkedHashMap<String, JsonElement>()
        answersArray.forEachIndexed { index, item ->
            val answer = item as? JsonObject ?: return@forEachIndexed
            val name = answer.str("name")?.trim()?.takeIf { it.isNotEmpty() }
                ?: context.questions.getOrNull(index)?.name
                ?: "question_$index"
            val meta = context.metaFor(name)
            when (answer.str("type").orEmpty()) {
                "predicate", "noul" -> {
                    val probability = answer["probability"] ?: answer["noul"] ?: JsonNull
                    answers[name] = buildJsonObject {
                        put("type", "noul")
                        put("noul", probability)
                    }
                }

                "choice" -> {
                    val probabilityMap = LinkedHashMap<String, JsonElement>()
                    when (val probabilities = answer["probabilities"]) {
                        is JsonArray -> probabilities.forEach { entry ->
                            val obj = entry as? JsonObject ?: return@forEach
                            val value = obj.str("value") ?: obj.str("label") ?: return@forEach
                            obj["probability"]?.let { probabilityMap[value] = it }
                        }

                        is JsonObject -> probabilityMap.putAll(probabilities)
                        else -> Unit
                    }
                    val confidence = (answer["confidence"] as? JsonPrimitive)?.doubleOrNull
                        ?: probabilityMap.values.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.maxOrNull()
                    answers[name] = buildJsonObject {
                        put("type", "choice")
                        put("choice", answer["choice"] ?: JsonNull)
                        put("probabilities", JsonObject(probabilityMap))
                        if (confidence != null) put("confidence", confidence)
                    }
                }

                "score" -> {
                    val legend = LinkedHashMap<String, JsonElement>()
                    val probabilityMap = LinkedHashMap<String, JsonElement>()
                    val labelToIndex = HashMap<String, Int>()
                    meta?.scoreLabels?.forEachIndexed { levelIndex, label ->
                        legend[levelIndex.toString()] = JsonPrimitive(label)
                        labelToIndex[label] = levelIndex
                    }
                    when (val probabilities = answer["probabilities"]) {
                        is JsonArray -> probabilities.forEachIndexed { position, entry ->
                            val obj = entry as? JsonObject ?: return@forEachIndexed
                            val levelIndex = obj["value"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: position
                            val key = levelIndex.toString()
                            obj.str("label")?.let { legend[key] = JsonPrimitive(it) }
                            obj["probability"]?.let { probabilityMap[key] = it }
                        }

                        is JsonObject -> probabilities.forEach { (key, probability) ->
                            val levelIndex = key.trim().toIntOrNull() ?: labelToIndex[key] ?: probabilityMap.size
                            val normalized = levelIndex.toString()
                            if (!legend.containsKey(normalized)) legend[normalized] = JsonPrimitive(key)
                            probabilityMap[normalized] = probability
                        }

                        else -> Unit
                    }
                    val confidence = (answer["confidence"] as? JsonPrimitive)?.doubleOrNull
                        ?: probabilityMap.values.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.maxOrNull()
                    answers[name] = buildJsonObject {
                        put("type", "score")
                        put("score", answer["score"] ?: JsonNull)
                        if (legend.isNotEmpty()) put("legend", JsonObject(legend))
                        put("probabilities", JsonObject(probabilityMap))
                        if (confidence != null) put("confidence", confidence)
                    }
                }

                else -> {
                    val entry = LinkedHashMap(answer)
                    entry.remove("name")
                    answers[name] = JsonObject(entry)
                }
            }
        }

        return buildJsonObject {
            val model = requestedModel.ifEmpty { body.str("model").orEmpty() }
            if (model.isNotEmpty()) put("model", model)
            put("answers", JsonObject(answers))
            body["usage"]?.let { usage -> normalizeUsageFor(usage, DecisionProtocol.SYSTEM_ONE)?.let { put("usage", it) } }
        }
    }

    private fun normalizeUsageFor(usage: JsonElement, target: DecisionProtocol): JsonObject? {
        val obj = usage as? JsonObject ?: return null
        val input = obj["input_tokens"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }
            ?: obj["prompt_tokens"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 0
        val output = obj["output_tokens"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }
            ?: obj["completion_tokens"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 0
        val total = obj["total_tokens"]?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }?.takeIf { it > 0 }
            ?: (input + output)
        val out = LinkedHashMap(obj)
        out["input_tokens"] = JsonPrimitive(input)
        out["output_tokens"] = JsonPrimitive(output)
        if (target == DecisionProtocol.DECISIONS) out["total_tokens"] = JsonPrimitive(total)
        return JsonObject(out)
    }

    private fun JsonObject.maxProbability(): Double? =
        values.mapNotNull { (it as? JsonPrimitive)?.doubleOrNull }.maxOrNull()
}
