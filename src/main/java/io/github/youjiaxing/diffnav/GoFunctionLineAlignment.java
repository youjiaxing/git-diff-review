package io.github.youjiaxing.diffnav;

import com.intellij.diff.comparison.*;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import java.util.*;
import java.util.regex.Pattern;

/** Keeps native line matching within uniquely named, ordered Go functions. Never changes source bytes. */
final class GoFunctionLineAlignment {
    private static final String ID = "[\\p{L}_][\\p{L}\\p{N}_]*";
    private static final Pattern FUNC_TOKEN = Pattern.compile("^\\s*func\\b");
    private static final Pattern ANONYMOUS_TYPE = Pattern.compile("\\b(?:struct|interface)\\b");
    private static final Pattern FUNCTION = Pattern.compile("^\\s*func\\s+(?:\\(\\s*" + ID
            + "\\s+\\*?(" + ID + ")(?:\\[[^]\\r\\n]*]\\s*)?\\s*\\)\\s*)?(" + ID
            + ")\\s*(?:\\[[^]\\r\\n]*]\\s*)?\\(");
    private record Function(String key, int first, int last) {}
    private record Tagged(String text, List<String> keys, List<Integer> sourceLines) {
        int sourceLine(int taggedLine) { return sourceLines.get(Math.min(taggedLine, sourceLines.size() - 1)); }
    }

    static List<SelectedLines.Change> changes(List<String> before, List<String> after) {
        if (before.size() > 10_000 || after.size() > 10_000) return null;
        Tagged old = tag(before), wanted = tag(after);
        if (old == null || wanted == null) return null;
        var oldKeys = new HashSet<>(old.keys); var newKeys = new HashSet<>(wanted.keys);
        var oldCommon = old.keys.stream().filter(newKeys::contains).toList();
        var newCommon = wanted.keys.stream().filter(oldKeys::contains).toList();
        // Reordering and duplicate identities cannot establish one safe insertion location.
        if (oldCommon.isEmpty() || !oldCommon.equals(newCommon)) return null;
        try {
            return new ComparisonManagerImpl().compareLines(old.text, wanted.text, ComparisonPolicy.DEFAULT,
                    new EmptyProgressIndicator(com.intellij.openapi.application.ModalityState.nonModal())).stream().map(f -> new SelectedLines.Change(
                            old.sourceLine(f.getStartLine1()), old.sourceLine(f.getEndLine1()),
                            wanted.sourceLine(f.getStartLine2()), wanted.sourceLine(f.getEndLine2())))
                    .filter(c -> c.baseStart() != c.baseEnd() || c.desiredStart() != c.desiredEnd()).toList();
        } catch (com.intellij.diff.comparison.DiffTooBigException tooBig) { return null; }
    }

    private static Tagged tag(List<String> lines) {
        if (lines.stream().mapToLong(String::length).sum() > 2_000_000) return null;
        var lexer = new Lexer();
        var functions = new ArrayList<Function>();
        var keys = new HashSet<String>();
        boolean[] comments = new boolean[lines.size()];
        int depth = 0, first = -1;
        String active = null;
        Header header = null;
        for (int i = 0; i < lines.size(); i++) {
            comments[i] = lexer.quote == 0 && !lexer.block && lines.get(i).stripLeading().startsWith("//");
            String clean = lexer.clean(lines.get(i));
            if (clean == null) return null;
            int parameterStart = 0;
            if (active != null && header != null && FUNC_TOKEN.matcher(clean).find()) return null;
            if (active == null && depth == 0 && FUNC_TOKEN.matcher(clean).find()) {
                var match = FUNCTION.matcher(clean);
                if (!match.find()) return null;
                parameterStart = match.end();
                header = new Header();
                active = Objects.toString(match.group(1), "") + "." + match.group(2);
                if (!keys.add(active)) return null;
                first = i;
                while (first > 0 && comments[first - 1]) first--;
            }
            if (header != null) {
                int opening = header.advance(clean, parameterStart);
                if (opening < 0) return null;
                if (opening > 0) header = null;
            }
            for (int j = 0; j < clean.length(); j++) {
                if (clean.charAt(j) == '{') depth++;
                else if (clean.charAt(j) == '}') depth--;
                if (depth < 0 || depth > 256) return null;
            }
            if (active != null && header == null && depth == 0) {
                functions.add(new Function(active, first, i + 1)); active = null;
            }
        }
        if (active != null || header != null || depth != 0 || lexer.quote != 0 || lexer.block || functions.isEmpty()) return null;
        String[] owners = new String[lines.size()]; Arrays.fill(owners, "top");
        for (var function : functions) {
            Arrays.fill(owners, function.first, function.last, "function:" + function.key);
            for (int i = function.last; i < lines.size() && lines.get(i).isBlank(); i++) owners[i] = "after:" + function.key;
        }
        var text = new StringBuilder();
        var sourceLines = new ArrayList<Integer>(); sourceLines.add(0);
        int opening = 0, closing = 0;
        for (int i = 0; i <= lines.size(); i++) {
            if (closing < functions.size() && functions.get(closing).last == i) {
                text.append("end:").append(functions.get(closing++).key).append('\n'); sourceLines.add(i);
            }
            if (opening < functions.size() && functions.get(opening).first == i) {
                text.append("begin:").append(functions.get(opening++).key).append('\n'); sourceLines.add(i);
            }
            if (i < lines.size()) {
                String line = lines.get(i);
                boolean newline = line.endsWith("\n");
                text.append(owners[i]).append(newline ? ":eol\u0001" : ":eof\u0001")
                        .append(newline ? line.substring(0, line.length() - 1) : line).append('\n');
                sourceLines.add(i + 1);
            }
        }
        return new Tagged(text.toString(), functions.stream().map(Function::key).toList(), sourceLines);
    }

    private static final class Header {
        int parentheses = 1, brackets;
        int advance(String line, int parameters) {
            for (int i = parameters; i < line.length(); i++) {
                switch (line.charAt(i)) {
                    case '(' -> parentheses++;
                    case ')' -> parentheses--;
                    case '[' -> brackets++;
                    case ']' -> brackets--;
                    case '{' -> {
                        // Anonymous parameter/result types need a real Go parser. Never treat
                        // their braces as the body, including across multiple header lines.
                        return parentheses == 0 && brackets == 0
                                && !ANONYMOUS_TYPE.matcher(line.substring(parameters, i)).find() ? i + 1 : -1;
                    }
                }
                if (parentheses < 0 || brackets < 0) return -1;
            }
            if (ANONYMOUS_TYPE.matcher(line.substring(parameters)).find()) return -1;
            // Go inserts a semicolon after a closed signature; its body cannot start next line.
            return parentheses == 0 && brackets == 0 ? -1 : 0;
        }
    }

    /** Masks comments/literals before examining braces or declarations; raw strings can span lines. */
    private static final class Lexer {
        char quote;
        boolean block, escaped;
        String clean(String line) {
            char[] code = line.toCharArray();
            Arrays.fill(code, ' ');
            for (int i = 0; i < line.length(); i++) {
                char ch = line.charAt(i), next = i + 1 < line.length() ? line.charAt(i + 1) : 0;
                if (block) { if (ch == '*' && next == '/') { block = false; i++; } continue; }
                if (quote != 0) {
                    if (quote != '`' && (ch == '\n' || ch == '\r')) return null;
                    if (escaped) escaped = false;
                    else if (ch == '\\' && quote != '`') escaped = true;
                    else if (ch == quote) quote = 0;
                    continue;
                }
                if (ch == '/' && next == '/') break;
                if (ch == '/' && next == '*') { block = true; i++; }
                else if (ch == '"' || ch == '\'' || ch == '`') quote = ch;
                else code[i] = ch;
            }
            return new String(code);
        }
    }
}
