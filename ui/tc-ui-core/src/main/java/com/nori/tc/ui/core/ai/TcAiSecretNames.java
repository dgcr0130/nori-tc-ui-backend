package com.nori.tc.ui.core.ai;

import java.util.Locale;
import java.util.Set;

/** 값이 비밀인 파라미터의 이름입니다. */
public final class TcAiSecretNames {
    private static final Set<String> NAMES = Set.of("password", "api_token", "private_key");

    private TcAiSecretNames() {}

    /** 전체 이름만 대조하여 password_timeout 같은 일반 파라미터까지 가리지 않습니다. */
    public static boolean contains(final String parameterName) {
        return parameterName != null && NAMES.contains(parameterName.toLowerCase(Locale.ROOT));
    }
}
