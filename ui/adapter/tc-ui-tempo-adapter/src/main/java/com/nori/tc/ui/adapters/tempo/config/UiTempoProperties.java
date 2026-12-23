package com.nori.tc.ui.adapters.tempo.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 추적 저장소 연결 설정입니다. {@code baseUrl}이 비어 있으면 추적 원천을 쓰지 않습니다.
 *
 * @param baseUrl 추적 저장소 주소
 * @param retentionHours 추적 보관 시간
 * @param requestTimeoutMs 요청 한 건의 제한 시간(밀리초)
 */
@ConfigurationProperties(prefix = "tc.ui.ai.tempo")
public record UiTempoProperties(@DefaultValue("") String baseUrl, @DefaultValue("24") long retentionHours,
                                @DefaultValue("5000") long requestTimeoutMs) {
    public UiTempoProperties {
        if (retentionHours <= 0) {
            throw new IllegalArgumentException("tc.ui.ai.tempo.retention-hours 는 양수여야 합니다. 값=" + retentionHours);
        }
        if (requestTimeoutMs <= 0) {
            throw new IllegalArgumentException("tc.ui.ai.tempo.request-timeout-ms 는 양수여야 합니다. 값=" + requestTimeoutMs);
        }
    }
}
