/*
 * tc-ui-loki-adapter
 *
 * 역할
 * - AI 질의의 서비스 로그 원천(TcAiLogPort)을 로그 저장소에서 읽는 어댑터입니다.
 * - 연결 설정은 tc.ui.ai.loki.* 이며, base-url이 비어 있으면 포트 빈을 만들지 않습니다.
 */

plugins {
    `java-library`
    id("com.nori.common.archunit-conventions")
    alias(libs.plugins.spring.dependency.management)
}

group = "com.nori.tc"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencies {
    implementation(project(":ui:tc-ui-core"))
    implementation(libs.jackson.databind)

    compileOnly(libs.spring.boot)
    compileOnly(libs.spring.boot.autoconfigure)
    compileOnly(libs.spring.context)
    annotationProcessor(libs.spring.boot.configuration.processor)

    testImplementation(platform(libs.junit.bom))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation(libs.spring.boot.starter.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.test {
    useJUnitPlatform()
}
