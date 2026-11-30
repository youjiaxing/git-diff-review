package io.github.youjiaxing.diffnav.smoke;

import com.intellij.diff.editor.DiffEditorViewerFileEditor;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.ide.DataManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.*;
import git4idea.index.GitStageTracker;
import git4idea.index.ui.GitStageDiffRequestProcessor;
import io.github.youjiaxing.diffnav.*;
import java.awt.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import javax.swing.*;

/** Source and Diff UI regression in a disposable repository; never reads or writes business INDEX. */
final class PartialMethodChecks {
    private final Project project;
    private final BiConsumer<Boolean, String> check;
    private final String before, local, method, expected;
    private final String ambiguousBefore = "func same() {\n a\n b\n keep\n}\n";
    private final String ambiguousLocal = "func same() {\n v\n A\n B\n keep\n}\n";
    private int step, ticks, selectedStart, selectedEnd, caret;
    private Editor source;
    private VirtualFile file;
    private GitStageDiffRequestProcessor stage;
    private String unrelated;

    PartialMethodChecks(Project project, BiConsumer<Boolean, String> check) {
        this.project = project; this.check = check;
        before = resource("index"); local = resource("local");
        int first = local.indexOf("// GetAccountAgeDays"), end = local.indexOf("\n\n// GetLottery", first) + 2;
        method = local.substring(first, end);
        expected = before.replace("func (s *profileStateSnapshot) Next()", method + "func (s *profileStateSnapshot) Next()");
    }

    boolean tick() throws Exception {
        if (++ticks > 220) throw new AssertionError("Partial method timeout step=" + step + " reason=" + project.getService(StageNavigationService.class).getLastReason());
        var manager = FileEditorManager.getInstance(project);
        if (step == 0) {
            Files.writeString(path("partial-method.go"), before.replace("return 1", "return 0"));
            git("add", "partial-method.go"); git("commit", "-m", "partial method baseline", "--only", "--", "partial-method.go");
            Files.writeString(path("partial-method.go"), before); git("add", "partial-method.go");
            Files.writeString(path("partial-method.go"), local);
            Files.writeString(path("method-unrelated.txt"), "unrelated staged data\n"); git("add", "method-unrelated.txt");
            unrelated = git("show", ":method-unrelated.txt");
            file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path("partial-method.go"));
            source = manager.openTextEditor(new OpenFileDescriptor(project, file), true);
            var repository = git4idea.repo.GitRepositoryManager.getInstance(project).getRepositoryForFileQuick(file);
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(repository::update);
            GitStageTracker.getInstance(project).updateTrackerState(); next();
        } else if (step == 1) {
            if (!sourceReady() || ticks < 8) return false;
            select(source, method); selectedStart = source.getSelectionModel().getSelectionStart();
            selectedEnd = source.getSelectionModel().getSelectionEnd(); caret = source.getCaretModel().getOffset(); next();
        } else if (step == 2) {
            if (!sourceReady() || !SelectionUxChecks.enabled(source, "DiffNavigation.SelectedLines")) return false;
            var plans = (Map<?, ?>) field(field(binding(), "ready"), "plans");
            var plan = plans.values().iterator().next();
            var result = (SelectedLines.Result) field(plan, "result");
            check.accept(result.text().equals(expected) && !result.needsPreview(), "source method selection has exact isolated Stage plan without guessed replacement");
            check.accept(selectionPopup() != null && selectionPopup().isVisible(), "source method selection exposes nearby Stage");
            SelectionUxChecks.invokeWhenReady("DiffNavigation.SelectedLines", source); next();
        } else if (step == 3) {
            if (!index("partial-method.go").equals(expected) || !sourceReady()) return false;
            check.accept(source.getDocument().getText().equals(local) && Files.readString(path("partial-method.go")).equals(local), "source Stage preserves all local code and excludes other method edits from INDEX");
            check.accept(unrelated.equals(index("method-unrelated.txt")), "method Stage preserves unrelated staged entry");
            check.accept(source.getCaretModel().getOffset() == caret && source.getSelectionModel().getSelectionStart() == selectedStart
                    && source.getSelectionModel().getSelectionEnd() == selectedEnd, "method Stage preserves source caret and selection");
            if (!SelectionUxChecks.invokeWhenReady("DiffNavigation.SelectedLines", source)) return false;
            next();
        } else if (step == 4) {
            if (!index("partial-method.go").equals(before) || !sourceReady()) return false;
            check.accept(source.getDocument().getText().equals(local), "source Unstage removes only new method and preserves earlier staged Next change");
            action("Git.Stage.Compare.Local.Staged", source); next();
        } else if (step == 5) {
            for (var editor : manager.getAllEditors()) if (editor instanceof DiffEditorViewerFileEditor diff && diff.getEditorViewer() instanceof GitStageDiffRequestProcessor p) stage = p;
            if (!diffReady(before)) return false;
            select(two().getEditor2(), method); next();
        } else if (step == 6) {
            if (!SelectionUxChecks.invokeWhenReady("DiffNavigation.SelectedLines", two().getEditor2())) return false;
            next();
        } else if (step == 7) {
            if (!diffReady(expected)) return false;
            check.accept(index("partial-method.go").equals(expected) && Files.readString(path("partial-method.go")).equals(local), "native Diff toolbar stages only selected method and refreshes exact INDEX");
            select(two().getEditor1(), method); next();
        } else if (step == 8) {
            if (!SelectionUxChecks.invokeWhenReady("DiffNavigation.SelectedLines", two().getEditor1())) return false;
            next();
        } else if (step == 9) {
            if (!diffReady(before)) return false;
            check.accept(index("partial-method.go").equals(before) && unrelated.equals(index("method-unrelated.txt")), "native INDEX-side Unstage retains other staged data");
            Files.writeString(path("ambiguous-method.go"), ambiguousBefore); git("add", "ambiguous-method.go");
            git("commit", "-m", "ambiguous method baseline", "--only", "--", "ambiguous-method.go");
            Files.writeString(path("ambiguous-method.go"), ambiguousLocal);
            file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path("ambiguous-method.go"));
            source = manager.openTextEditor(new OpenFileDescriptor(project, file), true);
            GitStageTracker.getInstance(project).updateTrackerState(); next();
        } else if (step == 10) {
            if (!sourceReady() || ticks < 8) return false;
            select(source, " A\n"); next();
        } else if (step == 11) {
            if (!sourceReady()) return false;
            var ready = field(binding(), "ready");
            if (((String) field(ready, "selectionIssue")).isBlank() || selectionPopup() == null || !selectionPopup().isVisible()) return false;
            check.accept(labels(selectionPopup().getContent()).contains("Stage 范围不明确"), "unresolved replacement shows its reason next to source selection");
            check.accept(((Map<?, ?>) field(ready, "plans")).isEmpty(), "ambiguous replacement exposes no executable Stage plan");
            check.accept(index("ambiguous-method.go").equals(ambiguousBefore) && Files.readString(path("ambiguous-method.go")).equals(ambiguousLocal)
                    && source.getDocument().getText().equals(ambiguousLocal), "unresolved replacement leaves INDEX disk and document unchanged");
            check.accept(SwingUtilities.isDescendingFrom(KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner(), source.getContentComponent())
                    && source.getSelectionModel().getSelectedText().equals(" A\n"), "unresolved notice preserves focus and exact selection");
            select(source, " keep\n"); next();
        } else if (step == 12) {
            if (!sourceReady() || ticks < 8) return false;
            check.accept(selectionPopup() == null, "unchanged source selection does not show failure notice");
            return true;
        }
        return false;
    }

    private void next() { step++; ticks = 0; }
    private Path path(String name) { return Path.of(project.getBasePath(), name); }
    private TwosideTextDiffViewer two() { return (TwosideTextDiffViewer) stage.getActiveViewer(); }
    private boolean diffReady(String expected) {
        return stage != null && stage.getActiveViewer() instanceof TwosideTextDiffViewer two && !two.hasPendingRediff()
                && two.getEditor1().getDocument().getText().equals(expected);
    }
    private Object binding() throws Exception {
        var service = project.getService(SourceStagingService.class);
        return ((Map<?, ?>) field(service, "bindings")).get(source);
    }
    private boolean sourceReady() throws Exception {
        var b = binding(); if (b == null || (boolean) field(b, "busy")) return false;
        var ready = field(b, "ready"); if (ready == null) return false;
        var ticket = field(ready, "ticket");
        var current = ticket.getClass().getDeclaredMethod("current"); current.setAccessible(true);
        return (boolean) current.invoke(ticket);
    }
    private com.intellij.openapi.ui.popup.JBPopup selectionPopup() throws Exception {
        var b = binding(); var toolbar = b == null ? null : field(b, "selectionToolbar");
        return toolbar == null ? null : (com.intellij.openapi.ui.popup.JBPopup) field(toolbar, "popup");
    }
    private static String labels(Component component) {
        String text = component instanceof JLabel label ? label.getText() : "";
        if (component instanceof Container parent) for (var child : parent.getComponents()) text += labels(child);
        return text;
    }
    private static void select(Editor editor, String text) {
        int first = editor.getDocument().getText().indexOf(text);
        if (first < 0) throw new AssertionError("Missing selection text");
        editor.getCaretModel().moveToOffset(first + text.length() - 1);
        editor.getSelectionModel().setSelection(first, first + text.length());
    }
    private void action(String id, Editor editor) {
        com.intellij.openapi.actionSystem.ex.ActionUtil.invokeAction(com.intellij.openapi.actionSystem.ActionManager.getInstance().getAction(id),
                DataManager.getInstance().getDataContext(editor.getContentComponent()), "PartialMethodSmoke", null, null);
    }
    private String index(String name) throws Exception { return git("show", ":" + name); }
    private String git(String... args) throws Exception {
        var command = new java.util.ArrayList<>(List.of("git", "-C", project.getBasePath())); command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new AssertionError(out);
        return out.replace("\r\n", "\n");
    }
    private static Object field(Object object, String name) throws Exception { var field = object.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(object); }
    private static String resource(String name) {
        try (var stream = PartialMethodChecks.class.getResourceAsStream("/partial-method/" + name + ".go.txt")) {
            if (stream == null) throw new IllegalStateException("Missing method fixture");
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        } catch (Exception error) { throw new IllegalStateException(error); }
    }
}
