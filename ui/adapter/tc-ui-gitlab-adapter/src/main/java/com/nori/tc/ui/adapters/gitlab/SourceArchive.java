package com.nori.tc.ui.adapters.gitlab;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.zip.ZipInputStream;

/**
 * 압축본에서 꺼낸 한 커밋의 코드 원문입니다.
 * 코드가 아니거나 비밀이 들 수 있는 이름의 파일은 조회 대상이 아니므로 담지 않습니다.
 *
 * @param commit 원문의 커밋
 * @param files 저장소 안 경로순의 UTF-8 원문입니다. 메모리를 아끼려고 문자열로 바꾸지 않고 듭니다.
 * @param skipped 상한보다 커서 담지 않은 코드 파일 수
 */
record SourceArchive(String commit, SortedMap<String, byte[]> files, int skipped) {
    static final int MAX_FILE_BYTES = 1024 * 1024;
    static final int MAX_CODE_BYTES = 32 * 1024 * 1024;

    private static final Set<String> CODE_EXTENSIONS =
            Set.of("java", "kt", "kts", "ts", "tsx", "js", "py", "sql", "yml", "yaml", "xml", "properties");
    private static final Pattern EXCLUDED_FOLDER = Pattern.compile("(^|/)(\\.claude|docs|build|node_modules|dist)/");
    private static final Pattern RESTRICTED_NAME = Pattern.compile("secret|credential");

    private static final int END_SIGNATURE = 0x06054b50;
    private static final int END_LENGTH = 22;
    private static final int LISTED_SIGNATURE = 0x02014b50;
    private static final int LISTED_LENGTH = 46;
    private static final int UNIX = 3;
    private static final int TYPE_MASK = 0xF000;
    private static final int REGULAR_FILE = 0x8000;

    /** @param alive 기한이 지났으면 예외를 던집니다. 담지 않는 항목도 풀어야 하므로 푸는 동안 계속 부릅니다. */
    static SourceArchive read(final String commit, final byte[] zip, final Runnable alive) {
        try {
            return unpack(commit, zip, alive);
        } catch (IOException | IllegalArgumentException | IndexOutOfBoundsException broken) {
            throw new GitlabReadException(false, "응답 형식 오류: 압축본이 깨졌습니다.", broken);
        }
    }

    private static SourceArchive unpack(final String commit, final byte[] zip, final Runnable alive) throws IOException {
        var special = new HashSet<String>();
        int listed = readList(zip, special);
        var files = new TreeMap<String, byte[]>();
        int entries = 0;
        int skipped = 0;
        int total = 0;
        var buffer = new byte[MAX_FILE_BYTES + 1];
        try (var input = new ZipInputStream(new ByteArrayInputStream(zip), StandardCharsets.UTF_8)) {
            for (var entry = input.getNextEntry(); entry != null; entry = input.getNextEntry()) {
                entries++;
                // 압축본은 저장소 전체를 폴더 하나에 넣어 줍니다.
                String path = entry.getName().substring(entry.getName().indexOf('/') + 1);
                boolean code = !entry.isDirectory() && !special.contains(entry.getName()) && isCode(path);
                int size = 0;
                while (true) {
                    alive.run();
                    // 담지 않는 항목은 같은 자리에 덮어쓰며 넘깁니다.
                    int at = code ? size : 0;
                    int read = input.read(buffer, at, Math.min(8_192, buffer.length - at));
                    if (read < 0) break;
                    if (!code) continue;
                    size += read;
                    if (size > MAX_FILE_BYTES) {
                        code = false;
                        skipped++;
                    }
                }
                if (!code) continue;
                total += size;
                if (total > MAX_CODE_BYTES) throw new GitlabReadException(false, "코드 합계 상한 초과", null);
                files.put(path, Arrays.copyOf(buffer, size));
            }
        }
        if (entries != listed) throw new IOException("압축본의 항목 수가 목차와 다릅니다.");
        return new SourceArchive(commit, Collections.unmodifiableSortedMap(files), skipped);
    }

    /**
     * 압축본 끝의 목차를 읽습니다. 앞에서부터 푸는 것만으로는 뒤가 잘린 것과 항목의 종류를 알 수 없습니다.
     *
     * @param special 심볼릭 링크처럼 내용이 파일의 원문이 아닌 항목의 이름을 담습니다.
     * @return 항목 수
     */
    private static int readList(final byte[] zip, final Set<String> special) throws IOException {
        var bytes = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int end = zip.length - END_LENGTH;
        while (end >= 0 && (bytes.getInt(end) != END_SIGNATURE
                || end + END_LENGTH + Short.toUnsignedInt(bytes.getShort(end + 20)) != zip.length)) end--;
        if (end < 0) throw new IOException("압축본의 목차가 없습니다.");
        int count = 0;
        for (int at = bytes.getInt(end + 16); at < end; count++) {
            if (bytes.getInt(at) != LISTED_SIGNATURE) throw new IOException("압축본의 목차가 올바르지 않습니다.");
            int nameLength = Short.toUnsignedInt(bytes.getShort(at + 28));
            int type = bytes.getInt(at + 38) >>> 16 & TYPE_MASK;
            if (bytes.get(at + 5) == UNIX && type != 0 && type != REGULAR_FILE) {
                special.add(new String(zip, at + LISTED_LENGTH, nameLength, StandardCharsets.UTF_8));
            }
            at += LISTED_LENGTH + nameLength + Short.toUnsignedInt(bytes.getShort(at + 30))
                    + Short.toUnsignedInt(bytes.getShort(at + 32));
        }
        return count;
    }

    private static boolean isCode(final String path) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        return CODE_EXTENSIONS.contains(name.substring(name.lastIndexOf('.') + 1)) && !EXCLUDED_FOLDER.matcher(path).find()
                && !RESTRICTED_NAME.matcher(name.toLowerCase(Locale.ROOT)).find();
    }
}
