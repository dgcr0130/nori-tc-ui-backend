package com.nori.tc.ui.adapters.tempo.config;

import com.nori.tc.ui.adapters.tempo.TempoTraceAdapter;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 분산 추적 원천 포트를 등록합니다. AI 연동이 켜져 있고 주소가 있을 때만 켜집니다.
 * 등록하지 않으면 도구는 원천 이용 불가로 답합니다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
@ConditionalOnExpression("!'${tc.ui.ai.tempo.base-url:}'.isBlank()")
public class UiTempoSourceConfiguration {
    /** 연결은 컨텍스트가 닫힐 때 함께 닫힙니다. */
    @Bean(destroyMethod = "close")
    public TempoTraceAdapter tempoTraceAdapter(final UiTempoProperties properties) {
        return new TempoTraceAdapter(properties.baseUrl(), Duration.ofHours(properties.retentionHours()),
                Duration.ofMillis(properties.requestTimeoutMs()), Clock.systemUTC());
    }
}
