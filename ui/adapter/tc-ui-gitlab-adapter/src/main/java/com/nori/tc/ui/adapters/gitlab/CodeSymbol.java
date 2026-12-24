package com.nori.tc.ui.adapters.gitlab;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 찾을 이름을 풀어 놓은 것입니다.
 *
 * @param packageName 패키지까지 붙은 이름이면 그 패키지이고, 아니면 빈 문자열입니다.
 * @param types 바깥부터 안쪽 순서의 클래스 이름입니다. 클래스로 볼 수 없는 이름(이벤트 코드·설정 키)이면 그 이름 하나입니다.
 * @param member 클래스 안에서 찾을 메서드·상수·안쪽 클래스이며 없으면 null입니다.
 */
record CodeSymbol(String packageName, List<String> types, String member) {
    private static final Pattern PACKAGE_PART = Pattern.compile("[a-z_][a-z0-9_]*");
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_$]*");
    /** 람다 본문은 실행 시 {@code lambda$메서드$번호} 라는 이름을 갖습니다. */
    private static final Pattern LAMBDA = Pattern.compile("lambda\\$(\\w+)\\$\\d+");

    static CodeSymbol parse(final String symbol) {
        // $$ 뒤는 프록시가 실행 중에 붙인 이름이라 소스에 없습니다.
        var parts = Arrays.asList(symbol.replaceAll("\\$\\$[^.]*", "").split("\\."));
        int first = 0;
        while (first < parts.size() && PACKAGE_PART.matcher(parts.get(first)).matches()) first++;
        boolean single = parts.size() == 1 && !symbol.contains("$");
        if (single || first == parts.size() || !parts.stream().allMatch(part -> NAME.matcher(part).matches())
                || !Character.isUpperCase(parts.get(first).charAt(0))) {
            return new CodeSymbol("", List.of(symbol), null);
        }
        var types = new ArrayList<String>();
        for (String type : parts.get(first).split("\\$")) {
            // 이름 없는 안쪽 클래스는 번호만, 메서드 안의 클래스는 번호가 앞에 붙습니다.
            String name = type.replaceFirst("^\\d+", "");
            if (!name.isEmpty()) types.add(name);
        }
        for (int i = first + 1; i < parts.size() - 1; i++) types.add(parts.get(i));
        String member = first + 1 < parts.size() ? parts.getLast() : null;
        if (member != null) {
            var lambda = LAMBDA.matcher(member);
            if (lambda.matches()) member = lambda.group(1);
            if (member.equals("new") || member.equals("static")) member = null;
        }
        return new CodeSymbol(String.join(".", parts.subList(0, first)), List.copyOf(types), member);
    }

    /** 검색어이자, 선언 파일의 이름이 되는 가장 바깥 이름입니다. */
    String name() {
        return types.getFirst();
    }

    /** 특정 클래스 안의 선언만 찾는지입니다. 아니면 쓰인 곳까지 찾습니다. */
    boolean insideType() {
        return member != null || types.size() > 1;
    }

    /** 파일의 폴더가 패키지와 맞는지입니다. 로그가 한 글자로 줄인 마디는 첫 글자만 비교합니다. */
    boolean inPackage(final String path) {
        if (packageName.isEmpty()) return true;
        var expected = packageName.split("\\.");
        var folders = path.split("/");
        int offset = folders.length - 1 - expected.length;
        if (offset < 0) return false;
        for (int i = 0; i < expected.length; i++) {
            String folder = folders[offset + i];
            if (!(expected[i].length() == 1 ? folder.startsWith(expected[i]) : folder.equals(expected[i]))) return false;
        }
        return true;
    }
}
