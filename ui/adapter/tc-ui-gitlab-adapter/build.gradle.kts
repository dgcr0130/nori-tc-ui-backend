/*
 * tc-ui-gitlab-adapter
 *
 * 역할
 * - AI 질의의 소스 코드 원천(TcAiCodePort)을 소스 저장소에서 읽는 어댑터입니다.
 * - 연결 설정은 tc.ui.ai.gitlab.* 이며, base-url·token-file·projects가 모두 있어야 포트 빈을 만듭니다.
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
