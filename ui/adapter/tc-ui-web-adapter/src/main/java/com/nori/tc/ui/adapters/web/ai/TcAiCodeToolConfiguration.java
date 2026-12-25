package com.nori.tc.ui.adapters.web.ai;

import com.nori.ai.integration.api.AiToolItem;
import com.nori.ai.integration.api.AiToolRegistration;
import com.nori.tc.ui.core.ai.source.TcAiCodePort;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import java.util.LinkedHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 소스 코드 도구를 등록합니다. */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "nori.ai.integration.enabled", havingValue = "true")
public class TcAiCodeToolConfiguration {
    private final TcAiToolRegistrar registrar;
    private final ObjectProvider<TcAiCodePort> code;

    public TcAiCodeToolConfiguration(final TcAiApprovalPort approvals, final ObjectProvider<TcAiCodePort> code) {
        this.registrar = new TcAiToolRegistrar(approvals);
        this.code = code;
    }

    @Bean
    public AiToolRegistration tcAiCodeSearch() {
        return registrar.registered(TcAiPublicTool.CODE_SEARCH, call -> TcAiToolResults.fromSource(call, code,
                port -> port.search((String) call.arguments().get("symbol"), call.deadline()), TcAiCodeToolConfiguration::item));
    }

    @Bean
    public AiToolRegistration tcAiCodeRead() {
        return registrar.registered(TcAiPublicTool.CODE_READ, call -> TcAiToolResults.fromSource(call, code,
                port -> port.read((String) call.arguments().get("file"), call.deadline()), TcAiCodeToolConfiguration::part));
    }

    private static AiToolItem part(final TcAiCodePort.FilePart part) {
        var values = new LinkedHashMap<String, Object>();
        values.put("repository", part.repository());
        values.put("path", part.path());
        values.put("commit", part.commit());
        values.put("totalLines", part.totalLines());
        values.put("startLine", part.startLine());
        values.put("endLine", part.endLine());
        values.put("snippet", part.snippet());
        return TcAiToolResults.item(part.ref(), values, null);
    }

    private static AiToolItem item(final TcAiCodePort.Snippet snippet) {
        var values = new LinkedHashMap<String, Object>();
        values.put("repository", snippet.repository());
        values.put("path", snippet.path());
        values.put("commit", snippet.commit());
        values.put("startLine", snippet.startLine());
        values.put("endLine", snippet.endLine());
        values.put("snippet", snippet.snippet());
        return TcAiToolResults.item(snippet.ref(), values, null);
    }
}
