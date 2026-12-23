package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolCall;
import com.nori.ai.integration.api.AiToolResult;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.function.Function;

/** 기간 입력입니다. 시작은 포함하고 끝은 포함하지 않으며, 둘 다 null이면 기간을 정하지 않은 것입니다. */
record TcAiToolPeriod(Instant from, Instant to) {
    private static final String UTC = "[0-9]{4}-[0-9]{2}-[0-9]{2}T(?:[01][0-9]|2[0-3]):[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z";

    TcAiToolPeriod {
        if ((from == null) != (to == null) || from != null && !from.isBefore(to)) {
            throw new IllegalArgumentException("기간 입력 오류");
        }
    }

    /** 기간이 잘못됐으면 읽지 않고 입력 오류로 답합니다. */
    static AiToolResult optional(final AiToolCall call, final Function<TcAiToolPeriod, AiToolResult> read) {
        final TcAiToolPeriod period;
        try { period = new TcAiToolPeriod(utc(call.arguments().get("from")), utc(call.arguments().get("to"))); }
        catch (IllegalArgumentException invalid) { return TcAiToolResults.invalidInput(); }
        return read.apply(period);
    }

    /** 기간이 없거나 잘못됐으면 읽지 않고 입력 오류로 답합니다. */
    static AiToolResult required(final AiToolCall call, final Function<TcAiToolPeriod, AiToolResult> read) {
        return optional(call, period -> period.from() == null ? TcAiToolResults.invalidInput() : read.apply(period));
    }

    private static Instant utc(final Object value) {
        if (value == null) return null;
        if (!(value instanceof String text) || !text.matches(UTC)) throw new IllegalArgumentException("UTC 시각 입력 오류");
        try { return Instant.parse(text); }
        catch (DateTimeParseException invalid) { throw new IllegalArgumentException("UTC 시각 입력 오류", invalid); }
    }
}
