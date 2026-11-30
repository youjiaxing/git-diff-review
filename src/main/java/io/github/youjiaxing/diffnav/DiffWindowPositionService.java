package io.github.youjiaxing.diffnav;

import com.intellij.diff.DiffContext;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.editor.*;
import com.intellij.diff.tools.util.base.*;
import com.intellij.diff.tools.util.side.*;
import com.intellij.diff.util.*;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.editor.event.*;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.fileEditor.impl.EditorWindow;
import com.intellij.openapi.project.*;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.util.Alarm;
import git4idea.index.ui.*;
import java.awt.*;
import java.awt.event.*;
import java.util.*;
import java.util.List;

/** One-shot bridge across the native close/reopen caused by the Diff window preference. EDT only. */
@Service(Service.Level.PROJECT)
public final class DiffWindowPositionService implements Disposable {
    private final Project project;
    private final Map<VirtualFile, Transfer> pending = new HashMap<>();

    public DiffWindowPositionService(Project project) {
        this.project = project;
        project.getMessageBus().connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER, new FileEditorManagerListener() {
            @Override public void fileOpenedSync(FileEditorManager manager, VirtualFile file,
                                                  List<com.intellij.openapi.fileEditor.ex.FileEditorWithProvider> editors) {
                var transfer = pending.get(file);
                if (transfer == null) return;
                for (var editor : editors) if (editor.getFileEditor() instanceof DiffEditorViewerFileEditor diff
                        && diff.getEditorViewer() instanceof GitStageDiffRequestProcessor stage) transfer.bind(stage);
            }
            @Override public void fileClosed(FileEditorManager manager, VirtualFile file) {
                var transfer = pending.get(file);
                if (transfer != null && transfer.target != null) transfer.close();
            }
            @Override public void selectionChanged(FileEditorManagerEvent event) {
                if (event.getOldEditor() instanceof DiffEditorViewerFileEditor diff) {
                    var transfer = pending.get(event.getOldFile());
                    if (transfer != null && diff.getEditorViewer() == transfer.target && !transfer.preview.equals(event.getNewFile()))
                        transfer.close();
                }
            }
        });
    }

    static void prepareAll(boolean toWindow, EditorWindow initiatingWindow) {
        // The native menu changes an application preference and reopens Diff files in every project.
        if (DiffEditorTabFilesUtil.isDiffInWindow() == toWindow) return;
        for (var project : ProjectManager.getInstance().getOpenProjects()) {
            if (!project.isDisposed()) project.getService(DiffWindowPositionService.class).capture(toWindow, initiatingWindow);
        }
    }

    private void capture(boolean toWindow, EditorWindow initiatingWindow) {
        cancel();
        if (!NavigationSettings.get(project).getState().enabled) return;
        var windows = new ArrayList<>(List.of(FileEditorManagerEx.getInstanceEx(project).getWindows()));
        // Native reopen coalesces split copies of one virtual file. Prefer the initiating copy.
        if (windows.remove(initiatingWindow)) windows.addFirst(initiatingWindow);
        for (var window : windows) {
            if (DiffEditorTabFilesManagerImplKt.isSingletonEditorInWindow(window) == toWindow) continue;
            for (var composite : window.getAllComposites()) {
                var file = composite.getFile();
                if (pending.containsKey(file) || DiffEditorTabFilesUtil.INSTANCE.isForceOpeningsInNewWindow(file)
                        || !(composite.getSelectedEditor() instanceof DiffEditorViewerFileEditor diff)
                        || !(diff.getEditorViewer() instanceof GitStageDiffRequestProcessor stage)
                        || StageDiffView.current(stage) == null
                        || !(stage.getCurrentChange().getUserObject() instanceof GitFileStatusNode node)) continue;
                var transfer = new Transfer(file, stage, node);
                pending.put(file, transfer);
            }
        }
    }

    void viewerCreated(FrameDiffTool.DiffViewer viewer, DiffContext context) {
        for (var transfer : List.copyOf(pending.values())) {
            if (transfer.target != null && transfer.target.getContext() == context && viewer instanceof DiffViewerBase base)
                transfer.watch(base);
        }
    }
    void cancel() { for (var transfer : List.copyOf(pending.values())) transfer.close(); }
    @Override public void dispose() { cancel(); }

    private final class Transfer {
        final VirtualFile preview;
        final GitStageDiffRequestProcessor original;
        final GitFileStatusNode node;
        final Side side;
        final List<Position> positions;
        final Disposable lifetime = Disposer.newDisposable("Diff window position transfer");
        final Alarm alarm;
        GitStageDiffRequestProcessor target;
        DiffViewerBase watched;
        boolean closed, restoring, queued;
        int stable;

        Transfer(VirtualFile preview, GitStageDiffRequestProcessor original, GitFileStatusNode node) {
            this.preview = preview; this.original = original; this.node = node;
            var viewer = original.getActiveViewer();
            side = viewer instanceof TwosideTextDiffViewer two ? two.getCurrentSide() : Side.RIGHT;
            positions = editors(viewer).stream().map(Position::new).toList();
            Disposer.register(DiffWindowPositionService.this, lifetime);
            alarm = new Alarm(Alarm.ThreadToUse.SWING_THREAD, lifetime);
            alarm.addRequest(this::close, 10000, ModalityState.nonModal());
        }
        void bind(GitStageDiffRequestProcessor stage) {
            if (closed || stage == original || target != null) return;
            target = stage;
            stage.addListener(() -> { watchCurrent(); retry(); }, lifetime);
            stage.getStageTree().addSelectionListener(() -> {
                var current = stage.getCurrentChange();
                if (current != null && !sameNode(current.getUserObject())) close();
            }, lifetime);
            watchCurrent(); retry();
        }
        boolean sameNode(Object object) {
            return object instanceof GitFileStatusNode other && node.getKind() == other.getKind()
                    && node.getFilePath().equals(other.getFilePath());
        }
        void watchCurrent() { if (target.getActiveViewer() instanceof DiffViewerBase base) watch(base); }
        void watch(DiffViewerBase base) {
            if (closed || watched == base) return;
            watched = base;
            var listener = new DiffViewerListener() {
                @Override protected void onAfterRediff() { retry(); }
                @Override protected void onDispose() { close(); }
            };
            base.addListener(listener);
            // onDispose is dispatched by iterating a SmartList; do not mutate it from that callback.
            Disposer.register(lifetime, () -> { if (!base.isDisposed()) base.removeListener(listener); });
            // Set the side before native initialization chooses its preferred focus component.
            if (base instanceof TwosideTextDiffViewer two) two.setCurrentSide(side);
            for (var editor : editors(base)) {
                var mouse = new MouseAdapter() { @Override public void mousePressed(MouseEvent event) { if (!restoring) close(); } };
                var keys = new KeyAdapter() { @Override public void keyPressed(KeyEvent event) { if (!restoring) close(); } };
                var wheel = (MouseWheelListener) event -> { if (!restoring) close(); };
                watchInputs(editor.getComponent(), mouse, keys, wheel);
                editor.getDocument().addDocumentListener(new DocumentListener() {
                    @Override public void beforeDocumentChange(DocumentEvent event) { close(); }
                }, lifetime);
            }
        }
        void watchInputs(Component component, MouseListener mouse, KeyListener keys, MouseWheelListener wheel) {
            component.addMouseListener(mouse); component.addKeyListener(keys); component.addMouseWheelListener(wheel);
            Disposer.register(lifetime, () -> {
                component.removeMouseListener(mouse); component.removeKeyListener(keys); component.removeMouseWheelListener(wheel);
            });
            if (component instanceof Container container) for (var child : container.getComponents()) watchInputs(child, mouse, keys, wheel);
        }
        void retry() {
            if (closed || queued) return;
            queued = true;
            alarm.addRequest(() -> { queued = false; restore(); }, 50, ModalityState.nonModal());
        }
        void restore() {
            if (closed) return;
            if (project.isDisposed() || target == null || target.isDisposed() || !original.isDisposed()
                    || !NavigationSettings.get(project).getState().enabled) { close(); return; }
            var change = target.getCurrentChange();
            if (change == null) { retry(); return; }
            if (!sameNode(change.getUserObject())) { close(); return; }
            if (!(target.getActiveViewer() instanceof DiffViewerBase base) || base.hasPendingRediff()) { retry(); return; }
            var editors = editors(base);
            if (editors.size() != positions.size()) { close(); return; }
            for (int i = 0; i < editors.size(); i++) {
                if (!positions.get(i).matches(editors.get(i))) { close(); return; }
                var area = editors.get(i).getScrollingModel().getVisibleArea();
                if (!editors.get(i).getContentComponent().isShowing() || area.width <= 0 || area.height <= 0) { retry(); return; }
            }
            // Suppress synchronized scrolling while restoring the independently saved sides.
            var sync = base instanceof TwosideTextDiffViewer two ? two.getSyncScrollSupport() : null;
            restoring = true;
            if (sync != null) sync.enterDisableScrollSection();
            try {
                boolean unchanged = true;
                for (int i = 0; i < editors.size(); i++) unchanged &= positions.get(i).restore(editors.get(i));
                if (base instanceof TwosideTextDiffViewer two) two.setCurrentSide(side);
                stable = unchanged ? stable + 1 : 0;
            } finally {
                if (sync != null) sync.exitDisableScrollSection();
                restoring = false;
            }
            if (stable >= 2) close(); else retry();
        }
        void close() {
            if (closed) return;
            closed = true; pending.remove(preview, this); Disposer.dispose(lifetime);
        }
    }

    private static List<? extends Editor> editors(FrameDiffTool.DiffViewer viewer) {
        if (viewer instanceof TwosideTextDiffViewer two) return two.getEditors();
        if (viewer instanceof OnesideTextDiffViewer one && one.getSide() == Side.RIGHT) return one.getEditors();
        return List.of();
    }
    private record Fold(int start, int end, boolean expanded) {}
    private static final class Position {
        final CharSequence text;
        final List<CaretState> carets;
        final List<Fold> folds;
        final int anchor, clip, x;
        Position(Editor editor) {
            text = editor.getDocument().getImmutableCharSequence();
            carets = editor.getCaretModel().getCaretsAndSelections();
            folds = Arrays.stream(editor.getFoldingModel().getAllFoldRegions())
                    .map(region -> new Fold(region.getStartOffset(), region.getEndOffset(), region.isExpanded())).toList();
            var area = editor.getScrollingModel().getVisibleArea();
            anchor = editor.visualPositionToOffset(editor.xyToVisualPosition(new Point(0, area.y)));
            clip = area.y - editor.offsetToXY(anchor).y; x = area.x;
        }
        boolean matches(Editor editor) { return com.intellij.openapi.util.text.StringUtil.equals(text, editor.getDocument().getImmutableCharSequence()); }
        boolean restore(Editor editor) {
            var currentCarets = editor.getCaretModel().getCaretsAndSelections();
            boolean sameCarets = currentCarets.size() == carets.size();
            for (int i = 0; sameCarets && i < carets.size(); i++) {
                var current = currentCarets.get(i); var saved = carets.get(i);
                sameCarets = Objects.equals(current.getCaretPosition(), saved.getCaretPosition())
                        && current.getVisualColumnAdjustment() == saved.getVisualColumnAdjustment()
                        && Objects.equals(current.getSelectionStart(), saved.getSelectionStart())
                        && Objects.equals(current.getSelectionEnd(), saved.getSelectionEnd());
            }
            editor.getFoldingModel().runBatchFoldingOperation(() -> {
                for (var region : editor.getFoldingModel().getAllFoldRegions()) for (var fold : folds) {
                    if (region.getStartOffset() == fold.start && region.getEndOffset() == fold.end) { region.setExpanded(fold.expanded); break; }
                }
            });
            if (!sameCarets) editor.getCaretModel().setCaretsAndSelections(carets);
            var scrolling = editor.getScrollingModel();
            int y = Math.max(0, editor.offsetToXY(anchor).y + clip);
            int beforeY = scrolling.getVerticalScrollOffset(), beforeX = scrolling.getHorizontalScrollOffset();
            scrolling.disableAnimation();
            try { scrolling.scroll(x, y); }
            finally { scrolling.enableAnimation(); }
            return sameCarets && beforeY == scrolling.getVerticalScrollOffset() && beforeX == scrolling.getHorizontalScrollOffset();
        }
    }
}
