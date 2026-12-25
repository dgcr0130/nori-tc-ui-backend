package com.nori.tc.ui.adapters.gitlab;

import com.nori.tc.ui.core.ai.source.TcAiCodePort.FilePart;
import com.nori.tc.ui.core.ai.source.TcAiCodePort.Snippet;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 가짜 소스 저장소에 실제 HTTP로 붙어 밖에서 보이는 결과를 확인합니다. */
class GitlabCodeAdapterTest {
    private static final String MAIN = "app/src/main/java/com/nori/demo/";
    private static final String SESSION = """
            package com.nori.demo;

            import java.util.Map;

            /**
             * 세션을 관리합니다.
             */
            @Component({"a", "b"})
            public class Session {
                private static final Logger log = LoggerFactory.getLogger(Session.class);
                private final Map<String, String> peers = Map.of("}", "{");

                public Session() {
                }

                /** 세션을 엽니다. */
                @Override
                public Map<String, String> open(final String id) throws IOException {
                    // 닫는 괄호 } 는 주석입니다.
                    if (id.isEmpty()) {
                        log.warn("GW_SESSION_REJECTED. id={} }", id);
                        char quote = '"';
                    }
                    /* } */
                    return peers;
                }

                void close() {
                    open("x");
                }

                static final class Timer {
                    void open() {
                        tick();
                    }
                }
            }
            """;

    @TempDir
    Path folder;
    private FakeGitlab gitlab;
    private Path tokenFile;
    private GitlabCodeAdapter adapter;

    @BeforeEach
    void start() throws IOException {
        gitlab = new FakeGitlab();
        tokenFile = folder.resolve("token");
        Files.writeString(tokenFile, FakeGitlab.TOKEN + "\r\n");
        adapter = adapter(Duration.ofSeconds(5), new GitlabProject("repo-a", "28", "main"), new GitlabProject("repo-b", "31", "main"));
        gitlab.add("28", MAIN + "Session.java", SESSION);
        gitlab.add("31", "README.md", "비어 있음");
    }

    @AfterEach
    void stop() {
        adapter.close();
        gitlab.close();
    }

    private GitlabCodeAdapter adapter(Duration requestTimeout, GitlabProject... projects) {
        return new GitlabCodeAdapter(gitlab.url() + "/", tokenFile.toString(), List.of(projects), requestTimeout, Clock.systemUTC());
    }

    private TcAiSourceResult<Snippet> search(String symbol) {
        return adapter.search(symbol, Instant.now().plusSeconds(30));
    }

    private static List<String> places(TcAiSourceResult<Snippet> result) {
        return result.items().stream().map(item -> item.path().replaceAll(".*/", "") + ":" + item.startLine() + "-" + item.endLine()).toList();
    }

    /** 조각은 언제나 그 커밋의 파일에서 줄 번호가 가리키는 줄 그대로입니다. */
    private static void assertSameLines(Snippet snippet, String file) {
        var lines = file.lines().toList().subList(snippet.startLine() - 1, snippet.endLine());
        assertThat(snippet.snippet()).isEqualTo(String.join("\n", lines));
        assertThat(snippet.snippet().codePointCount(0, snippet.snippet().length())).isLessThanOrEqualTo(1_800);
    }

    // ---- 선언과 블록

    @Test
    void classIsShownFromItsCommentToItsFields() {
        var result = search("Session");
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(places(result)).containsExactly("Session.java:5-11");
        var snippet = result.items().getFirst();
        assertSameLines(snippet, SESSION);
        assertThat(snippet.snippet()).startsWith("/**\n * 세션을 관리합니다.").endsWith("Map.of(\"}\", \"{\");");
        assertThat(snippet.repository()).isEqualTo("repo-a");
        assertThat(snippet.commit()).isEqualTo(FakeGitlab.commit("28"));
        assertThat(snippet.ref()).matches("code:repo-a:" + FakeGitlab.commit("28").substring(0, 12) + ":[0-9a-f]{16}:5");
        assertThat(search("Session").items()).isEqualTo(result.items());
    }

    /** 문자열·문자·주석 안의 중괄호에 속지 않고, 안쪽 클래스의 같은 이름은 고르지 않습니다. */
    @ParameterizedTest
    @CsvSource({"Session.open, 16-26", "Session.close, 28-30", "com.nori.demo.Session.open, 16-26", "c.n.demo.Session.open, 16-26",
            "Session$Timer.open, 33-35", "Session.Timer.open, 33-35", "Session$1.close, 28-30", "Session.lambda$open$0, 16-26",
            "Session$$SpringCGLIB$$0.close, 28-30", "com.nori.demo.Session$Timer, 32-32"})
    void methodIsShownWhole(String symbol, String lines) {
        var result = search(symbol);
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(places(result)).containsExactly("Session.java:" + lines);
        assertSameLines(result.items().getFirst(), SESSION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Session.missing", "com.nori.other.Session", "com.nori.other.Session.open", "demo.nori.Session", "Session$Missing.open"})
    void nameThatDoesNotFitTheClassOrPackageIsNotFound(String symbol) {
        assertThat(search(symbol)).isEqualTo(new TcAiSourceResult<Snippet>(Status.EMPTY, List.of(), List.of(), List.of()));
    }

    @Test
    void sameClassNameInAnotherPackageIsLeftOut() {
        gitlab.add("31", "src/main/java/org/other/Session.java", "package org.other;\nclass Session {\n    int a;\n}\n");
        assertThat(search("Session").items()).hasSize(2);
        assertThat(search("org.other.Session").items()).extracting(Snippet::repository).containsExactly("repo-b");
    }

    @Test
    void eventCodeIsShownWithTheMethodThatLogsIt() {
        var result = search("GW_SESSION_REJECTED");
        assertThat(places(result)).containsExactly("Session.java:16-26");
        assertThat(result.items().getFirst().snippet()).contains("GW_SESSION_REJECTED. id={}");
    }

    @Test
    void commentApartFromTheNextMethodIsShownWithSurroundingLines() {
        gitlab.add("28", MAIN + "Apart.java", "class Apart {\n    // Peer 구역\n" + "\n".repeat(30) + "    void a() {\n    }\n}\n");
        assertThat(places(search("Peer"))).containsExactly("Apart.java:1-27");
    }

    @Test
    void declarationsComeBeforeTextsAndOtherUses() {
        gitlab.add("28", MAIN + "A.java", "class A {\n    void a() {\n        Peer.call();\n    }\n}\n");
        gitlab.add("28", MAIN + "B.java", "class B {\n    void b() {\n        log.info(\"Peer 시작\");\n    }\n}\n");
        gitlab.add("31", "src/main/java/x/C.java", "class C {\n    int z;\n}\nrecord Peer(int port) {\n}\n");
        assertThat(places(search("Peer"))).containsExactly("C.java:4-5", "B.java:2-4", "A.java:2-4");
    }

    @Test
    void enumConstantsAndInterfaceMethodsAreShown() {
        String kind = "package x;\n\nenum Kind {\n    ONE(\"a\") { int v() { return 1; } },\n    TWO(\"b\");\n\n    final String name;\n\n    int v() {\n        return 2;\n    }\n}\n";
        String port = "package x;\n\ninterface Port {\n    /** 읽습니다. */\n    int read(String id) throws IOException;\n\n    default int zero() {\n        return 0;\n    }\n}\n";
        gitlab.add("28", MAIN + "Kind.java", kind);
        gitlab.add("28", MAIN + "Port.java", port);
        assertThat(places(search("Kind"))).containsExactly("Kind.java:3-7");
        assertThat(places(search("Port"))).containsExactly("Port.java:3-10");
        assertThat(places(search("Port.read"))).containsExactly("Port.java:4-5");
        assertThat(search("Kind.TWO").items().getFirst().snippet()).contains("TWO(\"b\");");
    }

    /** 세미콜론이 없는 화면 코드도 함수 단위로 자릅니다. */
    @Test
    void scriptFunctionsEndWithoutSemicolons() {
        String view = """
                import { useState } from 'react'
                import {
                  loadPeers,
                } from './api'

                /** 목록 화면입니다. */
                export const PeerList = ({ id }: Props) => {
                  const [open, setOpen] = useState(`${id ? `{${id}` : '}'}`)
                  const reload = async () => {
                    await loadPeers(id.replace(/["'{]/g, ''))
                  }
                  return <p onClick={() => setOpen(true)}>Don't {open}</p>
                }

                export type PeerKind =
                  | 'a'
                  | 'b'

                export function toLabel(kind: PeerKind): string {
                  return kind
                }
                """;
        gitlab.add("31", "src/PeerView.tsx", view);
        assertThat(places(search("PeerList"))).containsExactly("PeerView.tsx:6-13");
        assertThat(places(search("PeerKind"))).containsExactly("PeerView.tsx:15-17", "PeerView.tsx:19-21");
        assertThat(places(search("toLabel"))).containsExactly("PeerView.tsx:19-21");
        assertThat(places(search("loadPeers"))).containsExactly("PeerView.tsx:9-11");
    }

    @Test
    void objectReturnTypeIsNotTheFunctionBody() {
        gitlab.add("31", "src/group.ts", "export function groupPeers(\n  items: Item[],\n): {\n  peers: PeerGroup[]\n} {\n  const rows = collect(items)\n  return { peers: rows }\n}\n\nexport const after = 1\n");
        for (String symbol : List.of("groupPeers", "collect", "PeerGroup", "Item")) {
            assertThat(places(search(symbol))).as(symbol).containsExactly("group.ts:1-8");
        }
    }

    @Test
    void pythonBlocksFollowIndentation() {
        gitlab.add("31", "tool/run.py", "import os\n\n\n# 실행기\nclass Runner:\n    limit = 3\n\n    def start(\n        self,\n    ):\n        # {\n        if os:\n            go()\n\n        return 1\n\n    def stop(self):\n        pass\n");
        assertThat(places(search("Runner"))).containsExactly("run.py:4-7");
        assertThat(places(search("Runner.start"))).containsExactly("run.py:8-15");
        assertThat(places(search("go"))).containsExactly("run.py:8-15");
        assertThat(places(search("stop"))).containsExactly("run.py:17-18");
    }

    @Test
    void settingKeyOutsideAnyMethodIsShownWithSurroundingLines() {
        var lines = new StringBuilder();
        for (int i = 1; i <= 100; i++) lines.append(i == 50 ? "tc.demo.retention-hours=3\n" : "k" + i + "=v\n");
        gitlab.add("31", "src/main/resources/application.properties", lines + "tc.demo.retention-hours-max=9\n");
        assertThat(places(search("tc.demo.retention-hours"))).containsExactly("application.properties:35-75");
    }

    // ---- 제외

    @Test
    void filesThatAreNotCodeAreIgnored() {
        for (String path : List.of("docs/a.java", "x/docs/a.java", ".claude/specs/a.md", ".claude/a.yml", "build/A.java", "ui/node_modules/a.js",
                "dist/a.js", "a.md", "gradle.lock", "prod.env", "server.pem", "server.key")) {
            gitlab.add("31", path, "GW_ONLY_IN_DOCS\n");
        }
        assertThat(search("GW_ONLY_IN_DOCS").status()).isEqualTo(Status.EMPTY);
    }

    /** 비밀이 들 수 있는 이름과 링크는 조회 대상이 아닙니다. */
    @Test
    void secretNamesAndLinksAreNotSearched() {
        gitlab.add("31", "src/main/java/x/ClientSecretLoader.java", "class ClientSecretLoader {\n    String GW_HIDDEN;\n}\n");
        gitlab.add("31", "deploy/db-credentials.yml", "GW_HIDDEN: fake\n");
        gitlab.link("31", "src/main/java/x/Linked.java", "../GW_HIDDEN/Linked.java");
        assertThat(search("GW_HIDDEN").status()).isEqualTo(Status.EMPTY);
        assertThat(search("Linked").status()).isEqualTo(Status.EMPTY);
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
    }

    @Test
    void importsAloneAreNotAUse() {
        gitlab.add("28", MAIN + "User.java", "package com.nori.demo;\n\nimport x.Peer;\nimport static x.Peer.of;\n\nclass User {\n}\n");
        gitlab.add("31", "src/user.ts", "import {\n  Peer,\n} from './peer'\n\nexport const user = 1\n");
        assertThat(search("Peer").status()).isEqualTo(Status.EMPTY);
    }

    @Test
    void longerNamesAreNotTheSameName() {
        gitlab.add("28", MAIN + "Peers.java", "class Peers {\n    PeerId id;\n    peer other;\n}\n");
        assertThat(search("Peer").status()).isEqualTo(Status.EMPTY);
    }

    @Test
    void testSourcesAreUsedOnlyWhenMainHasNothing() {
        gitlab.add("28", "app/src/test/java/com/nori/demo/SessionTest.java", "class SessionTest {\n    void run() {\n        new Session().onlyHere();\n    }\n}\n");
        assertThat(places(search("Session"))).containsExactly("Session.java:5-11");
        assertThat(places(search("onlyHere"))).containsExactly("SessionTest.java:2-4");
        gitlab.add("31", "tests/unit/peer.test.ts", "const Session = 1\nconst onlyInScriptTest = 2\n");
        gitlab.push("31", "d".repeat(40));
        assertThat(places(search("Session"))).containsExactly("Session.java:5-11");
        assertThat(places(search("onlyInScriptTest"))).containsExactly("peer.test.ts:2-2");
    }

    // ---- 합치기와 상한

    @Test
    void overlappingSnippetsAreJoined() {
        var lines = new StringBuilder();
        for (int i = 1; i <= 90; i++) lines.append(i == 20 || i == 40 || i == 88 ? "a: GW_YAML\n" : "k" + i + ": v\n");
        gitlab.add("31", "deploy/values.yaml", lines.toString());
        var result = search("GW_YAML");
        assertThat(places(result)).containsExactly("values.yaml:5-65", "values.yaml:73-90");
        assertThat(result.items()).allSatisfy(item -> assertSameLines(item, lines.toString()));
    }

    @Test
    void piecesThatWouldExceedTheLimitTogetherStaySeparateWithoutSharedLines() {
        var lines = new StringBuilder();
        for (int i = 1; i <= 90; i++) lines.append(i == 20 || i == 45 ? "a: GW_YAML\n" : "k" + i + ": " + "가".repeat(40) + "\n");
        gitlab.add("31", "deploy/values.yaml", lines.toString());
        var items = search("GW_YAML").items();
        assertThat(items).hasSize(2).allSatisfy(item -> assertSameLines(item, lines.toString()));
        assertThat(items).allMatch(item -> item.snippet().contains("GW_YAML"));
        assertThat(items.get(1).startLine()).isGreaterThan(items.get(0).endLine());
    }

    /** 줄바꿈 방식과 파일 앞 표식은 조각과 줄 번호에 섞이지 않습니다. */
    @Test
    void windowsLineEndsAndByteOrderMarkAreRemoved() {
        gitlab.add("31", "src/main/java/x/Crlf.java", "\uFEFFclass Crlf {\r\n    int a;\r\n}\r\n");
        assertThat(search("Crlf").items()).extracting(Snippet::snippet).containsExactly("class Crlf {\n    int a;\n}");
    }

    /** 앞쪽의 긴 한글 주석 때문에 선언이나 찾은 줄이 잘려 나가지 않습니다. */
    @Test
    void longBlocksAreCutBetweenLinesAndKeepTheFoundLine() {
        String comment = "    // " + "한글 주석입니다 😀 ".repeat(6) + "\n";
        String file = "class Long {\n" + comment.repeat(40) + "    void run() {\n" + comment.repeat(60) + "        log.info(\"GW_LATE\");\n"
                + comment.repeat(60) + "    }\n}\n";
        gitlab.add("28", MAIN + "Long.java", file);
        for (var search : List.of(List.of("Long.run", "void run() {"), List.of("GW_LATE", "GW_LATE"))) {
            var result = search(search.getFirst());
            assertThat(result.items()).hasSize(1);
            assertSameLines(result.items().getFirst(), file);
            assertThat(result.items().getFirst().snippet()).contains(search.getLast());
        }
    }

    @Test
    void lineLongerThanASnippetIsReportedInsteadOfBeingCut() {
        gitlab.add("31", "web/min.js", "x('GW_WIDE" + " ".repeat(2_000) + "')\n");
        var result = search("GW_WIDE");
        assertThat(result.items()).isEmpty();
        assertThat(result.missingReasons()).containsExactly("lineLimit");
    }

    @Test
    void onlyEightAreReturnedInAStableOrderAndTheRestIsReported() {
        for (int i = 10; i < 30; i++) gitlab.add(i % 2 == 0 ? "28" : "31", "src/main/java/x/U" + i + ".java", "class U" + i + " {\n    void a() {\n        many();\n    }\n}\n");
        var result = search("many");
        assertThat(result.status()).isEqualTo(Status.PARTIAL);
        assertThat(result.missingReasons()).containsExactly("searchLimit");
        assertThat(result.items()).extracting(Snippet::path).containsExactly("src/main/java/x/U10.java", "src/main/java/x/U12.java",
                "src/main/java/x/U14.java", "src/main/java/x/U16.java", "src/main/java/x/U18.java", "src/main/java/x/U20.java",
                "src/main/java/x/U22.java", "src/main/java/x/U24.java");
        assertThat(search("many").items()).isEqualTo(result.items());
    }

    @Test
    void exactlyEightIsComplete() {
        for (int i = 1; i <= 8; i++) gitlab.add("31", "src/main/java/x/U" + i + ".java", "class U" + i + " {\n    void a() {\n        many();\n    }\n}\n");
        var result = search("many");
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(result.items()).hasSize(8);
    }

    /** 쓰인 곳이 앞에 아무리 많아도 뒤에 있는 선언과 문자열이 먼저 나옵니다. */
    @Test
    void betterRankInALaterFileStillComesFirst() {
        for (int i = 100; i < 350; i++) gitlab.add("28", "src/main/java/a/U" + i + ".java", "class U" + i + " {\n    void a() {\n        Wanted.call();\n    }\n}\n");
        gitlab.add("28", "src/main/java/y/Text.java", "class Text {\n    void a() {\n        log.info(\"Wanted 시작\");\n    }\n}\n");
        gitlab.add("31", "src/main/java/z/Holder.java", "class Holder {\n}\nclass Wanted {\n}\n");
        var result = search("Wanted");
        assertThat(places(result)).startsWith("Holder.java:3-4", "Text.java:2-4", "U100.java:2-4").endsWith("U105.java:2-4").hasSize(8);
        assertThat(result.missingReasons()).containsExactly("searchLimit");
    }

    /** 거의 모든 파일에 있는 말도 제때 끝나고 순서가 늘 같습니다. */
    @ParameterizedTest
    @ValueSource(strings = {"private", "return", "class", "String"})
    void commonWordsFinishInTimeInAStableOrder(String word) {
        for (int i = 1000; i < 4000; i++) {
            gitlab.add(i % 2 == 0 ? "28" : "31", "src/main/java/a/P" + i + ".java", "class P" + i + " {\n"
                    + "    private String a(String b) {\n        return b + \"}\";\n    }\n".repeat(30) + "}\n");
        }
        search("warmUp");
        Instant began = Instant.now();
        var result = adapter.search(word, began.plusSeconds(10));
        assertThat(result.status()).isEqualTo(Status.PARTIAL);
        assertThat(result.missingReasons()).containsExactly("searchLimit");
        assertThat(result.items()).hasSize(8).isEqualTo(search(word).items());
        assertThat(result.items().getFirst().path()).endsWith("Session.java");
    }

    // ---- 파일 읽기

    @ParameterizedTest
    @ValueSource(strings = {MAIN + "Session.java", "Session.java", "demo/Session.java", "repo-a:Session.java", "repo-a:" + MAIN + "Session.java"})
    void wholeFileIsReadByPathOrName(String file) {
        var result = read(file);
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(result.items()).hasSize(1);
        var part = result.items().getFirst();
        assertThat(part.snippet()).isEqualTo(SESSION.stripTrailing());
        assertThat(List.of(part.repository(), part.path(), part.commit(), part.startLine(), part.endLine(), part.totalLines()))
                .isEqualTo(List.of("repo-a", MAIN + "Session.java", FakeGitlab.commit("28"), 1, 37, 37));
        assertThat(part.ref()).matches("code:repo-a:" + FakeGitlab.commit("28").substring(0, 12) + ":[0-9a-f]{16}:1");
    }

    @Test
    void onlyTheRequestedLinesAreRead() {
        assertThat(read("Session.java#L9").items()).extracting(FilePart::snippet).containsExactly("public class Session {");
        var range = read("Session.java#L9-L11");
        assertThat(range.status()).isEqualTo(Status.SUCCESS);
        assertThat(range.items()).singleElement().satisfies(part -> {
            assertThat(part.snippet()).isEqualTo(String.join("\n", SESSION.lines().toList().subList(8, 11)));
            assertThat(List.of(part.startLine(), part.endLine(), part.totalLines())).containsExactly(9, 11, 37);
        });
        // 빈 줄도 파일의 줄입니다.
        assertThat(read("Session.java#L2").items()).extracting(FilePart::snippet).containsExactly("");
    }

    @Test
    void linesBeyondTheFileAreReported() {
        var tail = read("Session.java#L37-L99");
        assertThat(tail.status()).isEqualTo(Status.PARTIAL);
        assertThat(tail.missingReasons()).containsExactly("lineRange");
        assertThat(tail.items()).extracting(FilePart::snippet).containsExactly("}");
        for (String lines : List.of("#L38", "#L38-L40", "#L99999999999")) {
            var beyond = read("Session.java" + lines);
            assertThat(beyond.status()).isEqualTo(Status.EMPTY);
            assertThat(beyond.missingReasons()).containsExactly("lineRange");
        }
    }

    @Test
    void longFilesAreCutBetweenLinesWithoutLosingAny() {
        var file = new StringBuilder();
        for (int i = 1; i <= 300; i++) file.append("줄 ").append(i).append(" ").append("가😀".repeat(20)).append(i < 300 ? "\r\n" : "");
        gitlab.add("31", "src/Long.java", "\uFEFF" + file);
        var result = read("Long.java");
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(result.items()).hasSizeGreaterThan(5).allMatch(part -> part.totalLines() == 300
                && part.snippet().codePointCount(0, part.snippet().length()) <= 1_800);
        assertThat(String.join("\n", result.items().stream().map(FilePart::snippet).toList())).isEqualTo(file.toString().replace("\r", ""));
        assertThat(result.items().stream().skip(1).map(FilePart::startLine))
                .isEqualTo(result.items().stream().limit(result.items().size() - 1).map(part -> part.endLine() + 1).toList());
        assertThat(result.items().stream().map(FilePart::ref).distinct()).hasSameSizeAs(result.items());
    }

    @Test
    void overlongLinesAndPartsBeyondTheLimitAreReported() {
        gitlab.add("31", "web/min.js", "a\n" + "b".repeat(1_801) + "\n" + "c".repeat(1_800) + "\nd\n");
        var wide = read("min.js");
        assertThat(wide.status()).isEqualTo(Status.PARTIAL);
        assertThat(wide.missingReasons()).containsExactly("lineLimit");
        assertThat(wide.items()).extracting(FilePart::startLine).containsExactly(1, 3, 4);
        assertThat(read("min.js#L2").items()).isEmpty();
        assertThat(read("min.js#L2").status()).isEqualTo(Status.PARTIAL);

        gitlab.add("31", "web/big.js", ("x".repeat(1_500) + "\n").repeat(101));
        gitlab.push("31", "e".repeat(40));
        var big = read("big.js");
        assertThat(big.status()).isEqualTo(Status.PARTIAL);
        assertThat(big.missingReasons()).containsExactly("itemLimit");
        assertThat(big.items()).hasSize(100);
        assertThat(big.items().getLast().endLine()).isEqualTo(100);
        assertThat(read("big.js#L2-L101").status()).isEqualTo(Status.SUCCESS);
    }

    @Test
    void severalFilesAreCandidatesWithoutCode() {
        gitlab.add("31", "x/Session.java", "class Session {\n}\n");
        gitlab.add("31", "x/MySession.java", "class MySession {\n}\n");
        var result = read("Session.java#L1");
        assertThat(result.status()).isEqualTo(Status.PARTIAL);
        assertThat(result.missingReasons()).containsExactly("ambiguousFile");
        assertThat(result.items()).extracting(FilePart::repository).containsExactly("repo-a", "repo-b");
        assertThat(result.items()).extracting(FilePart::totalLines).containsExactly(37, 2);
        assertThat(result.items()).allMatch(part -> part.snippet() == null && part.startLine() == null && part.endLine() == null);
        assertThat(read("repo-b:Session.java").items()).extracting(FilePart::path).containsExactly("x/Session.java");
        assertThat(read("x/Session.java").status()).isEqualTo(Status.SUCCESS);
    }

    /** 맨 위 폴더의 파일도 저장소와 함께 말하면 고를 수 있습니다. */
    @Test
    void repositoryAndWholePathChooseOneFile() {
        for (String path : List.of("build.gradle.kts", "app/build.gradle.kts")) gitlab.add("31", path, "// " + path + "\n");
        assertThat(read("build.gradle.kts").missingReasons()).containsExactly("ambiguousFile");
        assertThat(read("repo-b:build.gradle.kts").items()).extracting(FilePart::snippet).containsExactly("// build.gradle.kts");
    }

    @Test
    void moreThanTwentyCandidatesAreReported() {
        for (int i = 10; i < 31; i++) gitlab.add("31", "m" + i + "/Same.java", "class Same {}\n");
        var result = read("Same.java");
        assertThat(result.items()).hasSize(20);
        assertThat(result.missingReasons()).containsExactly("ambiguousFile", "itemLimit");
    }

    @Test
    void testFilesAreCandidatesOnlyWhenNothingElseMatches() {
        gitlab.add("28", "app/src/test/java/com/nori/demo/Session.java", "class Session {}\n");
        gitlab.add("28", "app/src/test/java/com/nori/demo/OnlyTest.java", "class OnlyTest {}\n");
        assertThat(read("Session.java").items()).extracting(FilePart::path).containsExactly(MAIN + "Session.java");
        assertThat(read("OnlyTest.java").status()).isEqualTo(Status.SUCCESS);
        assertThat(read("src/test/java/com/nori/demo/Session.java").items()).extracting(FilePart::snippet).containsExactly("class Session {}");
    }

    @Test
    void missingAndExcludedFilesAreEmpty() {
        gitlab.add("31", "src/ClientSecretLoader.java", "class ClientSecretLoader {}\n");
        gitlab.add("31", "docs/a.java", "class A {}\n");
        gitlab.add("31", "prod.env", "a=b\n");
        for (String file : List.of("None.java", "ession.java", "ClientSecretLoader.java", "docs/a.java", "prod.env", "session.java")) {
            assertThat(read(file)).as(file).isEqualTo(new TcAiSourceResult<FilePart>(Status.EMPTY, List.of(), List.of(), List.of()));
        }
    }

    @Test
    void emptyFileIsNotAMissingFile() {
        gitlab.add("31", "pkg/__init__.py", "");
        var result = read("__init__.py");
        assertThat(result.status()).isEqualTo(Status.SUCCESS);
        assertThat(result.items()).singleElement().matches(part -> part.totalLines() == 0 && part.snippet() == null);
        assertThat(read("__init__.py#L1").status()).isEqualTo(Status.EMPTY);
    }

    @Test
    void unreadRepositoriesKeepAFileFromBeingDeclaredMissing() {
        gitlab.fail("/projects/31/repository/archive", FakeGitlab.body(500, "내부 오류"));
        var found = read("Session.java");
        assertThat(found.status()).isEqualTo(Status.PARTIAL);
        assertThat(found.missingReasons()).containsExactly("repo-b");
        assertThat(found.items()).hasSize(1);
        assertThat(read("None.java").status()).isEqualTo(Status.PARTIAL);
        assertThat(read("None.java").missingReasons()).containsExactly("repo-b");
        assertThat(read("Session.java#L99").missingReasons()).containsExactly("repo-b", "lineRange");
        // 말한 저장소만 읽습니다.
        assertThat(read("repo-a:Session.java").status()).isEqualTo(Status.SUCCESS);
        assertThat(read("repo-b:Session.java").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
        assertThat(read("unknown:Session.java")).isEqualTo(new TcAiSourceResult<FilePart>(Status.PARTIAL, List.of(), List.of("unknown"), List.of()));
    }

    @Test
    void fileReadUsesTheHeldSourceAndKeepsTheDeadline() {
        read("Session.java");
        search("Session");
        read("Session.java");
        assertThat(gitlab.count("/archive")).isEqualTo(2);
        gitlab.fail("/repository/branches/", exchange -> Thread.sleep(10_000));
        assertThat(adapter.read("Session.java", Instant.now().plusMillis(700)).status()).isEqualTo(Status.TIMEOUT);
        assertThatThrownBy(() -> read("../Session.java")).isInstanceOf(IllegalArgumentException.class);
    }

    private TcAiSourceResult<FilePart> read(String file) {
        return adapter.read(file, Instant.now().plusSeconds(30));
    }

    // ---- 원천 장애와 기한

    @Test
    void unreadableRepositoryIsNamedAndTheRestIsReturned() {
        gitlab.fail("/projects/31/repository/archive", FakeGitlab.body(500, "내부 오류"));
        var result = search("Session");
        assertThat(result.status()).isEqualTo(Status.PARTIAL);
        assertThat(result.missingReasons()).containsExactly("repo-b");
        assertThat(result.items()).hasSize(1);
        var nothing = search("GW_NOWHERE");
        assertThat(nothing.status()).isEqualTo(Status.PARTIAL);
        assertThat(nothing.missingReasons()).containsExactly("repo-b");
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 403, 404, 429, 500, 302})
    void sourceIsUnavailableWhenEveryRepositoryFails(int status) {
        gitlab.fail("/projects/", exchange -> {
            exchange.getResponseHeaders().add("Location", gitlab.url() + "/elsewhere");
            FakeGitlab.body(status, "{}").send(exchange);
        });
        assertThat(search("Session").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
        assertThat(gitlab.requests).noneMatch(request -> request.contains("elsewhere"));
    }

    @ParameterizedTest
    @CsvSource({"/branches/, 아님", "/branches/, []", "/branches/, '{\"commit\":{\"id\":\"main\"}}'", "/archive, 아님", "/archive, ''"})
    void brokenAnswerIsAFailure(String request, String body) {
        gitlab.fail(request, FakeGitlab.body(200, body));
        assertThat(search("Session").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
    }

    /** 끝이 잘리거나 가운데가 상한 압축본을 읽은 데까지만 완전한 것으로 보지 않습니다. */
    @ParameterizedTest
    @ValueSource(strings = {"cutInFile", "cutBeforeList", "cutList", "fewerFiles", "damaged"})
    void brokenArchiveIsAFailure(String how) throws IOException {
        byte[] zip = zip("x/a/Peer.java", "class Peer {\n}\n", "x/b/Other.java", "class Other {\n}\n");
        int list = new String(zip, StandardCharsets.ISO_8859_1).indexOf("PK\001\002");
        int second = new String(zip, StandardCharsets.ISO_8859_1).indexOf("PK\003\004", 4);
        gitlab.archive("31", switch (how) {
            case "cutInFile" -> Arrays.copyOf(zip, second + 40);
            case "cutBeforeList" -> Arrays.copyOf(zip, list);
            case "cutList" -> Arrays.copyOf(zip, zip.length - 10);
            case "fewerFiles" -> {
                zip[second] = 0;
                yield zip;
            }
            default -> {
                Arrays.fill(zip, 45, 55, (byte) 0x7F);
                yield zip;
            }
        });
        var result = search("Peer");
        assertThat(result.items()).isEmpty();
        assertThat(result.missingReasons()).containsExactly("repo-b");
    }

    private static byte[] zip(String... namesAndTexts) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            for (int i = 0; i < namesAndTexts.length; i += 2) {
                zip.putNextEntry(new ZipEntry(namesAndTexts[i]));
                zip.write(namesAndTexts[i + 1].getBytes(StandardCharsets.UTF_8));
            }
        }
        return bytes.toByteArray();
    }

    // ---- 상한

    /** 압축하면 작아지는 파일도 푼 크기로 잽니다. */
    @Test
    void onlyTheFileLargerThanOneMebibyteIsSkipped() {
        String exact = "class Exact {\n}\n";
        gitlab.add("28", MAIN + "Exact.java", exact + " ".repeat(1024 * 1024 - exact.length()));
        gitlab.add("28", MAIN + "Over.java", "class Over {\n}\n" + " ".repeat(1024 * 1024));
        assertThat(places(search("Exact"))).containsExactly("Exact.java:1-2");
        assertThat(search("Over").status()).isEqualTo(Status.EMPTY);
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
    }

    @Test
    void repositoryWithTooMuchCodeFails() {
        for (int i = 0; i < 33; i++) gitlab.add("31", "src/F" + i + ".ts", " ".repeat(1024 * 1024));
        var result = search("Session");
        assertThat(result.missingReasons()).containsExactly("repo-b");
        assertThat(result.items()).hasSize(1);
    }

    @Test
    void filesOutsideTheSearchDoNotCountTowardTheCodeLimit() {
        for (int i = 0; i < 40; i++) gitlab.add("31", "docs/F" + i + ".md", " ".repeat(1024 * 1024));
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
    }

    @Test
    void archiveLargerThanTwentyMebibytesFails() {
        gitlab.archive("31", new byte[20 * 1024 * 1024 + 1]);
        assertThat(search("Session").missingReasons()).containsExactly("repo-b");
    }

    // ---- 들고 있는 원문

    @Test
    void sameCommitIsReceivedOnce() {
        var first = search("Session");
        assertThat(search("Session").items()).isEqualTo(first.items());
        assertThat(search("Session.open").status()).isEqualTo(Status.SUCCESS);
        assertThat(gitlab.count("/archive")).isEqualTo(2);
        assertThat(gitlab.count("/branches/")).isEqualTo(6);
        assertThat(gitlab.count("/search")).isZero();
    }

    @Test
    void newCommitReplacesTheWholeSource() {
        search("Session");
        String next = "f".repeat(40);
        gitlab.add("28", MAIN + "Session.java", "class Renamed {\n}\n");
        assertThat(search("Renamed").status()).isEqualTo(Status.EMPTY);
        gitlab.push("28", next);
        assertThat(search("Renamed").items()).extracting(Snippet::commit).containsExactly(next);
        assertThat(search("GW_SESSION_REJECTED").status()).isEqualTo(Status.EMPTY);
        assertThat(gitlab.count("/projects/28/repository/archive")).isEqualTo(2);
        assertThat(gitlab.count("/projects/31/repository/archive")).isEqualTo(1);
    }

    /** 확인하지 못한 커밋의 옛 원문을 지금 코드라고 답하지 않습니다. */
    @Test
    void heldSourceIsNotUsedWhenTheCommitCannotBeConfirmed() {
        search("Session");
        gitlab.fail("/projects/28/repository/branches", FakeGitlab.body(429, "{}"));
        var result = search("Session");
        assertThat(result.items()).isEmpty();
        assertThat(result.missingReasons()).containsExactly("repo-a");
        gitlab.recover();
        gitlab.push("28", "e".repeat(40));
        gitlab.fail("/projects/28/repository/archive", FakeGitlab.body(429, "{}"));
        assertThat(search("Session").missingReasons()).containsExactly("repo-a");
        gitlab.recover();
        assertThat(search("Session").items()).extracting(Snippet::commit).containsExactly("e".repeat(40));
    }

    @Test
    void searchesTogetherReceiveOnce() throws Exception {
        gitlab.delay("/archive", 500);
        try (var pool = Executors.newFixedThreadPool(4)) {
            var tasks = Collections.nCopies(4, (Callable<TcAiSourceResult<Snippet>>) () -> search("Session"));
            for (var result : pool.invokeAll(tasks)) assertThat(places(result.get())).containsExactly("Session.java:5-11");
        }
        assertThat(gitlab.count("/archive")).isEqualTo(2);
    }

    /** 먼저 온 검색이 받는 동안 기다리다가도 자기 기한은 지킵니다. */
    @Test
    void waitingSearchKeepsItsOwnDeadline() throws Exception {
        gitlab.delay("/archive", 2_000);
        try (var pool = Executors.newFixedThreadPool(1)) {
            var first = pool.submit(() -> search("Session"));
            while (gitlab.count("/archive") < 2) Thread.sleep(10);
            Instant began = Instant.now();
            assertThat(adapter.search("Session", began.plusMillis(500)).status()).isEqualTo(Status.TIMEOUT);
            assertThat(Duration.between(began, Instant.now())).isLessThan(Duration.ofMillis(500));
            assertThat(first.get().status()).isEqualTo(Status.SUCCESS);
        }
    }

    @Test
    void nextSearchWorksAfterAnInterruptedReceive() {
        gitlab.fail("/archive", exchange -> {
            exchange.sendResponseHeaders(200, 10_000);
            exchange.getResponseBody().write(new byte[100]);
            exchange.getResponseBody().flush();
        });
        assertThat(search("Session").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
        gitlab.recover();
        gitlab.delay("/archive", 3_000);
        assertThat(adapter.search("Session", Instant.now().plusMillis(500)).status()).isEqualTo(Status.TIMEOUT);
        gitlab.recover();
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
    }

    // ---- 기한

    @Test
    void deadlineEndsTheSearchInTime() {
        gitlab.fail("/repository/branches/", exchange -> Thread.sleep(10_000));
        Instant began = Instant.now();
        assertThat(adapter.search("Session", began.plusMillis(700)).status()).isEqualTo(Status.TIMEOUT);
        assertThat(Duration.between(began, Instant.now())).isLessThan(Duration.ofMillis(700));
        assertThat(adapter.search("Session", began).status()).isEqualTo(Status.TIMEOUT);
    }

    @Test
    void oneSlowRepositoryDoesNotHideTheOthers() {
        gitlab.fail("/projects/31/", exchange -> Thread.sleep(10_000));
        try (var quick = adapter(Duration.ofMillis(300), new GitlabProject("repo-a", "28", "main"), new GitlabProject("repo-b", "31", "main"))) {
            var result = quick.search("Session", Instant.now().plusSeconds(20));
            assertThat(result.items()).hasSize(1);
            assertThat(result.missingReasons()).containsExactly("repo-b");
        }
    }

    @Test
    void cancelledSearchStops() {
        Thread.currentThread().interrupt();
        assertThat(search("Session").status()).isEqualTo(Status.TIMEOUT);
        assertThat(Thread.interrupted()).isTrue();
    }

    // ---- 요청과 토큰

    @Test
    void everythingIsReadAtTheResolvedCommit() {
        gitlab.add("28", "app/src/main/resources/한 글+#.yml", "x: tc.demo-key\n");
        assertThat(search("tc.demo-key").items()).extracting(Snippet::path).containsExactly("app/src/main/resources/한 글+#.yml");
        assertThat(gitlab.requests).containsExactlyInAnyOrder(
                "/api/v4/projects/28/repository/branches/main", "/api/v4/projects/31/repository/branches/main",
                "/api/v4/projects/28/repository/archive.zip?sha=" + FakeGitlab.commit("28"),
                "/api/v4/projects/31/repository/archive.zip?sha=" + FakeGitlab.commit("31"));
        try (var branch = adapter(Duration.ofSeconds(5), new GitlabProject("repo-a", "group/repo a", "release/1 0"))) {
            assertThat(branch.search("Session", Instant.now().plusSeconds(5)).status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
        }
        assertThat(gitlab.requests).last().isEqualTo("/api/v4/projects/group%2Frepo%20a/repository/branches/release%2F1%200");
    }

    @Test
    void atMostFiveRequestsRunTogether() {
        var projects = new GitlabProject[7];
        for (int i = 0; i < projects.length; i++) {
            gitlab.add("5" + i, "src/main/java/x/A.java", "class A {\n}\n");
            projects[i] = new GitlabProject("repo-" + i, "5" + i, "main");
        }
        gitlab.fail("/repository/branches/", exchange -> {
            Thread.sleep(200);
            String id = exchange.getRequestURI().getPath().split("/")[4];
            FakeGitlab.body(200, "{\"commit\":{\"id\":\"" + FakeGitlab.commit(id) + "\"}}").send(exchange);
        });
        try (var many = adapter(Duration.ofSeconds(5), projects)) {
            assertThat(many.search("A.x", Instant.now().plusSeconds(20)).status()).isEqualTo(Status.EMPTY);
        }
        assertThat(gitlab.mostAtOnce.get()).isEqualTo(5);
    }

    @Test
    void replacedTokenIsUsedWithoutRestart() throws IOException {
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
        gitlab.acceptedToken = "fake-token-replaced";
        assertThat(search("Session").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
        Files.writeString(tokenFile, "\n fake-token-replaced\r\n");
        assertThat(search("Session").status()).isEqualTo(Status.SUCCESS);
        Files.writeString(tokenFile, "");
        assertThat(search("Session").status()).isEqualTo(Status.SOURCE_UNAVAILABLE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " \r\n", "fake part", "fake\rpart", "fake\u0000part", "가짜토큰"})
    void unusableTokenStopsStartupWithoutShowingIt(String token) throws IOException {
        Files.writeString(tokenFile, token);
        assertThatThrownBy(() -> adapter(Duration.ofSeconds(1), new GitlabProject("repo-a", "28", "main")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("tc.ui.ai.gitlab.token-file")
                .hasMessageNotContainingAny("part", "가짜토큰");
    }

    @Test
    void wrongProjectsStopStartup() {
        assertThatThrownBy(() -> new GitlabProject("", "28", "main")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GitlabProject("repo-a", " ", "main")).isInstanceOf(IllegalArgumentException.class);
        var project = new GitlabProject("repo-a", "28", "main");
        assertThatThrownBy(() -> adapter(Duration.ofSeconds(1), project, project)).isInstanceOf(IllegalArgumentException.class);
    }
}
