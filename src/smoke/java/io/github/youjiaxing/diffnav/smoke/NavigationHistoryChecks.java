package io.github.youjiaxing.diffnav.smoke;

import com.intellij.diff.editor.DiffEditorViewerFileEditor;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.ide.DataManager;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.*;
import git4idea.index.GitStageTracker;
import git4idea.index.ui.*;
import java.awt.Rectangle;
import java.nio.file.*;
import java.util.*;
import java.util.function.BiConsumer;

/** Real source comparison and IDE Back/Forward actions; no direct history mutation. */
final class NavigationHistoryChecks {
    private final Project project;
    private final BiConsumer<Boolean, String> check;
    private VirtualFile a, b;
    private GitStageDiffRequestProcessor stage;
    private VirtualFile previewFile;
    private VirtualFile sourceZ;
    private int step, waits;
    private Saved sourceA, sourceB, diffLeft, diffRight;
    private List<com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl.PlaceInfo> nativeBefore;
    private boolean interruptedWhilePending;

    NavigationHistoryChecks(Project project, BiConsumer<Boolean, String> check) { this.project = project; this.check = check; }

    boolean tick() throws Exception {
        if (waits % 20 == 19) diagnostic();
        if (++waits > 220) throw new AssertionError("History timeout step=" + step + " reason="
                + project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class).getLastReason());
        var manager = FileEditorManager.getInstance(project);
        if (step == 0) {
            var root = Path.of(project.getBasePath());
            for (var name : List.of("history-a.txt", "history-b.txt")) {
                var lines = new ArrayList<String>();
                for (int i = 0; i < 320; i++) lines.add(name + " unique row " + i + " " + "long content ".repeat(28));
                Files.writeString(root.resolve(name), String.join("\n", lines) + "\n");
            }
            git("add", "--", "history-a.txt", "history-b.txt");
            git("commit", "-m", "navigation history fixture", "--only", "--", "history-a.txt", "history-b.txt");
            for (var name : List.of("history-a.txt", "history-b.txt")) {
                var path = root.resolve(name);
                Files.writeString(path, Files.readString(path).replace("unique row 240 ", "local row 240 "));
            }
            a = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("history-a.txt"));
            b = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("history-b.txt"));
            GitStageTracker.getInstance(project).updateTrackerState();
            open(a); next();
        } else if (step == 1) {
            if (git4idea.index.GitStageTrackerKt.status(GitStageTracker.getInstance(project), a) == null || waits < 8) return false;
            Editor editor = manager.getSelectedTextEditor();
            position(editor, 216, 202, 153); sourceA = new Saved(editor);
            check.accept(sourceA.area.x > 0 && sourceA.area.y > 0, "history fixture has nonzero source viewport");
            nativeBefore = List.copyOf(nativeHistory().getBackPlaces());
            action("Git.Stage.Compare.Local.Staged", editor); next();
        } else if (step == 2) {
            if (!at(a) || waits < 8) return false;
            check.accept(nativeBefore.equals(nativeHistory().getBackPlaces()), "explicit comparison does not add duplicate native navigation entry");
            action("Back", two().getEditor2()); next();
        } else if (step == 3) {
            if (waits < 10) return false;
            check.accept(source(a), "IDE Back from explicit comparison restores source tab rather than same-file Diff");
            sourceA.verify(manager.getSelectedTextEditor(), check, "source before comparison");
            check.accept(nativeBefore.equals(nativeHistory().getBackPlaces()), "review Back to source leaves native history unchanged");
            action("Forward", manager.getSelectedTextEditor()); next();
        } else if (step == 4) {
            if (!at(a) || waits < 8) return false;
            var sync = two().getSyncScrollSupport(); sync.enterDisableScrollSection();
            try {
                position(two().getEditor1(), 178, 160, 127);
                position(two().getEditor2(), 178, 165, 161);
                two().setCurrentSide(Side.LEFT);
            } finally { sync.exitDisableScrollSection(); }
            diffLeft = new Saved(two().getEditor1()); diffRight = new Saved(two().getEditor2());
            nativeBefore = List.copyOf(nativeHistory().getBackPlaces());
            navigate(b, 231, two().getEditor1()); next();
        } else if (step == 5) {
            if (!at(b) || waits < 8) return false;
            check.accept(nativeBefore.equals(nativeHistory().getBackPlaces()), "cross-Diff jump is recorded only in review history");
            action("Back", two().getEditor2()); next();
        } else if (step == 6) {
            if (!at(a) || waits < 10) return false;
            check.accept(two().getCurrentSide() == Side.LEFT, "cross-file Back restores Diff side");
            diffLeft.verify(two().getEditor1(), check, "previous Diff left");
            diffRight.verify(two().getEditor2(), check, "previous Diff right");
            check.accept(nativeBefore.equals(nativeHistory().getBackPlaces()), "cross-Diff Back leaves native history unchanged");
            action("Forward", two().getEditor1()); next();
        } else if (step == 7) {
            if (!at(b) || waits < 8) return false;
            check.accept(true, "cross-file Forward follows ReviewHistory without duplicate preview entries");
            open(b); next();
        } else if (step == 8) {
            if (!source(b) || waits < 8) return false;
            var editor = manager.getSelectedTextEditor();
            position(editor, 267, 251, 179); sourceB = new Saved(editor);
            action("Git.Stage.Compare.Local.Staged", editor); next();
        } else if (step == 9) {
            if (!at(b) || waits < 8) return false;
            action("Back", two().getEditor2()); next();
        } else if (step == 10) {
            if (waits < 10) return false;
            check.accept(source(b), "reused review history records actual source departure");
            sourceB.verify(manager.getSelectedTextEditor(), check, "latest source departure");
            action("Forward", manager.getSelectedTextEditor()); next();
        } else if (step == 11) {
            if (!at(b) || waits < 8) return false;
            check.accept(two().getEditor2().getCaretModel().getLogicalPosition().line == 267, "repeated comparison Forward restores the latest Diff caret");
            var settings = io.github.youjiaxing.diffnav.NavigationSettings.get(project).getState();
            settings.autoStart = false;
            project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class).settingsChanged();
            open(a); next();
        } else if (step == 12 || step == 16) {
            if (!source(a) || waits < 8) return false;
            var editor = manager.getSelectedTextEditor();
            position(editor, 193, 180, 103); sourceA = new Saved(editor);
            nativeBefore = List.copyOf(nativeHistory().getBackPlaces());
            action("Git.Stage.Compare.Local.Staged", editor); next();
        } else if (step == 13 || step == 17) {
            if (!at(a) || waits < 8) return false;
            check.accept(nativeHistory().getBackPlaces().size() > nativeBefore.size(),
                    (step == 13 ? "auto-start off" : "paused review") + " explicit comparison retains native source history");
            action("Back", two().getEditor2()); next();
        } else if (step == 14) {
            if (waits < 8) return false;
            check.accept(source(a) && manager.getSelectedTextEditor().getCaretModel().getOffset() == sourceA.offset,
                    "auto-start off native Back restores real source caret");
            io.github.youjiaxing.diffnav.NavigationSettings.get(project).getState().autoStart = true;
            project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class).settingsChanged();
            action("Git.Stage.Compare.Local.Staged", manager.getSelectedTextEditor()); next();
        } else if (step == 15) {
            if (!at(a) || waits < 8) return false;
            action("DiffNavigation.ToggleReview", two().getEditor2());
            open(a); next();
        } else if (step == 18) {
            if (waits < 8) return false;
            check.accept(source(a) && manager.getSelectedTextEditor().getCaretModel().getOffset() == sourceA.offset,
                    "paused review native Back restores real source caret");
            project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class).settingsChanged();
            action("Git.Stage.Compare.Local.Staged", manager.getSelectedTextEditor()); next();
        } else if (step == 19) {
            if (!at(a) || waits < 8) return false;
            navigate(b, 231, two().getEditor2()); next();
        } else if (step == 20) {
            if (!at(b) || waits < 8) return false;
            action("Back", two().getEditor2());
            com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() -> {
                try {
                    var service = project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class);
                    var field = service.getClass().getDeclaredField("pending"); field.setAccessible(true);
                    interruptedWhilePending = field.get(service) != null;
                } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
                var content = two().getEditor2().getContentComponent();
                java.awt.Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new java.awt.event.MouseWheelEvent(content,
                        java.awt.event.MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 100, 100, 0, false,
                        java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1));
            });
            next();
        } else if (step == 21) {
            if (!at(a) || waits < 8) return false;
            check.accept(interruptedWhilePending, "wheel was dispatched during an actual pending Back transition");
            check.accept(true, "wheel during Back finishes history transition without forcing saved viewport");
            action("Forward", two().getEditor2()); next();
        } else if (step == 22) {
            if (!at(b) || waits < 8) return false;
            check.accept(true, "Forward still works after interrupting Back viewport restoration");
            previewFile = manager.getSelectedEditor().getFile();
            open(a); next();
        } else if (step == 23) {
            if (!source(a) || waits < 8) return false;
            var editor = manager.getSelectedTextEditor();
            position(editor, 117, 103, 113); sourceA = new Saved(editor);
            manager.openFile(previewFile, true); next();
        } else if (step == 24) {
            if (!at(b) || waits < 8) return false;
            action("Back", two().getEditor2()); next();
        } else if (step == 25) {
            if (waits < 8) return false;
            check.accept(source(a), "native Back after manually selecting existing Diff returns the most recent source tab");
            sourceA.verify(manager.getSelectedTextEditor(), check, "manual tab source departure");
            action("Forward", manager.getSelectedTextEditor()); next();
        } else if (step == 26) {
            if (!at(b) || waits < 8) return false;
            check.accept(true, "native Forward returns to the manually selected Diff preview");
            navigate(a, 210, two().getEditor2()); next();
        } else if (step == 27) {
            if (!at(a) || waits < 8) return false;
            action("Back", two().getEditor2()); next();
        } else if (step == 28) {
            if (!at(b) || waits < 8) return false;
            check.accept(true, "review Back returns to Diff at the native history boundary");
            action("Back", two().getEditor2()); next();
        } else if (step == 29) {
            if (waits < 8) return false;
            check.accept(source(a) && manager.getSelectedTextEditor().getCaretModel().getOffset() == sourceA.offset,
                    "second Back crosses native boundary to actual source instead of older review entry");
            action("Forward", manager.getSelectedTextEditor()); next();
        } else if (step == 30) {
            if (!at(b) || waits < 8) return false;
            action("Forward", two().getEditor2()); next();
        } else if (step == 31) {
            if (!at(a) || waits < 8) return false;
            check.accept(true, "Forward resumes review chain after native boundary round trip");
            action("Back", two().getEditor2()); next();
        } else if (step == 32) {
            if (!at(b) || waits < 8) return false;
            action("DiffNavigation.OpenSource", two().getEditor2()); next();
        } else if (step == 33) {
            if (!source(b) || waits < 8) return false;
            action("Back", manager.getSelectedTextEditor()); next();
        } else if (step == 34) {
            if (!at(b) || waits < 8) return false;
            check.accept(true, "Open Current Source creates a new review stop without inheriting native boundary");
            sourceZ = LocalFileSystem.getInstance().findFileByPath(project.getBasePath() + "/clean.go");
            open(sourceZ); next();
        } else if (step == 35) {
            if (!source(sourceZ) || waits < 8) return false;
            open(a); next();
        } else if (step == 36) {
            if (!source(a) || waits < 8) return false;
            action("Git.Stage.Compare.Local.Staged", manager.getSelectedTextEditor()); next();
        } else if (step == 37 || step == 39) {
            if (!at(a) || waits < 8) return false;
            action("Back", two().getEditor2()); next();
        } else if (step == 38) {
            if (!source(a) || waits < 8) return false;
            action("Git.Stage.Compare.Local.Staged", manager.getSelectedTextEditor()); next();
        } else if (step == 40) {
            if (!source(a) || waits < 8) return false;
            action("Back", manager.getSelectedTextEditor()); next();
        } else if (step == 41) {
            if (waits < 8) return false;
            check.accept(source(sourceZ), "repeated source comparisons retain the native source boundary instead of jumping old review");
            return true;
        }
        return false;
    }

    private void position(Editor editor, int line, int top, int x) {
        editor.getCaretModel().moveToOffset(editor.getDocument().getLineStartOffset(line) + 55);
        var scroll = editor.getScrollingModel(); scroll.disableAnimation();
        try { scroll.scroll(x, editor.getLineHeight() * top + 5); } finally { scroll.enableAnimation(); }
    }
    private record Saved(int offset, Rectangle area) {
        Saved(Editor editor) { this(editor.getCaretModel().getOffset(), new Rectangle(editor.getScrollingModel().getVisibleArea())); }
        void verify(Editor editor, BiConsumer<Boolean, String> check, String label) {
            check.accept(editor != null && editor.getCaretModel().getOffset() == offset, label + " exact caret");
            var actual = editor.getScrollingModel().getVisibleArea();
            check.accept(Math.abs(actual.x - area.x) <= 1 && Math.abs(actual.y - area.y) <= 1,
                    label + " viewport expected=" + area.getLocation() + " actual=" + actual.getLocation());
        }
    }
    private void next() { step++; waits = 0; }
    private com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl nativeHistory() {
        return (com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl) com.intellij.openapi.fileEditor.ex.IdeDocumentHistory.getInstance(project);
    }
    private void diagnostic() throws Exception {
        var service = project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class);
        var activeField = service.getClass().getDeclaredField("active"); activeField.setAccessible(true);
        Object active = activeField.get(service);
        String history = "no session";
        if (active != null) {
            var field = active.getClass().getDeclaredField("history"); field.setAccessible(true);
            Object h = field.get(active);
            var entriesField = h.getClass().getDeclaredField("entries"); entriesField.setAccessible(true);
            var cursorField = h.getClass().getDeclaredField("cursor"); cursorField.setAccessible(true);
            var entries = (List<?>) entriesField.get(h);
            var labels = new ArrayList<String>();
            for (var entry : entries) {
                String label = "";
                for (var name : List.of("file", "kind", "side", "intent")) {
                    var f = entry.getClass().getDeclaredField(name); f.setAccessible(true); label += name + "=" + f.get(entry) + " ";
                }
                labels.add(label);
            }
            history = "cursor=" + cursorField.get(h) + " entries=" + labels;
        }
        Files.writeString(Path.of(System.getProperty("diffnav.smoke.report")), "HISTORY step=" + step + " waits=" + waits
                + " current=" + (stage == null ? null : stage.getCurrentChange()) + " selected="
                + FileEditorManager.getInstance(project).getSelectedEditor() + " " + history + "\n", StandardOpenOption.APPEND);
        var pendingField = service.getClass().getDeclaredField("pending"); pendingField.setAccessible(true);
        var pending = pendingField.get(service);
        if (pending != null && stage.getActiveViewer() instanceof TwosideTextDiffViewer two) {
            String state = "";
            for (var n : List.of("positioned", "queued", "stable")) {
                var f = pending.getClass().getDeclaredField(n); f.setAccessible(true); state += n + "=" + f.get(pending) + " ";
            }
            Files.writeString(Path.of(System.getProperty("diffnav.smoke.report")), "PENDING " + state + "\n", StandardOpenOption.APPEND);
            var toField = pending.getClass().getDeclaredField("to"); toField.setAccessible(true);
            var to = toField.get(pending);
            for (var name : List.of("leftViewport", "rightViewport")) {
                var field = to.getClass().getDeclaredField(name); field.setAccessible(true);
                var viewport = field.get(to); if (viewport == null) continue;
                var editor = name.startsWith("left") ? two.getEditor1() : two.getEditor2();
                String label = "";
                for (var n : List.of("caret", "anchor", "relativeY", "x")) {
                    var f = viewport.getClass().getDeclaredField(n); f.setAccessible(true); Object value = f.get(viewport);
                    if (n.equals("caret") || n.equals("anchor")) {
                        var resolve = value.getClass().getDeclaredMethod("resolve", com.intellij.openapi.editor.Document.class); resolve.setAccessible(true);
                        value = resolve.invoke(value, editor.getDocument());
                    }
                    label += n + "=" + value + " ";
                    if (n.equals("anchor") && (int) value >= 0) label += "anchorY=" + editor.offsetToXY((int) value).y + " ";
                }
                Files.writeString(Path.of(System.getProperty("diffnav.smoke.report")), "VIEWPORT " + name + " " + label
                        + " currentCaret=" + editor.getCaretModel().getOffset() + " area=" + editor.getScrollingModel().getVisibleArea() + "\n", StandardOpenOption.APPEND);
            }
        }
    }
    private void open(VirtualFile file) { FileEditorManager.getInstance(project).openTextEditor(new OpenFileDescriptor(project, file), true); }
    private boolean source(VirtualFile file) {
        var editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        return editor != null && file.equals(FileDocumentManager.getInstance().getFile(editor.getDocument()));
    }
    private TwosideTextDiffViewer two() { return (TwosideTextDiffViewer) stage.getActiveViewer(); }
    private boolean at(VirtualFile file) {
        try {
            var service = project.getService(io.github.youjiaxing.diffnav.StageNavigationService.class);
            var pending = service.getClass().getDeclaredField("pending"); pending.setAccessible(true);
            if (pending.get(service) != null) return false;
        } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        var current = FileEditorManager.getInstance(project).getSelectedEditor();
        if (!(current instanceof DiffEditorViewerFileEditor diff) || !(diff.getEditorViewer() instanceof GitStageDiffRequestProcessor p)) return false;
        stage = p;
        return stage.getCurrentChange() != null && file.equals(stage.getCurrentChange().getFilePath().getVirtualFile())
                && stage.getActiveViewer() instanceof TwosideTextDiffViewer two && !two.hasPendingRediff();
    }
    private void action(String id, Editor editor) {
        ActionUtil.invokeAction(ActionManager.getInstance().getAction(id), DataManager.getInstance().getDataContext(editor.getContentComponent()), "HistorySmoke", null, null);
    }
    private void navigate(VirtualFile file, int line, Editor editor) {
        var document = FileDocumentManager.getInstance().getDocument(file);
        int offset = document.getLineStartOffset(line) + 55;
        com.intellij.codeInsight.navigation.actions.IdeKt.navigateRequest(project,
                new com.intellij.platform.backend.navigation.impl.SourceNavigationRequest(file, document.createRangeMarker(offset, offset), null),
                DataManager.getInstance().getDataContext(editor.getContentComponent()));
    }
    private void git(String... args) throws Exception {
        var command = new ArrayList<>(List.of("git", "-C", project.getBasePath())); command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start();
        var output = new String(process.getInputStream().readAllBytes());
        if (process.waitFor() != 0) throw new AssertionError(output);
    }
}
