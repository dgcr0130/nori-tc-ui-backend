package com.nori.tc.ui.adapters.tempo.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * UI Tempo adapter bean graph를 명시적으로 고정합니다.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UiTempoProperties.class)
@Import(UiTempoSourceConfiguration.class)
public class UiTempoAdapterModuleConfiguration {
}
