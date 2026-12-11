package com.melon.skill.memory;

import com.fasterxml.jackson.databind.JsonNode;
import static com.melon.skill.support.Checks.require;
import static com.melon.skill.support.Checks.traceIdentifier;

/** 只检查收件协议，事件内容按宿主上报保存。 */
public record MemoryTrace(String eventId, String traceId, String rootRequestId, String producerId, int sequence,
                          Type type, String intent, JsonNode data) {
    public enum Type { TASK_STARTED, MODEL_REQUEST, MODEL_RESPONSE, TOOL_RESULT, SKILL_STARTED, SKILL_RESULT,
        SKILL_OBSERVATION, TASK_COMPLETED }

    static final int MAX_SEQUENCE = 4096;

    void validate() {
        for (String value : new String[]{eventId, traceId, rootRequestId, producerId, intent}) traceIdentifier(value);
        require(sequence >= 1 && sequence <= MAX_SEQUENCE && type != null && data != null && data.isObject(), "无效的轨迹事件");
        require(data.toString().length() <= 8192, "轨迹事件超出大小限制");
    }
}
