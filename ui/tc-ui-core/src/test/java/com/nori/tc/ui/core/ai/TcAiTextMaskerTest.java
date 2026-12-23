package com.nori.tc.ui.core.ai;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** 짝 자료는 브로커의 {@code nori_ai_broker.wire.mask_text}를 실행해 얻은 입력과 출력입니다. */
class TcAiTextMaskerTest {
    private static final String OMITTED = "…(이하 생략)";

    @Test
    void masksExactlyLikeTheBrokerAndStaysUnchangedWhenMaskedAgain() throws IOException {
        JsonNode pairs;
        try (InputStream input = TcAiTextMaskerTest.class.getResourceAsStream("/ai/broker-mask-pairs.json")) {
            pairs = JsonMapper.builder().build().readTree(input);
        }
        assertThat(pairs.size()).isGreaterThanOrEqualTo(20);
        for (JsonNode pair : pairs) {
            String masked = TcAiTextMasker.mask(pair.get("input").asString());
            assertThat(masked).isEqualTo(pair.get("masked").asString());
            assertThat(TcAiTextMasker.mask(masked)).isEqualTo(masked);
        }
    }

    @Test
    void keepsLineBreaksAndTabsButRemovesOtherControlCharactersAndBrokenSurrogates() {
        assertThat(TcAiTextMasker.mask("첫 줄\r\n\t둘째\r셋째\u0000\u001b[31m\u007f\u0085끝 \ud800😀\udc00"))
                .isEqualTo("첫 줄\n\t둘째\n셋째[31m끝 😀");
    }

    @Test
    void controlCharactersCannotHideASecret() {
        assertThat(TcAiTextMasker.mask("pass\u0000word=fake 다음")).isEqualTo("[마스킹] 다음");
    }

    /** 브로커가 한 번 가린 뒤 다시 걸리는 글은 브로커에서 값 전체가 버려지므로 여기서 끝까지 가려야 합니다. */
    @Test
    void repeatsUntilNoRuleMatches() {
        assertThat(TcAiTextMasker.mask("password: }fake@example.com 끝")).isEqualTo("[마스킹] 끝");
    }

    @Test
    void limitsLengthByCodePointsAndMarksTheOmission() {
        String exact = "😀".repeat(2_000);
        assertThat(TcAiTextMasker.mask(exact)).isEqualTo(exact);
        String limited = TcAiTextMasker.mask(exact + "가");
        assertThat(limited).isEqualTo("😀".repeat(1_992) + OMITTED);
        assertThat(limited.codePointCount(0, limited.length())).isEqualTo(2_000);
    }

    /** 자르기 전에는 규칙에 걸리지 않던 글이 자른 자리에서 전화번호나 이름표 모양이 되는 경우입니다. */
    @ParameterizedTest
    @ValueSource(strings = {"01012345678999", "password=}", "이름:   ,", "\"password\":\"\"", "a01012345678bcde"})
    void cutPositionDoesNotCreateANewMatch(String boundary) {
        for (int shift = 0; shift <= boundary.length(); shift++) {
            String text = "가".repeat(1_992 - shift) + boundary + "나".repeat(100);
            String limited = TcAiTextMasker.mask(text);
            assertThat(limited).endsWith(OMITTED).doesNotContain("[마스킹]");
            assertThat(TcAiTextMasker.mask(limited)).isEqualTo(limited);
        }
    }

    @Test
    void veryLongTextIsMaskedWithoutDeepRecursion() {
        assertThat(TcAiTextMasker.mask("fake@a" + ".b".repeat(200_000) + " 끝")).isEqualTo("[마스킹] 끝");
        assertThat(TcAiTextMasker.mask("x".repeat(500_000))).hasSize(2_000);
        assertThat(TcAiTextMasker.mask("{\"password\":\"" + "가😀 ".repeat(200_000) + "\"}")).isEqualTo("{\"[마스킹]\"}");
        assertThat(TcAiTextMasker.mask("이름:" + "가😀".repeat(200_000) + " 끝")).isEqualTo("[마스킹] 끝");
    }

    /** 되돌아가며 다시 읽으면 4만 자에서 수십 초가 걸리는 모양입니다. */
    @Test
    void longTextIsReadInLinearTime() {
        for (String head : List.of("", "\"token\"", "token:", "\"token\":\"", "\"이름\"", "이름:")) {
            for (String unit : List.of(" ", "\\", "\"token\":", "\"token\":\"\",", "\"token\":\"a", "token:\\\"", "\"이름\":",
                    "\"이름\":\"\",", "a1", "1", "01234567-", "010-1234-", "4bf92f3577b34da6a3ce929d0e0e4736 ", "표시 ")) {
                String text = head + unit.repeat(40_000 / unit.length());
                String masked = assertTimeoutPreemptively(Duration.ofSeconds(2), () -> TcAiTextMasker.mask(text), head + unit);
                assertThat(TcAiTextMasker.mask(masked)).isEqualTo(masked);
            }
        }
    }

    @Test
    void randomIdentifiersAreNeverChanged() {
        var random = new Random(20261224);
        for (int i = 0; i < 10_000; i++) {
            for (int bytes : new int[] {8, 16, 20, 32}) {
                byte[] value = new byte[bytes];
                random.nextBytes(value);
                String identifier = HexFormat.of().formatHex(value);
                assertThat(TcAiTextMasker.mask(identifier)).isEqualTo(identifier);
            }
            String uuid = new UUID(random.nextLong(), random.nextLong()).toString();
            assertThat(TcAiTextMasker.mask(uuid)).isEqualTo(uuid);
        }
    }
}
