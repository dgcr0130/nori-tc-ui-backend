package com.nori.tc.ui.adapters.gitlab;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 소스 파일 하나에서 이름의 선언과 쓰인 줄, 그 줄을 감싼 코드 블록을 찾습니다.
 * 문자열과 주석 안의 괄호에 속지 않도록 그 내용을 공백으로 바꾼 사본({@code code})에서 구조를 읽습니다.
 */
final class SourceFile {
    static final int DECLARATION = 1;
    static final int TEXT_USE = 2;
    static final int OTHER_USE = 3;
    private static final int LINES_BEFORE = 15;
    private static final int LINES_AFTER = 25;

    private enum Language { JAVA, SCRIPT, PYTHON, TEXT }

    private static final Pattern IMPORT = Pattern.compile("(?m)^[ \\t]*(?:(?:import|package)\\b(?!\\s*\\()|from\\s+\\S+\\s+import\\b)");
    private static final Pattern JAVA_BODY = Pattern.compile("\\s*(?:throws\\s[\\w.,\\s]+)?\\{");
    private static final Pattern JAVA_NO_BODY = Pattern.compile("\\s*(?:throws\\s[\\w.,\\s]+)?(?:default\\b[^;{}]*)?;");
    private static final Pattern SCRIPT_BODY = Pattern.compile("\\s*(?::[^={};()]*)?\\{");
    private static final Pattern PARAMETERS_END = Pattern.compile("\\)\\s*(?:throws\\s[\\w.,\\s]+|:[^={};()]*)?$");
    private static final Pattern ARROW = Pattern.compile("(?:\\)\\s*(?::[^(){};]*)?|\\w\\s*)=>\\s*$");
    private static final Pattern ASSIGNED = Pattern.compile("[=:]\\s*(?:async\\s*)?(?:<[^()]*>\\s*)?$");
    private static final Pattern LAST_WORD = Pattern.compile("(\\w+)\\s*(?:<[^()]*>)?\\s*$");
    private static final Pattern GENERIC_CALL = Pattern.compile("<[^(){};]*>\\s*\\(");
    private static final Pattern PYTHON_DEF = Pattern.compile("[ \\t]*(?:async\\s+)?def\\b.*");
    private static final Set<String> CONTROL = Set.of("if", "for", "while", "switch", "catch", "synchronized", "try", "with");
    /** 이름 앞에 오면 반환형이 아니라 호출임을 뜻하는 말입니다. */
    private static final Set<String> NOT_A_TYPE = Set.of("new", "return", "throw", "else", "case", "yield", "await", "assert", "do");
    private static final Set<String> TYPE_WORDS = Set.of("class", "record", "enum", "interface");

    private final String path;
    private final String text;
    private final Language language;
    private final char[] code;
    private final String codeText;
    private final BitSet literals = new BitSet();
    private final BitSet imports = new BitSet();
    private final int[] lineStarts;
    /** 짝이 되는 괄호의 위치이며 짝이 없으면 -1입니다. */
    private final int[] pair;
    /** 그 위치를 감싼 가장 가까운 여는 괄호이며 없으면 -1입니다. */
    private final int[] outer;

    /**
     * @param rank 작을수록 먼저 보여 줍니다.
     * @param line 반드시 들어가야 하는 줄이며 0부터입니다.
     * @param start 블록의 첫 줄이며 0부터입니다.
     * @param end 블록의 끝 줄이며 포함합니다.
     */
    record Found(int rank, int line, int start, int end) {}

    private record Declaration(int position, Found found, int bodyStart, int bodyEnd) {}

    SourceFile(final String path, final String original) {
        this.path = path;
        this.text = original.startsWith("\uFEFF") ? original.substring(1) : original;
        this.language = switch (path.substring(path.lastIndexOf('.') + 1)) {
            case "java", "kt", "kts" -> Language.JAVA;
            case "ts", "tsx", "js" -> Language.SCRIPT;
            case "py" -> Language.PYTHON;
            default -> Language.TEXT;
        };
        this.code = text.toCharArray();
        if (language != Language.TEXT) maskTextAndComments();
        this.codeText = new String(code);
        this.lineStarts = lineStarts(text);
        this.pair = new int[code.length];
        this.outer = new int[code.length];
        pairBrackets();
        if (language != Language.TEXT) markImports();
    }

    /**
     * 순위와 줄 순서로 정렬한 결과입니다. 가져오기 줄에만 있으면 비어 있습니다.
     *
     * @param worst 이 순위보다 나은 것이나 같은 것이 하나도 없으면 블록을 정하지 않고 빈 목록을 돌려줍니다.
     */
    List<Found> find(final CodeSymbol symbol, final int worst) {
        var found = symbol.insideType() ? findInsideType(symbol) : findEverywhere(symbol.name(), worst);
        found.sort((left, right) -> left.rank() != right.rank() ? left.rank() - right.rank() : left.line() - right.line());
        return found;
    }

    int lineCount() {
        return text.isEmpty() ? 0 : lineStarts.length;
    }

    /** 줄바꿈을 뺀 한 줄입니다. */
    String line(final int line) {
        int end = line + 1 < lineStarts.length ? lineStarts[line + 1] : text.length();
        if (end > lineStarts[line] && text.charAt(end - 1) == '\n') end--;
        if (end > lineStarts[line] && text.charAt(end - 1) == '\r') end--;
        return text.substring(lineStarts[line], end);
    }

    /** 이름이 다른 이름의 일부가 아니라 그대로 쓰인 곳을 찾습니다. */
    private static Pattern word(final String name) {
        // 설정 키처럼 -와 .이 든 이름은 -로 이어지는 더 긴 이름과도 구분합니다.
        String joined = name.matches("\\w+") ? "\\w" : "\\w-";
        return Pattern.compile("(?<![" + joined + "])" + Pattern.quote(name) + "(?![" + joined + "])");
    }

    /** 확장자를 뺀 파일 이름입니다. */
    static String baseName(final String path) {
        String file = path.substring(path.lastIndexOf('/') + 1);
        int dot = file.lastIndexOf('.');
        return dot > 0 ? file.substring(0, dot) : file;
    }

    private List<Found> findEverywhere(final String name, final int worst) {
        var types = types(name, 0, code.length);
        var positions = new BitSet();
        var found = new ArrayList<Found>();
        for (var declaration : Stream.concat(types.stream(), functions(name).stream()).toList()) {
            if (positions.get(declaration.position()) || insideAny(types, declaration.position())) continue;
            positions.set(declaration.position());
            found.add(declaration.found());
        }
        boolean named = found.isEmpty() && baseName(path).equals(name);
        var uses = new ArrayList<Integer>();
        for (var use = word(name).matcher(text); use.find(); ) {
            int at = use.start();
            // 클래스 자신의 생성자나 로거 선언은 따로 보여 줄 쓰임이 아닙니다.
            if (!imports.get(at) && !positions.get(at) && !insideAny(types, at)) uses.add(at);
        }
        int best = !found.isEmpty() || named ? DECLARATION : uses.stream().anyMatch(literals::get) ? TEXT_USE : OTHER_USE;
        if (best > worst) return new ArrayList<>();
        for (int at : uses) {
            if (named) {
                found.add(window(DECLARATION, at));
                named = false;
            } else {
                var block = enclosingBlock(at);
                int rank = literals.get(at) ? TEXT_USE : OTHER_USE;
                found.add(block == null ? window(rank, at) : new Found(rank, lineOf(at), block[0], block[1]));
            }
        }
        if (named) found.add(window(DECLARATION, 0));
        return found;
    }

    private static boolean insideAny(final List<Declaration> types, final int position) {
        return types.stream().anyMatch(type -> position > type.bodyStart() && position < type.bodyEnd());
    }

    private List<Found> findInsideType(final CodeSymbol symbol) {
        int from = 0;
        int to = code.length;
        Declaration type = null;
        for (String name : symbol.types()) {
            var types = types(name, from, to);
            if (types.isEmpty()) return new ArrayList<>();
            type = types.getFirst();
            from = Math.max(type.bodyStart(), type.position() + 1);
            to = Math.max(type.bodyEnd(), from);
        }
        if (symbol.member() == null) return new ArrayList<>(List.of(type.found()));
        int body = type.bodyStart();
        int end = to;
        int begin = from;
        var found = new ArrayList<Found>();
        for (var method : functions(symbol.member())) {
            // 안쪽 클래스에 있는 같은 이름의 메서드는 이 클래스의 것이 아닙니다.
            if (language == Language.PYTHON ? method.position() >= begin && method.position() < end
                    : outer[method.position()] == body) found.add(method.found());
        }
        if (found.isEmpty() && Character.isUpperCase(symbol.member().charAt(0))) {
            var inner = types(symbol.member(), from, to);
            if (!inner.isEmpty()) return new ArrayList<>(List.of(inner.getFirst().found()));
            for (var constant = word(symbol.member()).matcher(codeText).region(from, to); constant.find(); ) {
                if (outer[constant.start()] == body) return new ArrayList<>(List.of(window(DECLARATION, constant.start())));
            }
        }
        return found;
    }

    private Found window(final int rank, final int position) {
        int line = lineOf(position);
        return new Found(rank, line, Math.max(0, line - LINES_BEFORE), Math.min(lineStarts.length - 1, line + LINES_AFTER));
    }

    // ---- 선언

    private List<Declaration> types(final String name, final int from, final int to) {
        var found = new ArrayList<Declaration>();
        if (language == Language.TEXT) return found;
        String words = "\\b(class|interface|enum|record|object)\\s+(" + Pattern.quote(name) + ")(?!\\w)";
        if (language == Language.SCRIPT) {
            words += "|(?m:^)(?:export\\s+)?(?:default\\s+)?(?:declare\\s+)?(const|let|var|type)\\s+(" + Pattern.quote(name) + ")(?!\\w)";
        }
        for (var match = Pattern.compile(words).matcher(codeText).region(from, to).useAnchoringBounds(false); match.find(); ) {
            boolean type = match.group(1) != null;
            found.add(type ? type(match.group(1), match.start(2)) : assignment(match.start(4)));
        }
        return found;
    }

    private Declaration type(final String word, final int position) {
        int start = startLine(position);
        if (language == Language.PYTHON) {
            int end = indentedEnd(position);
            int shown = lineOf(position) + 1;
            while (shown <= end && !lineOfCode(shown).matches("\\s*(@.*|(async\\s+)?def\\b.*)")) shown++;
            return new Declaration(position, declared(position, start, shown - 1), position, lineEnd(end));
        }
        int open = bodyOf(position);
        if (open < 0 || pair[open] < 0) {
            int end = open < 0 ? headerEnd(position) : position;
            return new Declaration(position, declared(position, start, lineOf(end)), position, position);
        }
        int end = word.equals("interface") ? pair[open] : fieldsEnd(open, word.equals("enum"));
        return new Declaration(position, declared(position, start, lineOf(end)), open, pair[open]);
    }

    private Declaration assignment(final int position) {
        int end = expressionEnd(position);
        int open = position;
        while (open < end && code[open] != '{') open = isOpen(code[open]) && pair[open] > open ? pair[open] + 1 : open + 1;
        boolean body = open < end && pair[open] > 0;
        return new Declaration(position, declared(position, startLine(position), lineOf(end)),
                body ? open : position, body ? pair[open] : position);
    }

    private Found declared(final int position, final int start, final int end) {
        int line = lineOf(position);
        return new Found(DECLARATION, line, Math.min(start, line), Math.max(end, line));
    }

    private List<Declaration> functions(final String name) {
        var found = new ArrayList<Declaration>();
        if (language == Language.TEXT) return found;
        for (var match = word(name).matcher(codeText); match.find(); ) {
            int at = match.start();
            int end = functionEnd(at, match.end());
            if (end >= 0) found.add(new Declaration(at, declared(at, startLine(at), lineOf(end)), at, end));
        }
        return found;
    }

    /** 그 이름이 메서드·함수 선언이면 선언의 끝 위치이고, 아니면 -1입니다. */
    private int functionEnd(final int start, final int end) {
        int open = skipSpace(end);
        var generic = GENERIC_CALL.matcher(codeText).region(open, code.length);
        if (generic.lookingAt()) open = generic.end() - 1;
        if (open >= code.length || code[open] != '(' || pair[open] < 0) return -1;
        int close = pair[open];
        int before = previous(start);
        String word = before < 0 || !isWord(code[before]) ? "" : wordEndingAt(before);
        if (language == Language.PYTHON) return word.equals("def") ? lineEnd(indentedEnd(start)) : -1;
        if (word.equals("function") || word.equals("fun") || before >= 0 && code[before] == '*' && language == Language.SCRIPT
                && previous(before) >= 0 && wordEndingAt(previous(before)).equals("function")) {
            var body = SCRIPT_BODY.matcher(codeText).region(close + 1, code.length);
            int brace = afterReturnType(body.lookingAt() ? body.end() - 1 : bodyOf(close));
            return brace >= 0 && pair[brace] > 0 ? pair[brace] : expressionEnd(close);
        }
        if (before >= 0 && code[before] == '.' || word.equals("new") || TYPE_WORDS.contains(word)) return -1;
        var body = (language == Language.JAVA ? JAVA_BODY : SCRIPT_BODY).matcher(codeText).region(close + 1, code.length);
        if (body.lookingAt()) {
            int brace = afterReturnType(body.end() - 1);
            return pair[brace] > 0 ? pair[brace] : close;
        }
        if (language != Language.JAVA || before < 0 || NOT_A_TYPE.contains(word)
                || !(isWord(code[before]) || code[before] == '>' || code[before] == ']')) return -1;
        var noBody = JAVA_NO_BODY.matcher(codeText).region(close + 1, code.length);
        return noBody.lookingAt() ? noBody.end() - 1 : -1;
    }

    /** 반환형이 { } 모양이면 그 뒤에 이어지는 본문의 여는 중괄호를 고릅니다. */
    private int afterReturnType(final int brace) {
        if (language != Language.SCRIPT || brace < 0 || pair[brace] < 0) return brace;
        int next = skipSpace(pair[brace] + 1);
        return next < code.length && code[next] == '{' && lineOf(next) == lineOf(pair[brace]) ? next : brace;
    }

    // ---- 쓰인 줄을 감싼 메서드

    /** 첫 줄과 끝 줄이며, 감싼 메서드가 없으면 null입니다. */
    private int[] enclosingBlock(final int position) {
        if (language == Language.TEXT) return null;
        if (language == Language.PYTHON) return enclosingPython(position);
        int own = headerBrace(position);
        int[] block = own < 0 ? null : methodBlock(own);
        // 메서드와 빈 줄로 떨어진 주석은 그 메서드의 것이 아닙니다.
        if (block != null && lineOf(position) < block[0]) block = null;
        for (int brace = outer[position]; block == null && brace >= 0; brace = outer[brace]) {
            if (code[brace] == '{') block = methodBlock(brace);
        }
        return block;
    }

    /** 그 위치가 메서드의 애너테이션·반환형·인자에 있으면 그 메서드의 여는 중괄호입니다. */
    private int headerBrace(final int position) {
        int at = position;
        while (outer[at] >= 0 && code[outer[at]] != '{') {
            if (pair[outer[at]] < 0) return -1;
            at = pair[outer[at]];
        }
        for (; at < code.length; at++) {
            char c = code[at];
            if (c == '{') return at;
            if (c == ';' || c == '}' || c == '\n' && language == Language.SCRIPT) return -1;
            if (isOpen(c)) {
                if (pair[at] < 0) return -1;
                at = pair[at];
            }
        }
        return -1;
    }

    private int[] methodBlock(final int found) {
        int brace = afterReturnType(found);
        if (pair[brace] < 0) return null;
        int headerEnd = brace;
        int last = previous(brace);
        if (language == Language.SCRIPT && last >= 0 && code[last] == '}' && pair[last] >= 0
                && previous(pair[last]) >= 0 && code[previous(pair[last])] == ':') headerEnd = previous(pair[last]);
        // 머리글은 한정된 길이 안에서만 거꾸로 봅니다.
        String header = codeText.substring(Math.max(0, headerEnd - 2_000), headerEnd);
        int base = headerEnd - header.length();
        int anchor = -1;
        Matcher end = PARAMETERS_END.matcher(header);
        if (end.find()) {
            int open = pair[base + end.start()];
            if (open >= 0) {
                var name = LAST_WORD.matcher(codeText.substring(Math.max(0, open - 200), open));
                if (name.find()) {
                    int at = Math.max(0, open - 200) + name.start(1);
                    int before = previous(at);
                    String word = before >= 0 && isWord(code[before]) ? wordEndingAt(before) : "";
                    if (!CONTROL.contains(name.group(1)) && !word.equals("new") && !TYPE_WORDS.contains(word)
                            && !(before >= 0 && code[before] == '.')) anchor = at;
                }
            }
        } else if (language == Language.SCRIPT && (outer[brace] < 0 || code[outer[brace]] == '{')) {
            Matcher arrow = ARROW.matcher(header);
            if (arrow.find()) {
                int at = base + arrow.start();
                if (code[at] == ')') at = pair[at];
                else while (at > 0 && isWord(code[at - 1])) at--;
                if (at >= 0 && ASSIGNED.matcher(codeText.substring(lineStarts[lineOf(at)], at)).find()) anchor = at;
            }
        }
        return anchor < 0 ? null : new int[] {startLine(anchor), lineOf(pair[brace])};
    }

    private int[] enclosingPython(final int position) {
        int indent = indent(lineOf(position));
        for (int line = lineOf(position); line >= 0; line--) {
            String code = lineOfCode(line);
            if (code.isBlank() || line != lineOf(position) && indent(line) >= indent) continue;
            // 여러 줄 인자를 닫는 줄은 들여쓰기가 def와 같으므로 여는 줄로 건너갑니다.
            int first = lineStarts[line] + indent(line);
            if (this.code[first] == ')' && pair[first] >= 0) {
                line = lineOf(pair[first]) + 1;
                continue;
            }
            if (PYTHON_DEF.matcher(code).matches()) {
                int def = lineStarts[line] + indent(line);
                return new int[] {startLine(def), indentedEnd(def)};
            }
            indent = indent(line);
        }
        return null;
    }

    // ---- 블록의 경계

    /** 선언 위의 주석과 애너테이션까지 포함한 첫 줄입니다. */
    private int startLine(final int position) {
        int line = lineOf(position);
        if (language != Language.JAVA) {
            while (line > 0 && !line(line - 1).isBlank() && (lineOfCode(line - 1).isBlank()
                    || lineOfCode(line - 1).stripLeading().startsWith("@"))) line--;
            return line;
        }
        int at = position - 1;
        for (; at >= 0; at--) {
            char c = code[at];
            if (c == ';' || c == '{' || c == '}' || c == '(') break;
            if ((c == ')' || c == ']') && pair[at] >= 0) at = pair[at];
            if (c == '\n' && line(lineOf(at)).isBlank()) break;
        }
        // 앞 문장과 같은 줄에 있는 주석은 앞 문장의 것입니다.
        int first = at < 0 ? 0 : lineOf(at);
        if (at >= 0 && first < line && codeText.substring(at + 1, lineStarts[first + 1]).isBlank()) first++;
        while (first < line && line(first).isBlank()) first++;
        return first;
    }

    /** 이름 뒤에서 처음 만나는 본문의 여는 중괄호입니다. 본문이 없으면 -1입니다. */
    private int bodyOf(final int position) {
        for (int at = position; at < code.length; at++) {
            char c = code[at];
            if (c == '{') return at;
            if (c == ';' || c == '}' || c == ')' && at != position) return -1;
            if (c == '\n' && lineOf(at) + 1 < lineStarts.length && line(lineOf(at) + 1).isBlank()) return -1;
            if (c == '(') {
                if (pair[at] < 0) return -1;
                at = pair[at];
            }
        }
        return -1;
    }

    private int headerEnd(final int position) {
        int at = position;
        while (at + 1 < code.length && code[at] != ';' && !(code[at] == '\n' && line(lineOf(at + 1)).isBlank())) {
            at = code[at] == '(' && pair[at] > at ? pair[at] : at + 1;
        }
        return code[at] == '\n' ? at - 1 : at;
    }

    /** 본문에서 첫 메서드나 안쪽 클래스가 나오기 전의 마지막 필드까지입니다. 전부 필드면 본문 끝입니다. */
    private int fieldsEnd(final int open, final boolean constantsFirst) {
        int end = open;
        boolean constants = constantsFirst;
        boolean assigned = false;
        for (int at = open + 1; at < pair[open]; at++) {
            char c = code[at];
            if (c == ';') {
                end = at;
                constants = false;
                assigned = false;
            } else if (c == '=') {
                assigned = true;
            } else if (language == Language.SCRIPT && c == '\n' && previous(at) > end && endsHere(at)) {
                end = previous(at);
                assigned = false;
            } else if (c == '{' && !constants && !assigned) {
                return end;
            }
            if (isOpen(c) && pair[at] > at) at = pair[at];
        }
        return pair[open];
    }

    /** 세미콜론이 없어도 되는 언어에서 대입문이 끝나는 위치입니다. */
    private int expressionEnd(final int position) {
        for (int at = position; at < code.length; at++) {
            char c = code[at];
            if (c == ';') return at;
            if (c == '}' || c == ')' && at != position || c == ']') return previous(at);
            if (c == '\n' && endsHere(at)) return previous(at);
            if (isOpen(c) && pair[at] > at) at = pair[at];
        }
        return Math.max(position, previous(code.length));
    }

    /** 줄 끝에서 문장이 끝났는지입니다. 연산자로 끝나거나 다음 줄이 연산자로 시작하면 이어집니다. */
    private boolean endsHere(final int newline) {
        int before = previous(newline);
        int after = skipSpace(newline);
        if (before < 0 || "=,|&?:+-*<.([{".indexOf(code[before]) >= 0) return false;
        if (code[before] == '>' && before > 0 && code[before - 1] == '=') return false;
        return after >= code.length || "=|&?:+*.{".indexOf(code[after]) < 0;
    }

    /** 들여쓰기로 정한 블록의 마지막 줄입니다. */
    private int indentedEnd(final int position) {
        int first = lineOf(position);
        int indent = indent(first);
        int line = first;
        for (int at = position; at < code.length && lineOf(at) == line; at++) {
            if (code[at] == '(' && pair[at] > at) {
                at = pair[at];
                line = lineOf(at);
            }
        }
        int end = line;
        for (int next = line + 1; next < lineStarts.length; next++) {
            if (lineOfCode(next).isBlank()) continue;
            if (indent(next) <= indent) break;
            end = next;
        }
        return end;
    }

    // ---- 글자 단위 도우미

    private int lineOf(final int position) {
        int found = Arrays.binarySearch(lineStarts, position);
        return found >= 0 ? found : -found - 2;
    }

    private int lineEnd(final int line) {
        return line + 1 < lineStarts.length ? lineStarts[line + 1] - 1 : code.length;
    }

    private String lineOfCode(final int line) {
        return codeText.substring(lineStarts[line], lineEnd(line));
    }

    private int indent(final int line) {
        String code = lineOfCode(line);
        return code.length() - code.stripLeading().length();
    }

    private int previous(final int position) {
        int at = position - 1;
        while (at >= 0 && Character.isWhitespace(code[at])) at--;
        return at;
    }

    private int skipSpace(final int position) {
        int at = position;
        while (at < code.length && Character.isWhitespace(code[at])) at++;
        return at;
    }

    private String wordEndingAt(final int last) {
        int first = last;
        while (first > 0 && isWord(code[first - 1])) first--;
        return new String(code, first, last + 1 - first);
    }

    private static boolean isWord(final char c) {
        return Character.isLetterOrDigit(c) || c == '_' || c == '$';
    }

    private static boolean isOpen(final char c) {
        return c == '(' || c == '[' || c == '{';
    }

    private static int[] lineStarts(final String text) {
        var starts = new ArrayList<Integer>(List.of(0));
        for (int at = text.indexOf('\n'); at >= 0 && at + 1 < text.length(); at = text.indexOf('\n', at + 1)) starts.add(at + 1);
        return starts.stream().mapToInt(Integer::intValue).toArray();
    }

    // ---- 구조 읽기

    private void pairBrackets() {
        Arrays.fill(pair, -1);
        var open = new ArrayDeque<Integer>();
        for (int at = 0; at < code.length; at++) {
            char c = code[at];
            char opener = c == ')' ? '(' : c == ']' ? '[' : c == '}' ? '{' : 0;
            // 짝이 어긋난 괄호는 버리고, 짝이 되는 여는 괄호까지 되돌아갑니다.
            if (opener != 0 && open.stream().anyMatch(before -> code[before] == opener)) {
                while (code[open.peek()] != opener) open.pop();
                pair[at] = open.pop();
                pair[pair[at]] = at;
            }
            outer[at] = open.isEmpty() ? -1 : open.peek();
            if (isOpen(c)) open.push(at);
        }
    }

    private void markImports() {
        for (var match = IMPORT.matcher(codeText); match.find(); ) {
            int end = match.end();
            while (end < code.length && code[end] != '\n' && code[end] != ';') {
                end = isOpen(code[end]) && pair[end] > end ? pair[end] : end + 1;
            }
            imports.set(match.start(), end);
        }
    }

    private void maskTextAndComments() {
        // 템플릿 문자열 안의 ${ } 마다 그 안에서 열린 중괄호 수를 셉니다.
        var templates = new ArrayDeque<Integer>();
        int at = 0;
        while (at < code.length) {
            char c = code[at];
            if (language == Language.PYTHON ? c == '#' : text.startsWith("//", at)) {
                at = mask(at, endOfLine(at));
            } else if (language != Language.PYTHON && text.startsWith("/*", at)) {
                int end = text.indexOf("*/", at + 2);
                at = mask(at, end < 0 ? code.length : end + 2);
            } else if (language != Language.SCRIPT && (text.startsWith("\"\"\"", at) || text.startsWith("'''", at))) {
                at = maskLiteral(at, 3, text.substring(at, at + 3), code.length);
            } else if (c == '"' || c == '\'') {
                at = maskLiteral(at, 1, String.valueOf(c), endOfLine(at));
            } else if (language == Language.SCRIPT && c == '`') {
                at = maskTemplate(at + 1, templates);
            } else if (language == Language.SCRIPT && c == '/' && startsRegex(at)) {
                at = maskLiteral(at, 1, "/", endOfLine(at));
            } else if (!templates.isEmpty() && c == '}' && templates.peek() == 0) {
                templates.pop();
                at = maskTemplate(at + 1, templates);
            } else {
                if (!templates.isEmpty() && c == '{') templates.push(templates.pop() + 1);
                if (!templates.isEmpty() && c == '}') templates.push(templates.pop() - 1);
                at++;
            }
        }
    }

    /** 따옴표는 남기고 내용만 지웁니다. 닫히지 않으면 한계까지만 문자열로 봅니다. */
    private int maskLiteral(final int start, final int quoteLength, final String quote, final int limit) {
        int at = start + quoteLength;
        while (at < limit && !text.startsWith(quote, at)) at += text.charAt(at) == '\\' ? 2 : 1;
        int end = Math.min(at, limit);
        mask(start + quoteLength, end);
        literals.set(start + quoteLength, end);
        return Math.min(end + quoteLength, Math.max(limit, end));
    }

    private int maskTemplate(final int start, final ArrayDeque<Integer> templates) {
        int at = start;
        while (at < code.length && text.charAt(at) != '`' && !text.startsWith("${", at)) at += text.charAt(at) == '\\' ? 2 : 1;
        int end = Math.min(at, code.length);
        mask(start, end);
        literals.set(start, end);
        if (end == code.length || text.charAt(end) == '`') return end + 1;
        templates.push(0);
        return end + 2;
    }

    /** 나눗셈이 아니라 정규식의 시작인지입니다. 정규식은 값이 올 자리에만 옵니다. */
    private boolean startsRegex(final int at) {
        int before = previous(at);
        if (before >= 0 && "(,=:[!&|?;".indexOf(code[before]) < 0 && !wordEndingAt(before).equals("return")) return false;
        int end = at + 1;
        int limit = endOfLine(at);
        while (end < limit && text.charAt(end) != '/') end += text.charAt(end) == '\\' ? 2 : 1;
        return end < limit;
    }

    private int mask(final int start, final int end) {
        for (int at = start; at < end; at++) {
            if (code[at] != '\n') code[at] = ' ';
        }
        return end;
    }

    private int endOfLine(final int at) {
        int end = text.indexOf('\n', at);
        return end < 0 ? code.length : end;
    }
}
