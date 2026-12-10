package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiAccessDecisionProvider;
import com.nori.ai.integration.api.AiDocumentScopeRegistration;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.ai.integration.config.AiContractCatalog;
import com.nori.tc.ui.core.ai.TcAiReadPort;
import com.nori.tc.ui.core.ai.TcAiReadService;
import com.nori.tc.ui.core.port.db.EqpQueryPort;
import com.nori.tc.ui.core.port.db.PermissionPort;
import com.nori.tc.ui.core.port.db.UserPort;
import com.nori.tc.ui.core.service.EqpManagementService;
import com.nori.tc.ui.core.service.ModelFlowQueryService;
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
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** 공유 골든 픽스처(설계 3.10)와 TC 웹 어댑터의 실제 등록 Bean으로 만든 호스트 계약을 대조합니다. */
class TcAiContractTest {
    private static final String FIXTURE_SHA256 = "f74e4968207a57dcbce0b1f2f8ae54e68bfa372c20e19e5b1833e808ae6341ea";
    private static final String TC_CONTRACT_DIGEST = "419760aaee69a547c48ff9d445e25ba28022509009857dd7a3799552c91b28d5";

    @Test
    void tcContractMatchesGoldenBytesAndDigest() throws IOException {
        byte[] golden;
        try (InputStream input = TcAiContractTest.class.getResourceAsStream("/protocol-v2/contract-tc.json")) {
            golden = input.readAllBytes();
        }
        assertEquals(FIXTURE_SHA256, AiAccessDecisionProvider.digestOf(golden));
        var catalog = new AtomicReference<AiContractCatalog>();
        new ApplicationContextRunner().withUserConfiguration(TcAiToolConfiguration.class)
                .withPropertyValues("nori.ai.integration.enabled=true")
                .withBean(TcAiReadService.class, () -> new TcAiReadService(mock(TcAiReadPort.class), mock(TcAiReadPort.RedisReads.class)))
                .withBean(com.nori.tc.ui.core.port.db.TcAiApprovalPort.class, () -> new TcAiVisibleApprovals(Set.of(), null))
                .withBean(EqpManagementService.class, () -> mock(EqpManagementService.class))
                .withBean(UserPort.class, () -> mock(UserPort.class))
                .withBean(PermissionPort.class, () -> mock(PermissionPort.class))
                .withBean(EqpQueryPort.class, () -> mock(EqpQueryPort.class))
                .withBean(ModelFlowQueryService.class, () -> mock(ModelFlowQueryService.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var tools = List.copyOf(context.getBeansOfType(AiToolRegistration.class).values());
                    var documents = List.copyOf(context.getBeansOfType(AiDocumentScopeRegistration.class).values());
                    assertEquals(11, tools.size() + documents.size());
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
