package com.nori.tc.ui.adapters.web.ai;

import com.nori.tc.ui.adapters.web.config.UiWebAdapterModuleConfiguration;
import com.nori.tc.ui.core.port.db.TcAiApprovalPort;
import java.lang.reflect.Executable;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Stream;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** 웹 모듈이 실제로 등록한 도구 구성 클래스를 모읍니다. 구성이 새 협력자를 받아도 시험을 고치지 않습니다. */
final class TcAiToolConfigurations {
    private TcAiToolConfigurations() {}

    static Class<?>[] all() {
        return Arrays.stream(UiWebAdapterModuleConfiguration.class.getAnnotation(Import.class).value())
                .filter(type -> type.getSimpleName().startsWith("TcAi") && type.getSimpleName().endsWith("ToolConfiguration"))
                .toArray(Class<?>[]::new);
    }

    /** 모든 계약 필드가 보이는 판정과, 필수 협력자의 빈 대역으로 전체 도구를 올립니다. */
    static ApplicationContextRunner runner() {
        return new ApplicationContextRunner().withUserConfiguration(all())
                .withPropertyValues("nori.ai.integration.enabled=true")
                .withInitializer(context -> Arrays.stream(all()).flatMap(TcAiToolConfigurations::collaborators).distinct()
                        .forEach(type -> context.getBeanFactory().registerSingleton(type.getName(),
                                type == TcAiApprovalPort.class ? new TcAiVisibleApprovals(Set.of(), 3L) : Mockito.mock(type))));
    }

    private static Stream<Class<?>> collaborators(Class<?> configuration) {
        return Stream.<Executable>concat(Arrays.stream(configuration.getConstructors()),
                        Arrays.stream(configuration.getMethods()).filter(method -> method.isAnnotationPresent(Bean.class)))
                .flatMap(executable -> Arrays.stream(executable.getParameterTypes()))
                .filter(type -> type != ObjectProvider.class);
    }
}
