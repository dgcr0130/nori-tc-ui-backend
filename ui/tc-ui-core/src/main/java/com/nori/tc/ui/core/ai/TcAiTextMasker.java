package com.nori.tc.ui.core.ai;

import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 긴 글 필드에서 비밀·개인정보만 가립니다.
 * 규칙과 순서는 브로커 {@code wire.py}의 {@code MASK_RULES}와 같으며, 브로커가 결과를 다시 가려도 바뀌지 않습니다.
 */
public final class TcAiTextMasker {
    private static final int LIMIT = 2_000;
    private static final String OMITTED = "…(이하 생략)";
    private static final String MASK = "[마스킹]";
    private static final String UNMASKED = "unmasked";
    private static final String EMAIL_LOCAL = "[A-Z0-9.!#$%&'*+/=?^_`{|}~-]";
    // 따옴표로 감싼 키(JSON, 이스케이프된 JSON)의 문자열 값은 공백이 있어도 같은 따옴표가 닫힐 때까지 가립니다.
    private static final String QUOTED_VALUE = "(\\\\*[\"'])\\s*[:=]\\s*\\1(?:(?!(?<!\\\\)\\1)[^\\r\\n])++";
    private static final Pattern LINE_BREAK = Pattern.compile("\r\n?");
    // 줄바꿈과 탭을 뺀 제어 문자와 짝이 맞지 않는 surrogate입니다.
    private static final Pattern REMOVED = Pattern.compile("[\\p{Cc}&&[^\\n\\t]]|\\p{Cs}");
    private static final List<Pattern> RULES = List.of(
            rule("(?:bearer\\s+)[A-Za-z0-9._~+/-]+=*"),
            rule("(?:api[_-]?key|password|passwd|secret|token)(?:" + QUOTED_VALUE
                    + "|(?:\\\\*[\"'])?\\s*[:=]\\s*(?:\\\\*[\"'])?(?!\\\\*[\"'])[^\\s\"',;}]+)"),
            // 반복 묶음은 소유 수량자로 두어 긴 글에서도 정규식 재귀가 깊어지지 않습니다. 일치 범위는 같습니다.
            rule(EMAIL_LOCAL + "++@[A-Z0-9-]++(?:\\.[A-Z0-9-]++)++|(?<" + UNMASKED + ">" + EMAIL_LOCAL + "++)"),
            // 낱말 전체가 소문자 16진수 식별자(추적 ID, 커밋, 지문, UUID)이면 그 안의 숫자를 전화번호로 보지 않습니다.
            rule("(?<!\\w)(?-i:(?<" + UNMASKED + ">[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}"
                    + "|(?=[0-9]{0,63}[a-f])[0-9a-f]{16,64}))(?!\\w)|(?<!\\d)(?:\\+82[- .]?)?0?1[016789][- .]?\\d{3,4}[- .]?\\d{4}(?!\\d)"),
            rule("(?:표시\\s*이름|이름|성명|display[_ -]?name)(?:" + QUOTED_VALUE
                    + "|(?:\\\\*[\"'])?\\s*[:=]\\s*(?!\\\\*[\"']\\\\*[\"'](?:[\\s\\\\,;}\\])]|\\z))[^\\s,;]+)"),
            rule("(?:AIGW[_-])?SENTINEL[_:-][A-Za-z0-9_@.:-]+"));

    private TcAiTextMasker() {}

    /** 가린 뒤 돌려줄 수 있는 길이까지 줄입니다. */
    public static String mask(String text) {
        return limited(maskWhole(text));
    }

    /** 길이를 줄이지 않고 가리기만 합니다. */
    public static String maskWhole(String text) {
        String masked = REMOVED.matcher(LINE_BREAK.matcher(text).replaceAll("\n")).replaceAll("");
        // 앞 규칙에 걸리지 않던 "이름: }a@b.c" 같은 글은 뒤 규칙이 바꾼 뒤에 걸리므로 바뀌지 않을 때까지 되풀이합니다.
        for (String next = maskOnce(masked); !next.equals(masked); next = maskOnce(masked)) masked = next;
        return masked;
    }

    private static String limited(String masked) {
        if (masked.codePointCount(0, masked.length()) <= LIMIT) return masked;
        int end = masked.offsetByCodePoints(0, LIMIT - OMITTED.codePointCount(0, OMITTED.length()));
        // 자른 자리에서 새로 규칙에 걸리면(예: 더 긴 숫자의 앞부분이 전화번호 모양) 걸린 부분의 앞까지 더 줄입니다.
        String result = masked.substring(0, end) + OMITTED;
        for (int start = firstMatch(result); start >= 0; start = firstMatch(result)) {
            result = masked.substring(0, start) + OMITTED;
        }
        return result;
    }

    private static int firstMatch(String text) {
        for (Pattern rule : RULES) {
            Matcher matcher = rule.matcher(text);
            while (matcher.find()) if (!unmasked(matcher)) return matcher.start();
        }
        return -1;
    }

    private static String maskOnce(String text) {
        String masked = text;
        for (Pattern rule : RULES) masked = rule.matcher(masked).replaceAll(TcAiTextMasker::replacement);
        return masked;
    }

    private static String replacement(MatchResult match) {
        return unmasked(match) ? Matcher.quoteReplacement(match.group()) : MASK;
    }

    private static boolean unmasked(MatchResult match) {
        return match.namedGroups().containsKey(UNMASKED) && match.group(UNMASKED) != null;
    }

    private static Pattern rule(String expression) {
        return Pattern.compile(expression, Pattern.CASE_INSENSITIVE);
    }
}
