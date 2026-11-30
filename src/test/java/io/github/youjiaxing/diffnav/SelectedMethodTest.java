package io.github.youjiaxing.diffnav;

import java.nio.charset.StandardCharsets;

/** Regression for native line matches that cross two different Go methods. */
public final class SelectedMethodTest {
    private static int passed;
    public static void main(String[] args) throws Exception {
        String before = resource("index"), local = resource("local");
        int first = local.indexOf("// GetAccountAgeDays"), last = local.indexOf("\n\n// GetLottery", first) + 2;
        int start = SelectedLines.lines(local.substring(0, first)).size();
        int end = start + SelectedLines.lines(local.substring(first, last)).size();
        String method = local.substring(first, last);
        String expected = before.replace("func (s *profileStateSnapshot) Next()", method + "func (s *profileStateSnapshot) Next()");
        var changes = SelectedReplacementTest.changes(before, local);
        var result = SelectedLines.apply(before, true, local, true, changes, true, start, end);
        check(result.changed() && !result.unresolved() && result.text().equals(expected), "only selected method enters INDEX");
        check(!result.needsPreview(), "unique function insertion needs no guessed replacement preview");
        var kept = result.baseOrigins().stream().filter(i -> i >= 0).toList();
        check(kept.equals(java.util.stream.IntStream.range(0, SelectedLines.lines(before).size()).boxed().toList()), "all original line byte origins survive");
        var unstage = SelectedLines.apply(local, true, before, true, SelectedReplacementTest.changes(local, before), false, start, end);
        check(unstage.changed() && !unstage.unresolved() && unstage.text().equals(local.replace(method, "")),
                "reverse Unstage removes only selected method and keeps other staged method edits");
        int stagedStart = SelectedLines.lines(before.substring(0, before.indexOf("func (s *profileStateSnapshot) Next()"))).size();
        var undo = SelectedLines.apply(expected, true, before, true, SelectedReplacementTest.changes(expected, before), false,
                stagedStart, stagedStart + end - start);
        check(undo.text().equals(before), "isolated method Stage round trips exactly");
        var sourceRange = SourceLineMapping.toIndex(expected, local, SelectedReplacementTest.changes(expected, local), start, end);
        check(sourceRange != null && sourceRange.start() == stagedStart && sourceRange.end() == stagedStart + end - start,
                "source Unstage maps unchanged method and its separator despite native cross-method blank matching");
        String head = before.replace("return 1", "return 0");
        var stagedChanges = SelectedReplacementTest.changes(expected, head);
        check(SourceLineMapping.containsStaged(SelectedReplacementTest.changes(expected, local), stagedChanges, start, end), "source classifies the selected new method as staged");
        var sourceUnstage = SelectedLines.apply(expected, true, head, true, stagedChanges, false, stagedStart, stagedStart + end - start);
        check(sourceUnstage.changed() && !sourceUnstage.unresolved() && sourceUnstage.text().equals(before),
                "source Unstage keeps unrelated staged Next edit; result=" + sourceUnstage + " staged=" + stagedChanges);
        int oneLine = start + 16;
        var line = SelectedLines.apply(before, true, local, true, changes, true, oneLine, oneLine + 1);
        String onlyLine = SelectedLines.lines(local).get(oneLine);
        check(line.changed() && !line.unresolved() && line.text().equals(before.replace("func (s *profileStateSnapshot) Next()",
                onlyLine + "func (s *profileStateSnapshot) Next()")), "partial newly inserted method remains literal selected rows only");
        for (String prefix : java.util.List.of("const raw = `\nfunc fake() {\n}\n`\n\n",
                "/*\nfunc fake() {\n}\n*/\n\n", "var quoted = \"} func fake() {\"\nvar runeValue = '}'\n\n",
                "func (s *otherState) GetRegionGroupType() int { return 0 }\n\n")) {
            int shift = SelectedLines.lines(prefix).size();
            var prefixed = SelectedLines.apply(prefix + before, true, prefix + local, true,
                    SelectedReplacementTest.changes(prefix + before, prefix + local), true, start + shift, end + shift);
            check(!prefixed.unresolved() && prefixed.text().equals(prefix + expected), "literal/comment/other receiver cannot falsify function boundaries");
        }
        String duplicate = "func (s *profileStateSnapshot) GetRegionGroupType() int { return 0 }\n";
        check(GoFunctionLineAlignment.changes(SelectedLines.lines(duplicate + before), SelectedLines.lines(duplicate + local)) == null,
                "duplicate receiver/name identities remain rejected");
        String reordered = local.replace("func (s *profileStateSnapshot) Next() int { return 1 }\n", "");
        reordered = "func (s *profileStateSnapshot) Next() int { return 1 }\n" + reordered;
        check(GoFunctionLineAlignment.changes(SelectedLines.lines(before), SelectedLines.lines(reordered)) == null, "reordered common methods cannot anchor fallback");
        String multiline = "func multi(\n v int,\n) {}\n";
        var multi = SelectedLines.apply(multiline + before, true, multiline + local, true,
                SelectedReplacementTest.changes(multiline + before, multiline + local), true, start + 3, end + 3);
        check(!multi.unresolved() && multi.text().equals(multiline + expected), "ordinary multiline parameters do not disable safe method alignment");
        check(GoFunctionLineAlignment.changes(SelectedLines.lines(before + "/* unfinished"), SelectedLines.lines(local)) == null,
                "unterminated comment cannot establish structure");
        for (String complex : java.util.List.of("func complex(a interface{ M() },\n b int,\n) {\n println(3)\n}\n",
                "func complex() interface{\n M()\n} {\n return nil\n}\n",
                "func complex(a struct{ M int }) { println(3) }\n"))
            check(GoFunctionLineAlignment.changes(SelectedLines.lines(complex + before), SelectedLines.lines(complex + local)) == null,
                    "inline interface/struct braces and multiline signature cannot masquerade as function body");
        String inside = "func same() {\n a\n b\n keep\n}\n", changed = "func same() {\n v\n A\n B\n keep\n}\n";
        var ambiguous = SelectedLines.apply(inside, true, changed, true, SelectedReplacementTest.changes(inside, changed), true, 2, 3);
        check(ambiguous.unresolved() && !ambiguous.changed() && ambiguous.text().equals(inside), "ambiguous replacement inside one method still rejects atomically");
        var full = SelectedLines.apply(before, true, local, true, changes, true, 0, Integer.MAX_VALUE);
        check(full.text().equals(local), "complete native operation still produces exact full text");
        String tabBefore = "package p\n\nfunc\tA() {\n\tprintln(3)\n\tprintln(2)\n}\n\nfunc Z() {}\n";
        String tabAfter = "package p\n\nfunc A() {\n\treturn\n\treturn\n}\n\nfunc B() {\n\tprintln(3)\n\treturn\n}\n\nfunc Z() {}\n";
        String b = "func B() {\n\tprintln(3)\n\treturn\n}\n\n";
        var tab = SelectedLines.apply(tabBefore, true, tabAfter, true, SelectedReplacementTest.changes(tabBefore, tabAfter), true, 7, 12);
        check(tab.changed() && !tab.unresolved() && !tab.needsPreview() && tab.text().equals(tabBefore.replace("func Z()", b + "func Z()")),
                "func TAB cannot delete original function body or nest selected new function");
        String complexBefore = "package p\n\nfunc A(x interface{ M() },\n y int) {\n"
                + "\tif true {\n\t\treturn\n\t}\n\tx := 1\n\t_ = x\n}\n\nfunc Z() {}\n";
        String complexAfter = "package p\n\nfunc A() {\n\tif true {\n\t\treturn\n\t}\n\tprintln(1)\n}\n\n"
                + "func B(x interface{ M() },\n y int) {\n\tprintln(3)\n\tprintln(3)\n}\n\nfunc Z() {}\n";
        var complex = SelectedLines.apply(complexBefore, true, complexAfter, true,
                SelectedReplacementTest.changes(complexBefore, complexAfter), true, 9, 15);
        check(complex.unresolved() && !complex.changed() && complex.text().equals(complexBefore),
                "anonymous parameter type rejects structural fallback atomically without deleting original body");
        String rawBefore = "package p\nconst raw = `value\n// closing`\nfunc Z() {}\n";
        String rawAfter = rawBefore.replace("func Z()", b + "func Z()");
        var rawChanges = GoFunctionLineAlignment.changes(SelectedLines.lines(rawBefore), SelectedLines.lines(rawAfter));
        check(rawChanges != null && SelectedLines.apply(rawBefore, true, rawAfter, true, rawChanges, true, 3, 8).text().equals(rawAfter),
                "raw-string terminator beginning with slashes is not borrowed as function documentation");
        System.out.println("SelectedMethodTest: " + passed + " checks passed");
    }
    static String resource(String name) throws Exception {
        try (var stream = SelectedMethodTest.class.getResourceAsStream("/partial-method/" + name + ".go.txt")) {
            if (stream == null) throw new IllegalStateException("Missing method fixture " + name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); passed++; }
}
