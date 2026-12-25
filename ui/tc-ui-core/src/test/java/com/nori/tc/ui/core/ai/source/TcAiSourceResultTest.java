package com.nori.tc.ui.core.ai.source;

import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Range;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Status;
import com.nori.tc.ui.core.ai.source.TcAiSourceResult.Total;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import static org.junit.jupiter.api.Assertions.*;

class TcAiSourceResultTest {
    private static final Instant FROM = Instant.parse("2026-12-24T00:00:00Z");
    private static final Range RANGE = new Range(FROM, FROM.plusSeconds(1));
    private static final Total TOTAL = new Total(2, FROM, FROM.plusSeconds(1));

    private record Row(String ref) implements TcAiSourceItem {}
    private static final List<Row> ROWS = List.of(new Row("a"));

    @Test
    void completeResultsCannotCarryMissingInformation() {
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.SUCCESS, ROWS, List.of(), List.of()));
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(), List.of()));
        rejected(Status.SUCCESS, List.of(), List.of(), List.of(), null);
        rejected(Status.SUCCESS, ROWS, List.of("source"), List.of(), null);
        rejected(Status.SUCCESS, ROWS, List.of(), List.of(RANGE), null);
        rejected(Status.EMPTY, ROWS, List.of(), List.of(), null);
        rejected(Status.EMPTY, List.of(), List.of("source"), List.of(), null);
        rejected(Status.EMPTY, List.of(), List.of(), List.of(RANGE), null);
    }

    /** 파일을 끝까지 읽어 그 줄이 없음을 확인한 경우만 사유가 있어도 0건으로 확정합니다. */
    @Test
    void onlyLinesBeyondTheFileMayExplainAnEmptyResult() {
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.EMPTY, List.of(), List.of(TcAiSourceResult.LINE_RANGE), List.of()));
        rejected(Status.EMPTY, List.of(), List.of(TcAiSourceResult.LINE_RANGE, "source"), List.of(), null);
        rejected(Status.EMPTY, List.of(), List.of(TcAiSourceResult.LINE_RANGE), List.of(RANGE), null);
        rejected(Status.SUCCESS, ROWS, List.of(TcAiSourceResult.LINE_RANGE), List.of(), null);
    }

    @Test
    void filePartsHaveAllOrNoneOfTheLines() {
        assertDoesNotThrow(() -> new TcAiCodePort.FilePart("r", "repo", "a.java", "c", 0, null, null, null));
        assertDoesNotThrow(() -> new TcAiCodePort.FilePart("r", "repo", "a.java", "c", 2, 1, 2, "a\nb"));
        assertThrows(IllegalArgumentException.class, () -> new TcAiCodePort.FilePart("r", "repo", "a.java", "c", 2, 1, 2, null));
        assertThrows(IllegalArgumentException.class, () -> new TcAiCodePort.FilePart("r", "repo", "a.java", "c", 2, null, null, "a"));
        assertThrows(IllegalArgumentException.class, () -> new TcAiCodePort.FilePart("r", "repo", "a.java", "c", 2, 1, 3, "a"));
    }

    @Test
    void partialResultsNeedAReasonButMayHaveNoItems() {
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.PARTIAL, List.of(), List.of("deadline"), List.of(RANGE)));
        rejected(Status.PARTIAL, ROWS, List.of(), List.of(), null);
        rejected(Status.PARTIAL, ROWS, List.of(), List.of(RANGE), null);
        rejected(Status.PARTIAL, ROWS, List.of(" "), List.of(), null);
        rejected(Status.PARTIAL, ROWS, List.of("r".repeat(129)), List.of(), null);
        rejected(Status.PARTIAL, ROWS, Collections.nCopies(91, "r"), List.of(), null);
    }

    @ParameterizedTest
    @EnumSource(value = Status.class, names = {"OUT_OF_RETENTION", "SOURCE_UNAVAILABLE", "TIMEOUT"})
    void unreadResultsHaveNoItemsOrTotal(Status status) {
        assertDoesNotThrow(() -> new TcAiSourceResult<>(status, List.of(), List.of("source"), List.of(RANGE)));
        rejected(status, ROWS, List.of(), List.of(), null);
        rejected(status, List.of(), List.of(), List.of(), TOTAL);
    }

    @Test
    void totalIsAllowedOnlyWhenTheWholePeriodWasCounted() {
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.SUCCESS, ROWS, List.of(), List.of(), TOTAL));
        assertDoesNotThrow(() -> new TcAiSourceResult<>(Status.PARTIAL, ROWS,
                List.of(TcAiSourceResult.ITEM_LIMIT), List.of(RANGE), TOTAL));
        rejected(Status.PARTIAL, ROWS, List.of("deadline"), List.of(), TOTAL);
        rejected(Status.PARTIAL, ROWS, List.of(TcAiSourceResult.ITEM_LIMIT, "tc-gateway"), List.of(), TOTAL);
        rejected(Status.EMPTY, List.of(), List.of(), List.of(), TOTAL);
        rejected(Status.SUCCESS, List.of(new Row("a"), new Row("b"), new Row("c")), List.of(), List.of(), TOTAL);
        assertThrows(IllegalArgumentException.class, () -> new Total(0, FROM, FROM));
        assertThrows(IllegalArgumentException.class, () -> new Total(1, FROM.plusSeconds(1), FROM));
    }

    @Test
    void refsAreUniqueAndBounded() {
        rejected(Status.SUCCESS, List.of(new Row("a"), new Row("a")), List.of(), List.of(), null);
        assertThrows(IllegalArgumentException.class, () -> new Range(FROM, FROM));
        assertThrows(IllegalArgumentException.class, () -> new TcAiCodePort.Snippet("r".repeat(257), "repo", "a.java", "c", 1, 1, ""));
        assertThrows(IllegalArgumentException.class, () -> new TcAiCodePort.Snippet("r", "repo", "a.java", "c", 3, 2, ""));
        assertThrows(NullPointerException.class, () -> new TcAiLogPort.Entry("r", null, null, null, null, null, null, null, "본문"));
    }

    private static void rejected(Status status, List<Row> items, List<String> reasons, List<Range> ranges, Total total) {
        assertThrows(IllegalArgumentException.class, () -> new TcAiSourceResult<>(status, items, reasons, ranges, total));
    }
}
