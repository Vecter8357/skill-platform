package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;

import static com.melon.skill.memory.MemoryTrace.Type.*;
import static com.melon.skill.support.Checks.require;

/** 将连续的宿主事件配成模型轮次，并按派发 ID 核对工具结果。 */
/**
 * 轨迹证明解析器，将原始事件序列整理为模型请求、工具调用和结果之间的可验证关系。
 */
record MemoryTraceProof(JsonNode start, JsonNode end, List<MemoryTrace> tools, boolean modelSucceeded) {
    static MemoryTraceProof read(List<MemoryTraceStore.Entry> entries) {
        List<MemoryTrace> host = entries.stream().filter(entry -> entry.role().equals("HOST"))
                .map(MemoryTraceStore.Entry::event).toList();
        if (host.isEmpty() || host.stream().noneMatch(event -> event.type() == TASK_COMPLETED)) return null;
        require(host.stream().map(MemoryTrace::producerId).distinct().count() == 1, "宿主轨迹存在多个生产者");
        for (int index = 0; index < host.size(); index++) {
            if (host.get(index).sequence() != index + 1) return null;
        }
        require(host.stream().filter(event -> event.type() == TASK_STARTED).count() == 1
                && host.stream().filter(event -> event.type() == TASK_COMPLETED).count() == 1
                && host.getFirst().type() == TASK_STARTED && host.getLast().type() == TASK_COMPLETED, "宿主轨迹起止冲突");
        var requests = new LinkedHashMap<Integer, MemoryTrace>();
        var responses = new LinkedHashMap<Integer, MemoryTrace>();
        var decisions = new LinkedHashMap<String, Tool>();
        var observed = new HashSet<String>();
        List<MemoryTrace> tools = new ArrayList<>();
        for (MemoryTrace event : host) {
            JsonNode data = event.data();
            int round = data.path("round").asInt();
            switch (event.type()) {
                case TASK_STARTED, TASK_COMPLETED -> { }
                case MODEL_REQUEST -> require(round == requests.size() + 1 && requests.size() == responses.size()
                        && observed.size() == decisions.size() && requests.putIfAbsent(round, event) == null, "模型请求轮次或顺序错误");
                case MODEL_RESPONSE -> {
                    require(requests.containsKey(round) && responses.putIfAbsent(round, event) == null, "模型响应无法对应真实轮次");
                    var declared = new HashSet<String>();
                    data.path("toolCalls").forEach(id -> {
                        String name = data.path("toolNames").path(id.asText()).textValue();
                        require(data.path("successful").asBoolean() && name != null && declared.add(id.asText())
                                && decisions.putIfAbsent(id.asText(), new Tool(round, name)) == null, "模型工具请求缺少唯一调用 ID");
                    });
                    require(declared.size() == data.path("toolNames").size(), "模型工具请求映射不完整");
                }
                case TOOL_RESULT -> {
                    String id = data.path("toolCallId").asText();
                    Tool declared = decisions.get(id);
                    require(declared != null && declared.round() == round && declared.name().equals(data.path("modelToolName").asText())
                            && observed.add(id), "工具结果无法与模型选择配对");
                    tools.add(event);
                }
                default -> throw new IllegalArgumentException("宿主轨迹包含不支持的事件");
            }
        }
        if (requests.isEmpty() || requests.size() != responses.size() || observed.size() != decisions.size()) return null;
        return new MemoryTraceProof(host.getFirst().data(), host.getLast().data(), List.copyOf(tools),
                responses.values().stream().allMatch(event -> event.data().path("successful").asBoolean()));
    }

    private record Tool(int round, String name) {}
}
