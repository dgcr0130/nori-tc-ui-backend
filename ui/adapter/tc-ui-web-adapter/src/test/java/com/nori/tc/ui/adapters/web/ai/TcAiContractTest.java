package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 공유 골든 픽스처(설계 3.10)와 TC 웹 어댑터의 실제 등록 Bean으로 만든 호스트 계약을 대조합니다. */
class TcAiContractTest {
    private static final String FIXTURE_SHA256 = "0c882338faf9f0190c351c9a2bd8880721827bfbadd0b7fcfccf2e8a42192b47";
    private static final String TC_CONTRACT_DIGEST = "f3e7b2e41f44a87a96bf75a645c3f7cdc14b75d354a0e256b8e5f749c381c0de";

    @Test
    void tcContractMatchesGoldenBytesAndDigest() throws IOException {
        byte[] golden;
        try (InputStream input = TcAiContractTest.class.getResourceAsStream("/protocol-v2/contract-tc.json")) {
            golden = input.readAllBytes();
        }
        assertEquals(FIXTURE_SHA256, AiAccessDecisionProvider.digestOf(golden));
        var catalog = new AtomicReference<AiContractCatalog>();
        TcAiToolConfigurations.runner()
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var tools = List.copyOf(context.getBeansOfType(AiToolRegistration.class).values());
                    var documents = List.copyOf(context.getBeansOfType(AiDocumentScopeRegistration.class).values());
                    assertEquals(30, tools.size() + documents.size());
                    catalog.set(new AiContractCatalog("TC", "AI_REVIEW", tools, documents));
                });
        assertArrayEquals(golden, catalog.get().json());
        assertEquals(TC_CONTRACT_DIGEST, catalog.get().digest());
    }

    @Test
    void applicationPropertiesHaveNoToolsOrPermissionCodes() throws IOException {
        // Gradle 시험 작업 디렉터리는 이 모듈 디렉터리이며, 소비자 속성 정본은 starter 모듈에 있습니다.
        Path file = Path.of("..", "..", "starter", "tc-ui-backend-starter", "src", "main", "resources", "application.properties");
        var properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        assertEquals(Set.of("nori.ai.integration.enabled", "nori.ai.integration.browser-credential",
                "nori.ai.integration.system-id", "nori.ai.integration.issuer", "nori.ai.integration.review-permission"),
                properties.stringPropertyNames());
    }
}
