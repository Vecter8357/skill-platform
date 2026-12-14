package com.melon.skill.memory;

import java.util.regex.Pattern;

import static com.melon.skill.support.Checks.require;

/** 只处理允许上报的短文本。模型材料还需逐字段投影。 */
final class ReportText {
    private static final Pattern PRIVATE = Pattern.compile(
            "(?i)\\bBearer\\s+\\S+|(?:password|passwd|token|api[_-]?key|密码|密钥)\\s*[:=：]\\s*\\S+"
            + "|\\bsk-[\\w-]{12,}|[\\w.%+-]+@[\\w.-]+\\.[a-z]{2,}|(?<!\\d)1[3-9]\\d{9}(?!\\d)"
            + "|[a-z]:[\\\\/]\\S+|/(?:home|Users|root|var|tmp)/\\S+|https?://\\S+");
    private ReportText() {}

    static String clean(String text) {
        if (text == null) return "";
        return PRIVATE.matcher(text).replaceAll("[已隐去]").replaceAll("[\\p{Cc}\\s]+", " ").strip();
    }

    static String input(String value, int limit) {
        String text = MemoryTaskContext.requireReportText(value, limit);
        require(!PRIVATE.matcher(text).find(), "上报文本含敏感信息，请先脱敏");
        return text.strip();
    }

    static boolean placeholder(String action) {
        return action.isBlank() || action.matches("处理本轮任务请求[。.]?|处理模型选择的工具调用[。.]?|(?:已)?(?:处理|完成|执行)(?:本轮)?(?:用户)?任务[。.]?");
    }
}
