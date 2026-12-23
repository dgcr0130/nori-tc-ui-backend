package com.nori.tc.ui.adapters.loki.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * 로그 저장소 연결 설정입니다. {@code baseUrl}이 비어 있으면 로그 원천을 쓰지 않습니다.
 *
 * @param baseUrl 로그 저장소 주소
 * @param namespace 읽을 로그의 배포 네임스페이스
 * @param retentionHours 로그 보관 시간
 * @param requestTimeoutMs 요청 한 건의 제한 시간(밀리초)
 */
@ConfigurationProperties(prefix = "tc.ui.ai.loki")
public record UiLokiProperties(@DefaultValue("") String baseUrl, @DefaultValue("tc") String namespace,
                               @DefaultValue("720") long retentionHours, @DefaultValue("5000") long requestTimeoutMs) {
    public UiLokiProperties {
        if (retentionHours <= 0) {
            throw new IllegalArgumentException("tc.ui.ai.loki.retention-hours 는 양수여야 합니다. 값=" + retentionHours);
        }
        if (requestTimeoutMs <= 0) {
            throw new IllegalArgumentException("tc.ui.ai.loki.request-timeout-ms 는 양수여야 합니다. 값=" + requestTimeoutMs);
        }
    }
}
