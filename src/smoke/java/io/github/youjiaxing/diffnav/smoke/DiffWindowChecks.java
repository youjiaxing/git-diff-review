package io.github.youjiaxing.diffnav.smoke;

import com.intellij.diff.editor.DiffEditorViewerFileEditor;
import com.intellij.diff.editor.DiffEditorTabFilesManagerImplKt;
import com.intellij.diff.tools.util.DiffDataKeys;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.diff.tools.util.side.OnesideTextDiffViewer;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.diff.util.Side;
import com.intellij.ide.DataManager;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.LogicalPosition;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.fileEditor.impl.EditorWindow;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vcs.changes.EditorTabDiffPreview;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.wm.ToolWindowManager;
import git4idea.index.GitStageTracker;
import git4idea.index.ui.*;
import java.awt.*;
import java.nio.file.*;
import java.util.List;
import java.util.function.BiConsumer;

/** Calls the real tab-menu actions; samples only after the new window and rediff settle. */
final class DiffWindowChecks {
    private final Project project;
    private final BiConsumer<Boolean, String> check;
    private GitStagePanel panel;
    private EditorTabDiffPreview preview;
    private GitStageDiffRequestProcessor stage, previous;
    private Side side;
    private List<Position> positions;
    private int step, waits, round;
    private boolean manualInput, closedDuringTransfer;
    private String localBaseline, indexBaseline;
    private static final String[] FILES = {"window-existing.txt", "window-existing.txt", "window-existing.txt", "window-new.txt", "window-new.txt", "window-partial.txt", "window-existing.txt", "window-existing.txt", "window-existing.txt"};
    private static final NodeKind[] KINDS = {NodeKind.UNSTAGED, NodeKind.UNSTAGED, NodeKind.STAGED, NodeKind.UNTRACKED, NodeKind.UNTRACKED, NodeKind.UNSTAGED, NodeKind.UNSTAGED, NodeKind.UNSTAGED, NodeKind.UNSTAGED};
    DiffWindowChecks(Project project, BiConsumer<Boolean, String> check) { this.project = project; this.check = check; }

    boolean tick() throws Exception {
        if (++waits > 300) throw new AssertionError("Diff window timeout step=" + step + " round=" + round);
        if (step == 0) {
            var root = Path.of(project.getBasePath());
            var lines = java.util.stream.IntStream.range(0, 360).mapToObj(i -> "unique window line " + i + " " + "long text ".repeat(45)).toList();
            String head = String.join("\n", lines) + "\n";
            Files.writeString(root.resolve(FILES[0]), head);
            git("add", "--", FILES[0]); git("commit", "-m", "window fixture", "--only", "--", FILES[0]);
            var staged = new java.util.ArrayList<>(lines); staged.set(105, "staged " + staged.get(105));
            indexBaseline = String.join("\n", staged) + "\n";
            Files.writeString(root.resolve(FILES[0]), indexBaseline); git("add", "--", FILES[0]);
            staged.set(115, "local " + staged.get(115)); staged.set(225, "local " + staged.get(225));
            localBaseline = String.join("\n", staged) + "\n";
            Files.writeString(root.resolve(FILES[0]), localBaseline);
            Files.writeString(root.resolve("window-new.txt"), head);
            Files.writeString(root.resolve("window-partial.txt"), head); git("add", "--", "window-partial.txt");
            Files.writeString(root.resolve("window-partial.txt"), localBaseline);
            for (String name : new String[]{FILES[0], "window-new.txt", "window-partial.txt"}) {
                var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve(name));
                com.intellij.openapi.vcs.changes.VcsDirtyScopeManager.getInstance(project).fileDirty(file);
            }
            GitStageTracker.getInstance(project).updateTrackerState();
            ToolWindowManager.getInstance(project).getToolWindow("Commit").show(); next();
        } else if (step == 1) {
            panel = find(ToolWindowManager.getInstance(project).getToolWindow("Commit").getContentManager().getComponent(), GitStagePanel.class);
            if (panel == null) return false;
            preview = (EditorTabDiffPreview) DiffDataKeys.EDITOR_TAB_DIFF_PREVIEW.getData(DataManager.getInstance().getDataContext(panel));
            if (preview == null || !select()) return false;
            preview.openPreview(true); next();
        } else if (step == 2) {
            if (!ready() || waits < 12) return false;
            side = round == 1 || round == 2 ? Side.LEFT : Side.RIGHT;
            if (stage.getActiveViewer() instanceof TwosideTextDiffViewer two) {
                two.setCurrentSide(side); two.getEditor(side).getContentComponent().requestFocusInWindow();
            } else if (stage.getActiveViewer() instanceof OnesideTextDiffViewer one) one.getEditor().getContentComponent().requestFocusInWindow();
            for (Editor editor : editors()) {
                editor.getFoldingModel().runBatchFoldingOperation(() -> {
                    for (var region : editor.getFoldingModel().getAllFoldRegions()) region.setExpanded(true);
                });
                int line = round == 6 ? 45 : editor == editors().getFirst() && editors().size() == 2 ? 215 + round : 225 + round;
                editor.getCaretModel().moveToLogicalPosition(new LogicalPosition(line, 32));
                int at = editor.getDocument().getLineStartOffset(line);
                editor.getSelectionModel().setSelection(at + 6, at + 32);
            }
            for (Editor editor : editors()) {
                var scrolling = editor.getScrollingModel(); scrolling.disableAnimation();
                try { scrolling.scroll(180 + round * 10, editor.logicalPositionToXY(new LogicalPosition(205 + round, 0)).y + 3); }
                finally { scrolling.enableAnimation(); }
            }
            next();
        } else if (step == 3) {
            if (waits < 8) return false;
            positions = editors().stream().map(Position::new).toList(); previous = stage;
            if (round >= 7) installManualInputCheck();
            var window = window();
            boolean separate = DiffEditorTabFilesManagerImplKt.isSingletonEditorInWindow(window);
            var action = ActionManager.getInstance().getAction(separate ? "Vcs.Diff.ShowDiffInEditorTab" : "Vcs.Diff.ShowDiffInNewWindow");
            var context = SimpleDataContext.builder().setParent(DataManager.getInstance().getDataContext(stage.getComponent()))
                    .add(CommonDataKeys.PROJECT, project).add(EditorWindow.DATA_KEY, window).build();
            ActionUtil.invokeAction(action, context, ActionPlaces.EDITOR_TAB_POPUP, null, null); next();
        } else if (step == 4) {
            if (round == 8) {
                if (!closedDuringTransfer || waits < 15) return false;
                check.accept(pendingTransfers() == 0, "closing the newly opened Diff releases its pending position transfer");
                check.accept(!FileEditorManager.getInstance(project).isFileOpen(preview.getPreviewFile()), "late callbacks do not reopen a Diff closed during migration");
                return true;
            }
            if (!ready() || stage == previous || waits < 15) return false;
            check.accept(previous.isDisposed(), "window round " + round + " recreates the original processor through native menu action");
            check.accept(DiffEditorTabFilesManagerImplKt.isSingletonEditorInWindow(window()) == (round % 2 == 0),
                    "window round " + round + " reaches the requested editor/window container");
            if (round == 7) {
                check.accept(manualInput, "manual input is delivered before pending window restoration");
                check.accept(pendingTransfers() == 0, "manual input cancels and releases the pending position transfer");
            }
            for (int i = 0; i < positions.size(); i++) positions.get(i).verify(editors().get(i), check,
                    "window round " + round + " side " + i + (round == 7 ? " after user input" : ""));
            check.accept(!(stage.getActiveViewer() instanceof TwosideTextDiffViewer two) || two.getCurrentSide() == side,
                    "window round " + round + " preserves the active side");
            var focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            var focusedEditor = stage.getActiveViewer() instanceof TwosideTextDiffViewer two ? two.getEditor(side)
                    : ((OnesideTextDiffViewer) stage.getActiveViewer()).getEditor();
            check.accept(focus != null && javax.swing.SwingUtilities.isDescendingFrom(focus, focusedEditor.getContentComponent()),
                    "window round " + round + " keeps keyboard input in the active Diff side");
            check.accept(Files.readString(Path.of(project.getBasePath(), FILES[0])).equals(localBaseline)
                            && git("show", ":" + FILES[0]).equals(indexBaseline), "window round " + round + " changes neither LOCAL nor INDEX");
            if (++round == FILES.length) return true;
            if (!select()) throw new AssertionError("Missing next window fixture");
            nextTo(2);
        }
        return false;
    }
    private int pendingTransfers() throws Exception {
        var service = project.getService(io.github.youjiaxing.diffnav.DiffWindowPositionService.class);
        var field = service.getClass().getDeclaredField("pending"); field.setAccessible(true);
        return ((java.util.Map<?, ?>) field.get(service)).size();
    }
    private void installManualInputCheck() {
        var lifetime = com.intellij.openapi.util.Disposer.newDisposable("Window manual-input check");
        com.intellij.openapi.util.Disposer.register(project, lifetime);
        com.intellij.diff.DiffExtension.EP_NAME.getPoint().registerExtension(new com.intellij.diff.DiffExtension() {
            @Override public void onViewerCreated(com.intellij.diff.FrameDiffTool.DiffViewer viewer, com.intellij.diff.DiffContext context,
                                                  com.intellij.diff.requests.DiffRequest request) {
                if (context.getProject() != project || context == previous.getContext() || !(viewer instanceof TwosideTextDiffViewer two)) return;
                two.addListener(new com.intellij.diff.tools.util.base.DiffViewerListener() {
                    @Override protected void onAfterRediff() {
                        if (round == 7 && manualInput || round == 8 && closedDuringTransfer) return;
                        com.intellij.openapi.application.ApplicationManager.getApplication().invokeLater(() -> {
                            try {
                                check.accept(pendingTransfers() > 0, "manual-input check starts while window restoration is pending");
                                if (round == 8) {
                                    FileEditorManager.getInstance(project).closeFile(preview.getPreviewFile());
                                    closedDuringTransfer = true;
                                    com.intellij.openapi.util.Disposer.dispose(lifetime);
                                    return;
                                }
                                var editor = two.getEditor2();
                                editor.getContentComponent().dispatchEvent(new java.awt.event.MouseWheelEvent(editor.getContentComponent(),
                                        java.awt.event.MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), 0, 10, 10, 0, false,
                                        java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, 1));
                                for (var current : two.getEditors()) {
                                    current.getCaretModel().moveToLogicalPosition(new LogicalPosition(290, 8));
                                    current.getSelectionModel().removeSelection();
                                    var scrolling = current.getScrollingModel(); scrolling.disableAnimation();
                                    try { scrolling.scroll(70, current.logicalPositionToXY(new LogicalPosition(275, 0)).y); }
                                    finally { scrolling.enableAnimation(); }
                                }
                                positions = two.getEditors().stream().map(Position::new).toList();
                                manualInput = true;
                                com.intellij.openapi.util.Disposer.dispose(lifetime);
                            } catch (Exception error) { throw new AssertionError(error); }
                        });
                    }
                });
            }
        }, lifetime);
    }
    private boolean select() {
        var wrapper = GitStageDiffPreviewHandler.INSTANCE.iterateAllChanges(panel.getTree()).find(w -> w.getFilePath().getName().equals(FILES[round])
                && ((GitFileStatusNode) w.getUserObject()).getKind() == KINDS[round]);
        if (wrapper == null) return false;
        GitStageDiffPreviewHandler.INSTANCE.selectChange(panel.getTree(), wrapper);
        if (stage != null && !stage.isDisposed()) stage.setCurrentChange(wrapper);
        return true;
    }
    private boolean ready() {
        for (var fileEditor : FileEditorManager.getInstance(project).getAllEditors())
            if (fileEditor instanceof DiffEditorViewerFileEditor diff && diff.getEditorViewer() instanceof GitStageDiffRequestProcessor p && !p.isDisposed()) stage = p;
        return stage != null && !stage.isDisposed() && stage.getCurrentChange() != null
                && stage.getCurrentChange().getFilePath().getName().equals(FILES[round])
                && ((GitFileStatusNode) stage.getCurrentChange().getUserObject()).getKind() == KINDS[round]
                && stage.getActiveViewer() instanceof DiffViewerBase viewer && !viewer.hasPendingRediff() && !editors().isEmpty()
                && editors().getFirst().getContentComponent().isShowing();
    }
    private List<? extends Editor> editors() {
        if (stage.getActiveViewer() instanceof TwosideTextDiffViewer two) return two.getEditors();
        if (stage.getActiveViewer() instanceof OnesideTextDiffViewer one) return one.getEditors();
        return List.of();
    }
    private EditorWindow window() {
        for (var window : FileEditorManagerEx.getInstanceEx(project).getWindows()) {
            var selected = window.getSelectedComposite();
            if (selected != null && selected.getSelectedEditor() instanceof DiffEditorViewerFileEditor diff && diff.getEditorViewer() == stage) return window;
        }
        throw new AssertionError("No window for active processor");
    }
    private record Position(int caret, int start, int end, int x, int anchor, int clip) {
        Position(Editor editor) {
            this(editor.getCaretModel().getOffset(), editor.getSelectionModel().getSelectionStart(), editor.getSelectionModel().getSelectionEnd(),
                    editor.getScrollingModel().getHorizontalScrollOffset(), top(editor),
                    editor.getScrollingModel().getVerticalScrollOffset() - editor.offsetToXY(top(editor)).y);
        }
        private static int top(Editor editor) { return editor.visualPositionToOffset(editor.xyToVisualPosition(new Point(0, editor.getScrollingModel().getVerticalScrollOffset()))); }
        void verify(Editor editor, BiConsumer<Boolean, String> check, String label) {
            check.accept(editor.getCaretModel().getOffset() == caret, label + " preserves exact caret [expected=" + caret + ", actual=" + editor.getCaretModel().getOffset() + "]");
            check.accept(editor.getSelectionModel().getSelectionStart() == start && editor.getSelectionModel().getSelectionEnd() == end, label + " preserves selection");
            check.accept(top(editor) == anchor && Math.abs(editor.getScrollingModel().getVerticalScrollOffset() - editor.offsetToXY(anchor).y - clip) <= 1,
                    label + " preserves top visible content and partial-line offset [expected=" + anchor + ", actual=" + top(editor) + "]");
            check.accept(Math.abs(editor.getScrollingModel().getHorizontalScrollOffset() - x) <= 1, label + " preserves horizontal viewport");
        }
    }
    private void next() { nextTo(step + 1); }
    private void nextTo(int value) { step = value; waits = 0; }
    private String git(String... args) throws Exception {
        var cmd = new java.util.ArrayList<>(List.of("git", "-C", project.getBasePath())); cmd.addAll(List.of(args));
        var p = new ProcessBuilder(cmd).redirectErrorStream(true).start(); var output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (p.waitFor() != 0) throw new AssertionError(output); return output;
    }
    private static <T> T find(Component component, Class<T> type) {
        if (type.isInstance(component)) return type.cast(component);
        if (component instanceof Container parent) for (var child : parent.getComponents()) { var match = find(child, type); if (match != null) return match; }
        return null;
    }
}
