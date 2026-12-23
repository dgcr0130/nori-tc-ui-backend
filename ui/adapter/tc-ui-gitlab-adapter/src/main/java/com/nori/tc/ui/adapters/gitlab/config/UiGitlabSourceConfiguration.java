package com.nori.tc.ui.adapters.gitlab.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;

/**
 * 소스 코드 원천 포트를 등록하는 자리입니다. AI 연동이 켜져 있고 주소가 있을 때만 켜집니다.
 * 이 자리가 비어 있으면 도구는 원천 이용 불가로 답합니다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
@ConditionalOnExpression("!'${tc.ui.ai.gitlab.base-url:}'.isBlank()")
public class UiGitlabSourceConfiguration {
}
