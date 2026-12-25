package com.nori.tc.ui.core.modelchange;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.Text;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

/**
 * MDF 파일을 업무 서버와 같은 규칙으로 읽고, 메시지 하나만 글자 위치로 바꿉니다. 나머지 글자는 그대로 둡니다.
 *
 * <p>규칙은 {@code nori-tc-business}의 {@code BusinessMdfRuntimeParser}와 {@code MdfRuntimeDefinition}과 같아야 합니다.
 * 메시지가 하나도 없는 파일만 다릅니다. 업무 서버는 거절하지만 여기서는 첫 메시지를 더할 수 있도록 읽습니다.</p>
 */
public final class MdfDocument {
    static final String[] TARGETS = {"EQP", "MES", "WM"};
    static final String[] OUTPUTS = {"RAW_MESSAGE", "KAFKA"};
    private static final String BOM = "\uFEFF";
    private static final Set<String> MESSAGE_ATTRIBUTES = Set.of("name", "target", "output");
    private static final Set<String> FIELD_ATTRIBUTES = Set.of("name", "var", "required");

    /** 파일에 적은 필드입니다. 업무 서버가 template에서 스스로 더하는 필드는 넣지 않습니다. */
    public record Field(String name, String variable, boolean required) {}

    /**
     * 업무 서버가 쓰는 메시지 하나입니다. 파일에 적지 않은 target과 output은 업무 서버가 정하는 값입니다.
     *
     * @param template 없으면 null입니다.
     */
    public record Message(String name, String target, String output, String template, List<Field> fields) {
        public Message {
            fields = List.copyOf(fields);
        }

        /** 변경안의 {@code fields} 칸과 같은 JSON입니다. 필드가 없으면 null입니다. */
        public String fieldsJson() { return ModelColumn.fields(fields); }
    }

    /**
     * @param shorthand 이름을 태그로 쓴 축약 형식이면 참
     * @param plain 주석처럼 업무 서버가 쓰지 않는 내용이 없으면 참
     */
    private record Entry(Message message, boolean shorthand, boolean plain, int start, int end) {}

    private final String text;
    private final List<Entry> entries;
    /** 루트를 여는 태그의 끝과 닫는 태그의 시작입니다. {@code <mdf/>}처럼 한 태그이면 둘 다 그 태그의 끝입니다. */
    private final int rootOpenEnd;
    private final int rootCloseStart;

    private MdfDocument(final String text) {
        this.text = text;
        var messages = messages(text.startsWith(BOM) ? text.substring(1) : text);
        var spans = new ArrayList<int[]>();
        int[] root = scan(text, spans);
        this.rootOpenEnd = root[0];
        this.rootCloseStart = root[1];
        if (spans.size() != messages.size()) throw new IllegalArgumentException("메시지의 위치를 확인하지 못했습니다.");
        var located = new ArrayList<Entry>();
        for (int index = 0; index < messages.size(); index++) {
            var found = messages.get(index);
            located.add(new Entry(found.message(), found.shorthand(), found.plain(), spans.get(index)[0], spans.get(index)[1]));
        }
        this.entries = List.copyOf(located);
    }

    /** @throws IllegalArgumentException 업무 서버가 읽지 못하는 파일이며, 메시지는 사용자가 읽을 이유입니다. */
    static MdfDocument read(final byte[] file) {
        if (file == null || file.length == 0) throw new IllegalArgumentException("파일이 비어 있습니다.");
        try {
            return new MdfDocument(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file)).toString());
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("UTF-8이 아닌 글자가 있습니다.", invalid);
        }
    }

    /** output을 적지 않은 메시지에 업무 서버가 쓰는 값입니다. */
    static String defaultOutput(final String target) { return target.equals("EQP") ? "RAW_MESSAGE" : "KAFKA"; }

    public List<Message> messages() { return entries.stream().map(Entry::message).toList(); }

    /** 메시지를 바꿔 쓰면 명시 형식({@code <message …>})이 되는 축약 형식이면 참입니다. */
    boolean shorthand(final String name) { return entry(name).shorthand(); }

    /** 메시지를 바꿔 쓰면 없어지는 내용(주석, 업무 서버가 쓰지 않는 속성과 태그)이 있으면 참입니다. */
    boolean losesContent(final String name) { return !entry(name).plain(); }

    byte[] bytes() { return text.getBytes(StandardCharsets.UTF_8); }

    MdfDocument add(final Message message) {
        String newline = newline();
        var expected = new ArrayList<>(messages());
        expected.add(message);
        if (text.charAt(rootOpenEnd - 2) == '/') {
            // <mdf/>를 <mdf>…</mdf>로 엽니다. 이름과 속성은 그대로 둡니다.
            int slash = rootOpenEnd - 2;
            int open = text.lastIndexOf('<', slash);
            int nameEnd = open + 1;
            while (nameEnd < slash && !Character.isWhitespace(text.charAt(nameEnd))) nameEnd++;
            return edited(slash, rootOpenEnd, ">" + newline + "  " + write(message, "  ") + newline
                    + "</" + text.substring(open + 1, nameEnd) + ">", expected);
        }
        int position = rootCloseStart;
        while (position > rootOpenEnd && Character.isWhitespace(text.charAt(position - 1))) position--;
        String indent = entries.isEmpty() ? "  " : indent(entries.getFirst().start());
        String gap = text.substring(position, rootCloseStart);
        return edited(position, position, newline + indent + write(message, indent) + (gap.contains("\n") ? "" : newline), expected);
    }

    MdfDocument replace(final Message message) {
        var old = entry(message.name());
        var expected = new ArrayList<>(messages());
        expected.set(entries.indexOf(old), message);
        return edited(old.start(), old.end(), write(message, indent(old.start())), expected);
    }

    MdfDocument remove(final String name) {
        var old = entry(name);
        var expected = new ArrayList<>(messages());
        expected.remove(old.message());
        return edited(old.start(), old.end(), "", expected);
    }

    private Entry entry(final String name) {
        return entries.stream().filter(entry -> entry.message().name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalStateException("MDF에 메시지가 없습니다."));
    }

    /** 고친 파일을 다시 읽어 바꾸려던 메시지만 바뀌었는지 확인합니다. */
    private MdfDocument edited(final int start, final int end, final String replacement, final List<Message> expected) {
        var edited = new MdfDocument(text.substring(0, start) + replacement + text.substring(end));
        if (!edited.messages().equals(expected)) {
            throw new IllegalArgumentException("이 값은 MDF 파일에 그대로 저장할 수 없습니다.");
        }
        return edited;
    }

    private String write(final Message message, final String indent) {
        String line = newline() + indent + "  ";
        var xml = new StringBuilder("<message name=\"").append(attribute(message.name())).append("\" target=\"").append(message.target())
                .append("\" output=\"").append(message.output()).append("\">");
        if (message.template() != null) {
            // XML은 줄바꿈을 모두 LF로 읽으므로 파일의 줄바꿈으로 적어도 값은 같습니다.
            xml.append(line).append("<template>").append(escaped(message.template()).replace("\n", newline())).append("</template>");
        }
        for (var field : message.fields()) {
            xml.append(line).append("<field name=\"").append(attribute(field.name())).append("\" var=\"").append(attribute(field.variable()))
                    .append("\" required=\"").append(field.required()).append("\"/>");
        }
        return xml.append(newline()).append(indent).append("</message>").toString();
    }

    private static String escaped(final String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("\r", "&#13;");
    }

    /** 속성 안의 줄바꿈과 탭은 숫자로 적어야 공백으로 바뀌지 않습니다. */
    private static String attribute(final String value) {
        return escaped(value).replace("\n", "&#10;").replace("\t", "&#9;");
    }

    private String newline() { return text.contains("\r\n") ? "\r\n" : "\n"; }

    /** 그 태그 앞에 공백만 있으면 그 공백, 아니면 빈 글입니다. */
    private String indent(final int start) {
        int lineStart = text.lastIndexOf('\n', start - 1) + 1;
        String before = text.substring(lineStart, start);
        return before.isBlank() ? before : "";
    }

    /**
     * 루트의 바로 아래 태그마다 시작과 끝을 찾습니다. 이미 XML 형식을 확인했고 DOCTYPE이 없는 글만 받습니다.
     *
     * @return 루트를 여는 태그의 끝과 닫는 태그의 시작
     */
    private static int[] scan(final String text, final List<int[]> children) {
        int[] root = {-1, -1};
        int depth = 0;
        int childStart = -1;
        int position = text.indexOf('<');
        while (position >= 0) {
            int end;
            if (text.startsWith("<!--", position)) {
                end = text.indexOf("-->", position + 4) + 3;
            } else if (text.startsWith("<![CDATA[", position)) {
                end = text.indexOf("]]>", position + 9) + 3;
            } else if (text.startsWith("<?", position)) {
                end = text.indexOf("?>", position + 2) + 2;
            } else if (text.startsWith("</", position)) {
                end = text.indexOf('>', position) + 1;
                depth--;
                if (depth == 1) children.add(new int[] {childStart, end});
                if (depth == 0) root[1] = position;
            } else {
                end = tagEnd(text, position);
                boolean closed = text.charAt(end - 2) == '/';
                if (depth == 0) {
                    root[0] = end;
                    if (closed) root[1] = end;
                }
                if (depth == 1) {
                    childStart = position;
                    if (closed) children.add(new int[] {position, end});
                }
                if (!closed) depth++;
            }
            position = text.indexOf('<', end);
        }
        return root;
    }

    /** 속성 값에는 닫는 괄호가 그대로 들어갈 수 있으므로 따옴표 안을 건너뜁니다. */
    private static int tagEnd(final String text, final int start) {
        char quote = 0;
        for (int index = start + 1; index < text.length(); index++) {
            char current = text.charAt(index);
            if (quote != 0) {
                if (current == quote) quote = 0;
            } else if (current == '"' || current == '\'') {
                quote = current;
            } else if (current == '>') {
                return index + 1;
            }
        }
        throw new IllegalArgumentException("닫히지 않은 태그가 있습니다.");
    }

    private record Parsed(Message message, boolean shorthand, boolean plain) {}

    private static List<Parsed> messages(final String xml) {
        var messages = new ArrayList<Parsed>();
        var names = new HashSet<String>();
        for (var element : children(parse(xml))) {
            var parsed = "message".equalsIgnoreCase(element.getTagName()) ? explicit(element) : shorthand(element);
            if (!names.add(parsed.message().name())) {
                throw new IllegalArgumentException("이름이 같은 메시지가 있습니다: " + ModelChangeText.name(parsed.message().name()));
            }
            messages.add(parsed);
        }
        return messages;
    }

    private static Element parse(final String xml) {
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            var builder = factory.newDocumentBuilder();
            builder.setErrorHandler(QUIET);
            return builder.parse(new InputSource(new StringReader(xml))).getDocumentElement();
        } catch (SAXException invalid) {
            throw new IllegalArgumentException("XML 형식이 올바르지 않습니다.", invalid);
        } catch (ParserConfigurationException | IOException impossible) {
            throw new IllegalStateException("MDF를 읽을 수 없습니다.", impossible);
        }
    }

    /** 기본 처리기는 오류를 표준 오류로 찍으므로 던지기만 하게 합니다. */
    private static final ErrorHandler QUIET = new ErrorHandler() {
        @Override public void warning(final SAXParseException problem) { }
        @Override public void error(final SAXParseException problem) throws SAXException { throw problem; }
        @Override public void fatalError(final SAXParseException problem) throws SAXException { throw problem; }
    };

    private static Parsed explicit(final Element element) {
        String name = value(element, "name");
        if (name == null) throw new IllegalArgumentException("이름이 없는 메시지가 있습니다.");
        String shown = "메시지 '" + ModelChangeText.name(name) + "'";
        String target = known(value(element, "target"), TARGETS);
        if (target == null) target = targetOf(name);
        if (target == null) throw new IllegalArgumentException(shown + "에 target이 없습니다.");
        String output = known(value(element, "output"), OUTPUTS);
        if (output == null) output = defaultOutput(target);
        var templates = element.getElementsByTagName("template");
        String template = templates.getLength() == 0 ? null : trimmed(templates.item(0).getTextContent());
        if (template == null) template = trimmed(element.getTextContent());
        if (template == null && output.equals("RAW_MESSAGE")) {
            throw new IllegalArgumentException(shown + "는 output이 RAW_MESSAGE라 template이 필요합니다.");
        }
        var fields = new ArrayList<Field>();
        var names = new HashSet<String>();
        var nodes = element.getElementsByTagName("field");
        for (int index = 0; index < nodes.getLength(); index++) {
            var field = (Element) nodes.item(index);
            String fieldName = value(field, "name");
            if (fieldName == null) throw new IllegalArgumentException(shown + "에 이름이 없는 필드가 있습니다.");
            if (!names.add(fieldName)) {
                throw new IllegalArgumentException(shown + "에 이름이 같은 필드가 있습니다: " + ModelChangeText.name(fieldName));
            }
            String variable = value(field, "var");
            String required = value(field, "required");
            fields.add(new Field(fieldName, variable == null ? fieldName : variable, required == null || Boolean.parseBoolean(required)));
        }
        return new Parsed(new Message(name, target, output, template, fields), false, plain(element));
    }

    private static Parsed shorthand(final Element element) {
        String name = element.getTagName();
        String shown = "메시지 '" + ModelChangeText.name(name) + "'";
        String target = targetOf(name);
        if (target == null) throw new IllegalArgumentException(shown + "의 이름이 _EQP, _MES, _WM으로 끝나지 않아 보낼 곳을 알 수 없습니다.");
        String template = trimmed(element.getTextContent());
        if (template == null) throw new IllegalArgumentException(shown + "의 내용이 비어 있습니다.");
        return new Parsed(new Message(name, target, "RAW_MESSAGE", template, List.of()), true,
                element.getAttributes().getLength() == 0 && onlyText(element));
    }

    /** 바꿔 쓴 메시지로 옮길 수 없는 내용이 없으면 참입니다. */
    private static boolean plain(final Element message) {
        if (!attributesIn(message, MESSAGE_ATTRIBUTES)) return false;
        boolean template = false;
        for (Node child = message.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Text) continue;
            if (!(child instanceof Element element)) return false;
            if (element.getTagName().equals("template") && !template) {
                template = true;
                if (element.getAttributes().getLength() > 0 || !onlyText(element)) return false;
            } else if (!element.getTagName().equals("field") || element.hasChildNodes() || !attributesIn(element, FIELD_ATTRIBUTES)) {
                return false;
            }
        }
        if (!template) return true;
        for (Node child = message.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Text text && trimmed(text.getData()) != null) return false;
        }
        return true;
    }

    private static boolean attributesIn(final Element element, final Set<String> known) {
        var attributes = element.getAttributes();
        for (int index = 0; index < attributes.getLength(); index++) {
            if (!known.contains(attributes.item(index).getNodeName())) return false;
        }
        return true;
    }

    private static boolean onlyText(final Element element) {
        for (Node child = element.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (!(child instanceof Text)) return false;
        }
        return true;
    }

    private static List<Element> children(final Element root) {
        var children = new ArrayList<Element>();
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element) children.add(element);
        }
        return children;
    }

    private static String targetOf(final String name) {
        for (String target : TARGETS) if (name.endsWith("_" + target)) return target;
        return null;
    }

    /** 업무 서버처럼 모르는 값은 적지 않은 것으로 봅니다. */
    private static String known(final String value, final String[] values) {
        return value != null && List.of(values).contains(value.toUpperCase(Locale.ROOT)) ? value.toUpperCase(Locale.ROOT) : null;
    }

    private static String value(final Element element, final String attribute) { return trimmed(element.getAttribute(attribute)); }

    private static String trimmed(final String text) { return text == null || text.trim().isEmpty() ? null : text.trim(); }
}
