package com.nori.tc.ui.adapters.gitlab.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * UI Gitlab adapter bean graph를 명시적으로 고정합니다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UiGitlabProperties.class)
@Import(UiGitlabSourceConfiguration.class)
public class UiGitlabAdapterModuleConfiguration {
}
