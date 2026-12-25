package com.nori.tc.ui.adapters.gitlab;

import com.nori.tc.ui.adapters.gitlab.GitlabClient.Access;
import com.nori.tc.ui.core.ai.source.TcAiCodePort;
import com.nori.tc.ui.core.ai.source.TcAiSourceItem;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.port.db.TcAiPublicTool;
import com.nori.tc.ui.core.port.db.TcAiPublicTool.FileTarget;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 소스 저장소(GitLab)에서 이름의 선언과 쓰인 곳이나 파일의 줄을 코드 조각으로 돌려줍니다. */
public final class GitlabCodeAdapter implements TcAiCodePort, AutoCloseable {
    /** 조각 수 상한 때문에 뒤 순서를 뺐다는 누락 사유입니다. */
    static final String SEARCH_LIMIT = "searchLimit";
    /** 한 줄이 조각 상한보다 길어 싣지 못했다는 누락 사유입니다. */
    static final String LINE_LIMIT = "lineLimit";
    /** 이름에 맞는 파일이 여럿이라 줄 대신 후보만 준다는 누락 사유입니다. */
    static final String AMBIGUOUS_FILE = "ambiguousFile";

    private static final Logger log = LoggerFactory.getLogger(GitlabCodeAdapter.class);
    private static final int MAX_SNIPPETS = 8;
    private static final int MAX_SNIPPET_CODE_POINTS = 1_800;
    /** 응답 한 건이 받는 항목 수입니다. */
    private static final int MAX_PARTS = 100;
    private static final int MAX_CANDIDATES = 20;
    private static final int PARALLEL_READS = 5;
    /** 파일을 이만큼씩 분석하고, 뒤의 파일이 순서를 바꿀 수 있는지 다시 봅니다. */
    private static final int FILES_AT_ONCE = 50;
    /** 읽은 것을 돌려줄 시간입니다. 기한을 넘겨 돌려준 결과는 호출자가 버립니다. */
    private static final Duration RETURN_MARGIN = Duration.ofMillis(500);
    /** 서버 저장소는 src/test, 화면 저장소는 tests에 시험을 둡니다. */
    private static final Pattern TEST_FOLDER = Pattern.compile("(^|/)(src/test|tests)/");

    private final GitlabClient client;
    private final GitlabToken token;
    private final List<GitlabRepository> repositories;
    private final Clock clock;

    /** 토큰 파일을 읽을 수 없거나 토큰 형식이 틀리면 기동을 멈춥니다. */
    public GitlabCodeAdapter(final String baseUrl, final String tokenFile, final List<GitlabProject> projects,
                             final Duration requestTimeout, final Clock clock) {
        if (projects.stream().map(GitlabProject::repository).distinct().count() != projects.size()) {
            throw new IllegalArgumentException("tc.ui.ai.gitlab.projects[].repository 가 겹칩니다.");
        }
        this.token = new GitlabToken(tokenFile);
        this.token.read();
        this.client = new GitlabClient(baseUrl, requestTimeout, clock);
        this.repositories = projects.stream().map(project -> new GitlabRepository(project, client, clock)).toList();
        this.clock = clock;
    }

    @Override
    public TcAiSourceResult<Snippet> search(final String symbol, final Instant deadline) {
        return within(deadline, (access, pool) -> new Search(CodeSymbol.parse(symbol), access, pool).run());
    }

    @Override
    public TcAiSourceResult<FilePart> read(final String file, final Instant deadline) {
        var target = TcAiPublicTool.file(file);
        return within(deadline, (access, pool) -> readFile(target, access, pool));
    }

    @FunctionalInterface
    private interface Work<T extends TcAiSourceItem> {
        TcAiSourceResult<T> run(Access access, ExecutorService pool) throws InterruptedException;
    }

    private <T extends TcAiSourceItem> TcAiSourceResult<T> within(final Instant deadline, final Work<T> work) {
        Instant now = clock.instant();
        if (!now.isBefore(deadline)) return empty(Status.TIMEOUT);
        final String current;
        try {
            current = token.read();
        } catch (IllegalStateException unusable) {
            log.error("AI_CODE_TOKEN_UNUSABLE. reason={}", unusable.getMessage());
            return empty(Status.SOURCE_UNAVAILABLE);
        }
        Duration tenth = Duration.between(now, deadline).dividedBy(10);
        var access = new Access(current, deadline.minus(tenth.compareTo(RETURN_MARGIN) < 0 ? tenth : RETURN_MARGIN));
        try (var pool = Executors.newFixedThreadPool(PARALLEL_READS, Thread.ofVirtual().factory())) {
            return work.run(access, pool);
        } catch (GitlabReadException late) {
            return empty(Status.TIMEOUT);
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            return empty(Status.TIMEOUT);
        }
    }

    @Override
    public void close() {
        client.close();
    }

    private static <T extends TcAiSourceItem> TcAiSourceResult<T> empty(final Status status) {
        return new TcAiSourceResult<>(status, List.of(), List.of(), List.of());
    }

    /** 저장소들의 원문입니다. 얻지 못한 저장소는 이유를 담습니다. */
    private static List<RepositoryRead> readAll(final List<GitlabRepository> repositories, final Access access,
                                                final ExecutorService pool) throws InterruptedException {
        var reads = new ArrayList<RepositoryRead>();
        for (var repository : repositories) reads.add(new RepositoryRead(repository, reads.size()));
        each(pool, reads, read -> {
            try {
                read.archive = read.repository.current(access);
            } catch (GitlabReadException failed) {
                log.warn("AI_CODE_READ_FAILED. repository={}, reason={}", read.repository.name(), failed.getMessage());
                read.failure = failed;
            }
        });
        return reads;
    }

    /** 원문을 하나도 얻지 못한 결과입니다. */
    private static <T extends TcAiSourceItem> TcAiSourceResult<T> unread(final List<RepositoryRead> reads) {
        return empty(reads.stream().allMatch(read -> read.failure.deadline()) ? Status.TIMEOUT : Status.SOURCE_UNAVAILABLE);
    }

    private TcAiSourceResult<FilePart> readFile(final FileTarget target, final Access access, final ExecutorService pool)
            throws InterruptedException {
        var named = repositories.stream().filter(repository -> target.repository() == null || repository.name().equals(target.repository())).toList();
        // 등록하지 않은 저장소는 읽을 수 없으므로 파일이 없다고 확정하지 않습니다.
        if (named.isEmpty()) return new TcAiSourceResult<>(Status.PARTIAL, List.of(), List.of(target.repository()), List.of());
        var reads = readAll(named, access, pool);
        if (reads.stream().allMatch(read -> read.failure != null)) return unread(reads);
        var reasons = new LinkedHashSet<String>();
        reads.stream().filter(read -> read.failure != null).forEach(read -> reasons.add(read.repository.name()));
        var files = matching(target, reads);
        var parts = new ArrayList<FilePart>();
        if (files.size() > 1) {
            reasons.add(AMBIGUOUS_FILE);
            if (files.size() > MAX_CANDIDATES) reasons.add(TcAiSourceResult.ITEM_LIMIT);
            files.stream().limit(MAX_CANDIDATES).map(file -> whole(file, file.source().lineCount())).forEach(parts::add);
        } else if (!files.isEmpty()) {
            addLines(parts, reasons, target, files.getFirst());
        }
        // 파일을 끝까지 읽고 요청한 줄이 없음을 확인했으면 0건으로 확정합니다.
        boolean certain = reasons.isEmpty() || parts.isEmpty() && reasons.equals(Set.of(TcAiSourceResult.LINE_RANGE));
        var status = !certain ? Status.PARTIAL : parts.isEmpty() ? Status.EMPTY : Status.SUCCESS;
        return new TcAiSourceResult<>(status, parts, List.copyOf(reasons), List.of());
    }

    /** 이름에 맞는 파일입니다. 시험이 아닌 파일이 있으면 시험 파일은 뺍니다. */
    private static List<Candidate> matching(final FileTarget target, final List<RepositoryRead> reads) {
        var files = reads.stream().filter(read -> read.archive != null).flatMap(read -> read.archive.files().keySet().stream()
                .filter(path -> path.equals(target.path()) || path.endsWith("/" + target.path())).map(path -> new Candidate(read, path))).toList();
        // 저장소와 전체 경로를 다 말했으면 그 파일입니다. 그러지 않으면 맨 위 폴더의 파일은 고를 방법이 없습니다.
        var exact = files.stream().filter(file -> target.repository() != null && file.path().equals(target.path())).toList();
        if (!exact.isEmpty()) return exact;
        var main = files.stream().filter(file -> !isTest(file)).toList();
        return main.isEmpty() ? files : main;
    }

    /** 요청한 줄을 파일 순서대로, 조각 상한을 넘지 않게 줄 경계에서 나누어 담습니다. */
    private static void addLines(final List<FilePart> parts, final Set<String> reasons, final FileTarget target, final Candidate file) {
        var source = file.source();
        int total = source.lineCount();
        if (target.startLine() == null && total == 0) {
            parts.add(whole(file, 0));
            return;
        }
        if (target.endLine() != null && target.endLine() > total) reasons.add(TcAiSourceResult.LINE_RANGE);
        int end = target.endLine() == null ? total : Math.min(target.endLine(), total);
        int next = target.startLine() == null ? 1 : target.startLine();
        while (next <= end) {
            int size = length(source.line(next - 1));
            if (size > MAX_SNIPPET_CODE_POINTS) {
                reasons.add(LINE_LIMIT);
                next++;
                continue;
            }
            if (parts.size() == MAX_PARTS) {
                reasons.add(TcAiSourceResult.ITEM_LIMIT);
                return;
            }
            int last = next;
            while (last < end && size + 1 + length(source.line(last)) <= MAX_SNIPPET_CODE_POINTS) size += 1 + length(source.line(last++));
            parts.add(new FilePart(file.ref() + ":" + next, file.repository(), file.path(), file.commit(), total, next, last,
                    text(source, next - 1, last - 1)));
            next = last + 1;
        }
    }

    private static FilePart whole(final Candidate file, final int totalLines) {
        return new FilePart(file.ref(), file.repository(), file.path(), file.commit(), totalLines, null, null, null);
    }

    private static boolean isTest(final Candidate file) {
        return TEST_FOLDER.matcher(file.path()).find();
    }

    private static <T> void each(final ExecutorService pool, final List<T> targets, final Step<T> step) throws InterruptedException {
        var tasks = targets.stream().map(target -> (Callable<Void>) () -> {
            step.run(target);
            return null;
        }).toList();
        for (var task : pool.invokeAll(tasks)) {
            try { task.get(); }
            catch (ExecutionException failed) { throw new IllegalStateException("소스 코드를 읽는 중 오류가 발생했습니다.", failed.getCause()); }
        }
    }

    /** 저장소 하나의 원문이나, 원문을 얻지 못한 이유입니다. */
    private static final class RepositoryRead {
        private final GitlabRepository repository;
        private final int order;
        private SourceArchive archive;
        private GitlabReadException failure;

        private RepositoryRead(final GitlabRepository repository, final int order) {
            this.repository = repository;
            this.order = order;
        }
    }

    private record Candidate(RepositoryRead read, String path) {
        private byte[] content() {
            return read.archive.files().get(path);
        }

        private SourceFile source() {
            return new SourceFile(path, new String(content(), StandardCharsets.UTF_8));
        }

        private String repository() {
            return read.repository.name();
        }

        private String commit() {
            return read.archive.commit();
        }

        private String ref() {
            return "code:" + repository() + ":" + commit().substring(0, 12) + ":" + sha256(path).substring(0, 16);
        }
    }

    /** 줄 번호는 0부터이며 끝을 포함합니다. */
    private record Piece(Candidate file, int rank, int start, int end, String text) {}

    private static final Comparator<Piece> SHOW_ORDER = Comparator.comparingInt(Piece::rank)
            .thenComparingInt(piece -> piece.file().read().order).thenComparing(piece -> piece.file().path())
            .thenComparingInt(Piece::start);

    /** 검색 한 번의 상태입니다. */
    private final class Search {
        private final CodeSymbol symbol;
        /** 파일에 모두 들어 있어야 하는 이름들의 UTF-8 글자입니다. */
        private final List<byte[]> names;
        private final Access access;
        private final ExecutorService pool;
        private final Set<String> limits = Collections.synchronizedSet(new LinkedHashSet<>());

        private Search(final CodeSymbol symbol, final Access access, final ExecutorService pool) {
            this.symbol = symbol;
            this.names = Stream.concat(symbol.types().stream(), Stream.ofNullable(symbol.member()))
                    .map(name -> name.getBytes(StandardCharsets.UTF_8)).toList();
            this.access = access;
            this.pool = pool;
        }

        private TcAiSourceResult<Snippet> run() throws InterruptedException {
            var reads = readAll(repositories, access, pool);
            // 저장소 순서와 경로순이므로 순위가 같으면 앞의 파일이 먼저입니다.
            var candidates = reads.stream().filter(read -> read.archive != null).flatMap(read -> read.archive.files().keySet().stream()
                    .map(path -> new Candidate(read, path))).filter(this::mayHold).toList();
            var pieces = analyze(candidates.stream().filter(file -> !isTest(file)).toList());
            if (pieces.isEmpty()) pieces = analyze(candidates.stream().filter(GitlabCodeAdapter::isTest).toList());
            return result(reads, pieces);
        }

        /** 이름이 글자 그대로 들어 있지 않은 파일은 분석하지 않습니다. */
        private boolean mayHold(final Candidate file) {
            if (!symbol.inPackage(file.path())) return false;
            if (!symbol.insideType() && SourceFile.baseName(file.path()).equals(symbol.name())) return true;
            return names.stream().allMatch(name -> contains(file.content(), name));
        }

        /** 앞선 파일부터 분석하고, 남은 파일이 순서를 바꿀 수 없으면 멈춥니다. 남긴 조각이 상한보다 많으면 더 있는 것입니다. */
        private List<Piece> analyze(final List<Candidate> files) throws InterruptedException {
            List<Piece> kept = List.of();
            for (int next = 0; next < files.size(); next += FILES_AT_ONCE) {
                // 뒤의 파일은 지금 남은 마지막 조각보다 순위가 나아야 앞설 수 있습니다.
                int worst = kept.size() > MAX_SNIPPETS ? kept.getLast().rank() - 1 : SourceFile.OTHER_USE;
                if (worst < SourceFile.DECLARATION) break;
                if (!clock.instant().isBefore(access.deadline())) throw new GitlabReadException(true, "기한이 지났습니다.", null);
                var pieces = Collections.synchronizedList(new ArrayList<>(kept));
                each(pool, files.subList(next, Math.min(files.size(), next + FILES_AT_ONCE)), file -> pieces.addAll(pieces(file, worst)));
                kept = pieces.stream().sorted(SHOW_ORDER).limit(MAX_SNIPPETS + 1).toList();
            }
            return kept;
        }

        private List<Piece> pieces(final Candidate file, final int worst) {
            var source = file.source();
            var pieces = new ArrayList<Piece>();
            for (var found : source.find(symbol, worst)) add(pieces, file, source, found);
            return pieces;
        }

        /** 이미 담은 조각과 겹치지 않게 담습니다. 겹치던 조각과 합쳐도 상한 안이면 하나로 합칩니다. */
        private void add(final List<Piece> pieces, final Candidate file, final SourceFile source, final SourceFile.Found found) {
            int start = found.start();
            int end = found.end();
            Piece holder = null;
            var touching = new ArrayList<Piece>();
            for (var piece : pieces) {
                if (piece.end() < start || piece.start() > end) continue;
                if (piece.start() <= found.line() && found.line() <= piece.end()) {
                    holder = piece;
                    continue;
                }
                touching.add(piece);
                if (piece.end() < found.line()) start = Math.max(start, piece.end() + 1);
                else end = Math.min(end, piece.start() - 1);
            }
            if (holder != null) {
                int first = Math.min(start, holder.start());
                int last = Math.max(end, holder.end());
                String joined = text(source, first, last);
                if (length(joined) > MAX_SNIPPET_CODE_POINTS) return;
                pieces.remove(holder);
                pieces.add(new Piece(file, holder.rank(), first, last, joined));
                return;
            }
            var piece = fit(file, source, found, start, end);
            if (piece == null) {
                limits.add(LINE_LIMIT);
                return;
            }
            for (var other : touching) {
                if (other.end() + 1 != piece.start() && piece.end() + 1 != other.start()) continue;
                int first = Math.min(other.start(), piece.start());
                int last = Math.max(other.end(), piece.end());
                String joined = text(source, first, last);
                if (length(joined) > MAX_SNIPPET_CODE_POINTS) continue;
                pieces.remove(other);
                piece = new Piece(file, Math.min(other.rank(), piece.rank()), first, last, joined);
            }
            pieces.add(piece);
        }

        /** 상한을 넘는 블록은 찾은 줄이 들어가도록 줄 단위로 줄입니다. 찾은 줄 하나가 상한을 넘으면 null입니다. */
        private Piece fit(final Candidate file, final SourceFile source, final SourceFile.Found found, final int start, final int end) {
            int line = found.line();
            int first = start;
            int last = Math.min(end, line + 5);
            if (length(text(source, first, last)) > MAX_SNIPPET_CODE_POINTS) {
                first = line;
                last = line;
            }
            int size = length(text(source, first, last));
            if (size > MAX_SNIPPET_CODE_POINTS) return null;
            for (boolean grown = true; grown; ) {
                grown = false;
                if (last < end && size + 1 + length(source.line(last + 1)) <= MAX_SNIPPET_CODE_POINTS) {
                    size += 1 + length(source.line(++last));
                    grown = true;
                }
                if (first > start && size + 1 + length(source.line(first - 1)) <= MAX_SNIPPET_CODE_POINTS) {
                    size += 1 + length(source.line(--first));
                    grown = true;
                }
            }
            return new Piece(file, found.rank(), first, last, text(source, first, last));
        }

        private TcAiSourceResult<Snippet> result(final List<RepositoryRead> reads, final List<Piece> pieces) {
            var failed = reads.stream().filter(read -> read.failure != null).toList();
            if (pieces.isEmpty() && failed.size() == reads.size()) return unread(reads);
            var reasons = new LinkedHashSet<String>();
            failed.forEach(read -> reasons.add(read.repository.name()));
            if (pieces.size() > MAX_SNIPPETS) reasons.add(SEARCH_LIMIT);
            reasons.addAll(limits);
            var snippets = pieces.stream().limit(MAX_SNIPPETS).map(this::snippet).toList();
            var status = !reasons.isEmpty() ? Status.PARTIAL : snippets.isEmpty() ? Status.EMPTY : Status.SUCCESS;
            return new TcAiSourceResult<>(status, snippets, List.copyOf(reasons), List.of());
        }

        private Snippet snippet(final Piece piece) {
            var file = piece.file();
            return new Snippet(file.ref() + ":" + (piece.start() + 1), file.repository(), file.path(), file.commit(),
                    piece.start() + 1, piece.end() + 1, piece.text());
        }
    }

    @FunctionalInterface
    private interface Step<T> {
        void run(T target) throws InterruptedException;
    }

    private static boolean contains(final byte[] content, final byte[] name) {
        for (int at = 0; at <= content.length - name.length; at++) {
            if (content[at] == name[0] && Arrays.equals(content, at, at + name.length, name, 0, name.length)) return true;
        }
        return false;
    }

    private static String text(final SourceFile source, final int first, final int last) {
        var lines = new String[last - first + 1];
        Arrays.setAll(lines, index -> source.line(first + index));
        return String.join("\n", lines);
    }

    private static int length(final String text) {
        return text.codePointCount(0, text.length());
    }

    private static String sha256(final String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256을 쓸 수 없습니다.", impossible);
        }
    }
}
