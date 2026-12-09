package com.melon.skill.support;

import java.util.regex.Pattern;
/**
 * 项目通用输入校验工具，集中处理布尔条件和轨迹标识符校验。
 */

public final class Checks {
    private static final Pattern TRACE_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,119}");

    private Checks() {}

    public static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }

    public static void traceIdentifier(String value) {
        require(value != null && TRACE_ID.matcher(value).matches(), "无效的轨迹标识");
    }
}
