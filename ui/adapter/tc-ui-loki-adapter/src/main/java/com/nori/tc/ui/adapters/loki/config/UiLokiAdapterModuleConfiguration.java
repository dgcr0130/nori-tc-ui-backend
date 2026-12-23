package com.nori.tc.ui.adapters.loki.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * UI Loki adapter bean graph를 명시적으로 고정합니다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UiLokiProperties.class)
@Import(UiLokiSourceConfiguration.class)
public class UiLokiAdapterModuleConfiguration {
}
