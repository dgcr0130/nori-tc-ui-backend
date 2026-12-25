package com.nori.tc.ui.core.modelchange;

import com.nori.tc.ui.core.modelchange.MdfDocument.Field;
import com.nori.tc.ui.core.modelchange.MdfDocument.Message;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** MDF 메시지 하나를 바꿔도 파일의 나머지 바이트가 그대로인지, 읽는 규칙이 업무 서버와 같은지 확인합니다. */
class MdfDocumentTest {
    private static final Message NEW = new Message("NEW_MES", "MES", "KAFKA", "값 {A} & <b> \"q\"\n둘째 줄\t끝", List.of(new Field("A", "a\"<&\n\tb", true), new Field("B", "B", false)));
    private static final String FIRST = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- <message name=\"가짜\"/> 한글 -->\n<mdf a='>' >\n\n   <!-- 앞 </mdf> -->\n   ";
    private static final String SHORT = "<LOAD_EQP>S2F41 {X} &amp; <![CDATA[<raw> ]]></LOAD_EQP>";
    private static final String MIDDLE = "   <!-- 가운데\t주석 -->\n\t";
    private static final String LONG = "<message target='MES' note=\"a>b/\" name='한글_1'>\n\t\t<template> T &lt;1&gt; </template>\n\t\t<field name='A' var='x.y' required='FALSE' />\n\t</message>";
    private static final String LAST = "\n  \n</mdf>\n<!-- 끝 --> \n";

    @ParameterizedTest
    @CsvSource({"false, false", "false, true", "true, false", "true, true"})
    void onlyTheChangedMessageMoves(boolean crlf, boolean bom) {
        String text = (bom ? "\uFEFF" : "") + FIRST + SHORT + MIDDLE + LONG + LAST;
        String first = file(FIRST, crlf, bom);
        var document = read(crlf ? text.replace("\n", "\r\n") : text);
        assertArrayEquals(bytes(crlf ? text.replace("\n", "\r\n") : text), document.bytes());
        assertEquals(List.of(new Message("LOAD_EQP", "EQP", "RAW_MESSAGE", "S2F41 {X} & <raw>", List.of()),
                new Message("한글_1", "MES", "KAFKA", "T <1>", List.of(new Field("A", "x.y", false)))), document.messages());
        assertTrue(document.shorthand("LOAD_EQP") && !document.losesContent("LOAD_EQP"));
        assertTrue(!document.shorthand("한글_1") && document.losesContent("한글_1"));

        String written = "<message name=\"%s\" target=\"MES\" output=\"KAFKA\">\n%s  <template>값 {A} &amp; &lt;b&gt; &quot;q&quot;\n둘째 줄\t끝</template>\n"
                + "%s  <field name=\"A\" var=\"a&quot;&lt;&amp;&#10;&#9;b\" required=\"true\"/>\n%s  <field name=\"B\" var=\"B\" required=\"false\"/>\n%s</message>";
        String indent = "   ";
        assertArrayEquals(bytes(first + file(SHORT + MIDDLE + LONG + "\n" + indent + written.formatted("NEW_MES", indent, indent, indent, indent) + "\n  \n</mdf>\n<!-- 끝 --> \n", crlf, false)),
                document.add(NEW).bytes());
        assertArrayEquals(bytes(first + file(written.formatted("LOAD_EQP", indent, indent, indent, indent) + MIDDLE + LONG + LAST, crlf, false)),
                document.replace(named("LOAD_EQP")).bytes());
        assertArrayEquals(bytes(first + file(SHORT + MIDDLE + written.formatted("한글_1", "\t", "\t", "\t", "\t") + LAST, crlf, false)),
                document.replace(named("한글_1")).bytes());
        assertArrayEquals(bytes(first + file(MIDDLE + LONG + LAST, crlf, false)), document.remove("LOAD_EQP").bytes());
        assertArrayEquals(bytes(first + file(SHORT + MIDDLE + LAST, crlf, false)), document.remove("한글_1").bytes());
        assertEquals(NEW, document.add(NEW).messages().getLast());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <mdf/>                      | <mdf>¶  @  ¶</mdf>
            <mdf />                     | <mdf >¶  @  ¶</mdf>
            <a:mdf xmlns:a="u/"/>¶      | <a:mdf xmlns:a="u/">¶  @  ¶</a:mdf>¶
            <mdf></mdf>                 | <mdf>¶  @  ¶</mdf>
            <mdf>¶</mdf>                | <mdf>¶  @  ¶</mdf>
            <mdf><A_MES>x</A_MES></mdf> | <mdf><A_MES>x</A_MES>¶@¶</mdf>
            """)
    void firstMessageCanBeAddedToAnyRoot(String before, String after) {
        String message = "<message name=\"M\" target=\"WM\" output=\"KAFKA\">\n";
        assertEquals(after.replace("@  ", message + "  </message>").replace("@", message + "</message>").replace("¶", "\n"),
                new String(read(before.replace("¶", "\n")).add(new Message("M", "WM", "KAFKA", null, List.of())).bytes(), StandardCharsets.UTF_8));
    }

    @Test
    void defaultFileOfANewModelCanBeChanged() {
        String file = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<mdf>\n  <message name=\"DEFAULT_MES_MESSAGE\" target=\"MES\" output=\"KAFKA\"/>\n</mdf>\n";
        var document = read(file);
        assertEquals(List.of(new Message("DEFAULT_MES_MESSAGE", "MES", "KAFKA", null, List.of())), document.messages());
        assertEquals(file, new String(document.add(NEW).remove("NEW_MES").bytes(), StandardCharsets.UTF_8).replace("\n  \n", "\n"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            <mdf>                                                       | XML 형식이 올바르지 않습니다.
            <!DOCTYPE mdf [<!ENTITY a "b">]><mdf><A_MES>&a;</A_MES></mdf> | XML 형식이 올바르지 않습니다.
            <!DOCTYPE mdf SYSTEM "file:///none"><mdf/>                  | XML 형식이 올바르지 않습니다.
            <mdf><message target="MES"/></mdf>                          | 이름이 없는 메시지가 있습니다.
            <mdf><message name="A"/></mdf>                              | 메시지 'A'에 target이 없습니다.
            <mdf><message name="A" target="EQP"/></mdf>                 | 메시지 'A'는 output이 RAW_MESSAGE라 template이 필요합니다.
            <mdf><LOAD>x</LOAD></mdf>                                   | 메시지 'LOAD'의 이름이 _EQP, _MES, _WM으로 끝나지 않아 보낼 곳을 알 수 없습니다.
            <mdf><A_EQP> </A_EQP></mdf>                                 | 메시지 'A_EQP'의 내용이 비어 있습니다.
            <mdf><A_EQP>x</A_EQP><message name="A_EQP">y</message></mdf> | 이름이 같은 메시지가 있습니다: A_EQP
            <mdf><message name="A_MES"><field var="x"/></message></mdf> | 메시지 'A_MES'에 이름이 없는 필드가 있습니다.
            <mdf><message name="A_MES"><field name="x"/><field name=" x "/></message></mdf> | 메시지 'A_MES'에 이름이 같은 필드가 있습니다: x
            """)
    void fileThatTheBusinessServerCannotReadHasAReason(String file, String problem) {
        assertEquals(problem, assertThrows(IllegalArgumentException.class, () -> read(file)).getMessage());
    }

    @Test
    void emptyOrBrokenBytesHaveAReason() {
        assertEquals("파일이 비어 있습니다.", assertThrows(IllegalArgumentException.class, () -> MdfDocument.read(new byte[0])).getMessage());
        assertEquals("UTF-8이 아닌 글자가 있습니다.", assertThrows(IllegalArgumentException.class, () -> MdfDocument.read(new byte[] {'<', (byte) 0xff})).getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"<mdf><message name=' A_WM ' target='fab' output=''/></mdf>", "<mdf><MESSAGE name='A_WM'></MESSAGE></mdf>"})
    void valuesNotWrittenFollowTheBusinessServer(String file) {
        assertEquals(List.of(new Message("A_WM", "WM", "KAFKA", null, List.of())), read(file).messages());
    }

    @Test
    void templateThatXmlCannotKeepIsRefused() {
        var document = read("<mdf/>");
        for (String template : List.of(" 앞뒤 공백 ", "제어\u0001문자")) {
            assertThrows(IllegalArgumentException.class, () -> document.add(new Message("A", "MES", "KAFKA", template, List.of())));
        }
        assertEquals("a\rb\r\nc]]>", document.add(new Message("A", "MES", "KAFKA", "a\rb\r\nc]]>", List.of())).messages().getFirst().template());
    }

    private static Message named(String name) { return new Message(name, NEW.target(), NEW.output(), NEW.template(), NEW.fields()); }

    private static String file(String text, boolean crlf, boolean bom) { return (bom ? "\uFEFF" : "") + (crlf ? text.replace("\n", "\r\n") : text); }

    private static MdfDocument read(String text) { return MdfDocument.read(bytes(text)); }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
}
