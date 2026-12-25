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
    private static final String FIXTURE_SHA256 = "c8a4264c7309086604d6234b0123635553c0313506fa9fb2f5f499a8913b0edd";
    private static final String TC_CONTRACT_DIGEST = "ef15fce0837419feb407cdcc9a77aca4135a02f153bccd17792c0674593823df";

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
                    assertEquals(27, tools.size() + documents.size());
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
