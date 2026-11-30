package io.github.youjiaxing.diffnav;

import com.intellij.diff.DiffContext;
import com.intellij.diff.FrameDiffTool;
import com.intellij.diff.editor.DiffEditorViewerFileEditor;
import com.intellij.diff.impl.DiffRequestProcessor;
import com.intellij.diff.requests.DiffRequest;
import com.intellij.diff.tools.util.DiffDataKeys;
import com.intellij.diff.tools.util.base.DiffViewerBase;
import com.intellij.diff.tools.util.base.DiffViewerListener;
import com.intellij.diff.util.DiffUtil;
import com.intellij.diff.util.Side;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileEditor.FileEditorManagerEvent;
import com.intellij.openapi.fileEditor.FileEditorManagerListener;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.fileEditor.ex.FileEditorManagerEx;
import com.intellij.openapi.fileEditor.ex.IdeDocumentHistory;
import com.intellij.openapi.fileEditor.impl.EditorWindow;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vcs.changes.ChangeViewDiffRequestProcessor.Wrapper;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.IdeFocusManager;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.platform.backend.navigation.impl.SourceNavigationRequest;
import com.intellij.platform.ide.navigation.NavigationOptions;
import git4idea.index.ui.GitFileStatusNode;
import git4idea.index.ui.GitStageDiffPreviewHandler;
import git4idea.index.ui.GitStageDiffRequestProcessor;
import git4idea.index.ui.NodeKind;
import java.awt.Component;
import java.awt.KeyboardFocusManager;
import java.lang.ref.WeakReference;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import javax.swing.SwingUtilities;

/** Sessions own mixed source/diff histories. All mutable state is confined to the EDT. */
@Service(Service.Level.PROJECT)
public final class StageNavigationService implements Disposable {
    static final Key<Boolean> STAGE_EDITOR = Key.create("diffnav.stage.editor");
    private static final Key<StageNavigationService> OWNER = Key.create("diffnav.pending.owner");
    private final Project project;
    private final Map<GitStageDiffRequestProcessor, ReviewSession> sessions = new IdentityHashMap<>();
    private final Map<GitStageDiffRequestProcessor, Boolean> paused = new java.util.WeakHashMap<>();
    private ReviewSession active;
    private Pending pending;
    private Disposable operation;
    private Disposable sourceRestore;
    private boolean openingEditor;
    private String lastReason = "尚未开始审阅";

    public StageNavigationService(Project project) {
        this.project = project;
        com.intellij.ide.IdeEventQueue.getInstance().addDispatcher(event -> {
            if (!(event instanceof java.awt.event.MouseEvent mouse) || mouse.getID() != java.awt.event.MouseEvent.MOUSE_CLICKED
                    || mouse.getClickCount() != 2 || mouse.getButton() != java.awt.event.MouseEvent.BUTTON1
                    || mouse.getModifiersEx() != 0 || !(mouse.getSource() instanceof javax.swing.JTree tree)) return false;
            var path = tree.getPathForLocation(mouse.getX(), mouse.getY());
            if (path == null || !tree.isPathSelected(path) || !tree.getModel().isLeaf(path.getLastPathComponent())) return false;
            var context = com.intellij.ide.DataManager.getInstance().getDataContext(tree);
            return CommonDataKeys.PROJECT.getData(context) == project && UsageNavigation.navigate(project, context);
        }, this);
        project.getMessageBus().connect(this).subscribe(FileEditorManagerListener.FILE_EDITOR_MANAGER,
                new FileEditorManagerListener() {
                    @Override public void fileClosed(FileEditorManager manager, VirtualFile file) {
                        for (var session : java.util.List.copyOf(sessions.values())) {
                            if (session.preview.equals(file)) remove(session);
                        }
                    }
                    @Override public void selectionChanged(FileEditorManagerEvent event) {
                        if (openingEditor) return;
                        if (project.getService(SourceCompareService.class).isPending()) return;
                        for (ReviewSession review : sessions.values()) {
                            if (review.preview.equals(event.getNewFile()) && review.parked != null && pending == null) {
                                restoreParked(review);
                                break;
                            }
                        }
                        if (pending != null && !pending.session.preview.equals(event.getNewFile())) cancelPending();
                        if (active != null && !selected(active)) active = null;
                        updateStatus();
                    }
                });
    }

    static void runNavigation(Project project, Runnable task) {
        // EditorChange nests in this command; exclusion outside it is reset at commandStarted.
        com.intellij.openapi.command.CommandProcessor.getInstance().executeCommand(project, () -> {
            IdeDocumentHistory.getInstance(project).reallyExcludeCurrentCommandAsNavigation();
            task.run();
        }, "Diff review navigation", null);
    }

    public boolean isEnabled() { return NavigationSettings.get(project).getState().enabled; }
    boolean isNavigating(git4idea.index.ui.GitStageTree tree) {
        return pending != null && pending.session.stage.getStageTree() == tree
                || project.getService(SourceCompareService.class).isPending();
    }
    boolean recordsExplicitComparison(GitStageDiffRequestProcessor stage) {
        return stage != null && sessions.containsKey(stage)
                || NavigationSettings.get(project).getState().autoStart && (stage == null || !paused.containsKey(stage));
    }
    void beforeExplicitComparison(git4idea.index.ui.GitStageTree tree) {
        cancelPending();
        for (ReviewSession review : sessions.values()) if (review.stage.getStageTree() == tree && review.parked != null) {
            review.parked.close(); review.parked = null;
        }
    }
    void explicitComparisonOpened(GitStageDiffRequestProcessor stage, VirtualFile source, NavigationPosition position, NavigationViewport viewport) {
        ReviewSession review = sessions.get(stage);
        if (review == null && NavigationSettings.get(project).getState().autoStart && !paused.containsKey(stage)) review = createSession(stage);
        if (review == null) return;
        Location arrived = snapshotDiff(stage);
        if (arrived == null) return;
        arrived.intent = ViewIntent.MANUAL_DIFF;
        arrived.nativeBackFirst = false;
        Location current = review.history.current();
        Location from = new Location(source, null, Side.RIGHT, position.copy(), ViewIntent.SOURCE);
        from.rightViewport = viewport.copy();
        from.nativeBackFirst = nativeHistoryChanged(review)
                || current != null && current.kind == null && current.file.equals(source) && current.nativeBackFirst;
        // Preserve the prior review path, but include the actual source departure as its own stop.
        if (current != null && (current.kind != null || !current.file.equals(source)))
            review.history.record(current.copy(), from.copy());
        review.history.record(from, arrived);
        checkpointNativeHistory(review);
        active = review;
        reason("已从源码进入 INDEX ↔ 本地提交预览");
    }
    void beforeAutomaticTreeSelection(git4idea.index.ui.GitStageTree tree) {
        for (ReviewSession review : sessions.values()) {
            if (review.stage.getStageTree() == tree && review.parked == null && !review.preview.equals(selectedFile())) review.parked = snapshotDiff(review.stage);
        }
    }
    void manualTreeSelection(git4idea.index.ui.GitStageTree tree) {
        if (isNavigating(tree)) cancelPending();
        for (ReviewSession review : sessions.values()) if (review.stage.getStageTree() == tree && review.parked != null) {
            review.parked.close(); review.parked = null;
        }
    }
    private void restoreParked(ReviewSession review) {
        Location to = review.parked; review.parked = null;
        // Returning to an existing preview is an explicit view choice, including a manual staged view.
        Wrapper wrapper = findExactTarget(review.stage, to.file, to.kind);
        if (wrapper == null) wrapper = findTarget(review.stage, to.file, null, NavigationSettings.get(project).getState().targetScope);
        Location current = review.history.current();
        Location from = current == null ? to.copy() : current.copy();
        BiConsumer<Location, Location> commit = (departed, arrived) -> {
            // An explicit return to the preview is a user transition; the background tree follow isn't.
            if (departed.samePlace(arrived) && departed.kind == arrived.kind) { departed.close(); arrived.close(); }
            else review.history.record(departed, arrived);
        };
        if (wrapper == null) {
            reason("原预览版本已不存在，返回原文件源码");
            openSource(review, from, to, false, commit);
        } else {
            if (to.kind != kind(wrapper)) { to.side = Side.RIGHT; to.clearViewports(); }
            to.kind = kind(wrapper);
            start(review, wrapper, from, to, false, commit, true);
        }
    }
    public void setEnabled(boolean value) {
        NavigationSettings.get(project).getState().enabled = value;
        settingsChanged();
    }
    public void settingsChanged() {
        project.getService(SourceStagingService.class).refresh();
        project.getService(SourceMarkerService.class).refresh();
        project.getService(SourceCompareService.class).cancel();
        project.getService(StageRefreshService.class).userIntent();
        cancelPending();
        sessions.values().forEach(ReviewSession::close);
        sessions.clear();
        paused.clear();
        active = null;
        reason(isEnabled() ? "设置已更新，从 Diff 开始下一次审阅" : "审阅导航已禁用");
    }
    public String getLastReason() { return lastReason; }
    void comparisonFailed(String text) { reason(text); }
    public String statusText() { return !isEnabled() ? "Diff Review: Off" : active == null ? "Diff Review: Idle" : "Diff Review: On"; }
    public boolean isReviewing(DataContext context) { return session(context, false) != null; }
    public boolean canToggleReview(DataContext context) { return isEnabled() && (contextStage(context) != null || session(context, false) != null); }
    public void toggleReview(DataContext context) {
        ReviewSession current = session(context, false);
        if (current != null) {
            paused.put(current.stage, true);
            remove(current);
            reason("审阅已暂停，普通导航已恢复");
        } else {
            var stage = contextStage(context);
            if (isEnabled() && stage != null && supported(stage.getActiveViewer())) {
                paused.remove(stage);
                createSession(stage);
                reason("审阅已开始");
            }
        }
    }

    public void openCurrentSource(DataContext context) {
        ReviewSession review = session(context, true);
        if (review == null) return;
        Location from = snapshot(review, context);
        if (from == null) return;
        cancelPending();
        reason("本次打开普通源码，审阅会话保留");
        Location to = from.copy();
        to.intent = ViewIntent.SOURCE;
        to.nativeBackFirst = false;
        openSource(review, from, to, true, (departed, arrived) -> record(review, departed, arrived));
    }

    static GitStageDiffRequestProcessor processor(DataContext context) {
        Editor editor = CommonDataKeys.EDITOR.getData(context);
        if (editor == null) return null;
        for (Component c = editor.getComponent(); c != null; c = c.getParent()) {
            if (c instanceof DiffRequestProcessor.MyPanel panel && panel.getProcessor() instanceof GitStageDiffRequestProcessor stage
                    && stage.getContext() == DiffDataKeys.DIFF_CONTEXT.getData(context)) return stage;
        }
        return null;
    }

    private GitStageDiffRequestProcessor contextStage(DataContext context) {
        var direct = processor(context);
        if (direct != null) return direct;
        var selected = selectedFile();
        if (selected != null) for (var editor : FileEditorManager.getInstance(project).getEditors(selected)) {
            if (editor instanceof DiffEditorViewerFileEditor diff && diff.getEditorViewer() instanceof GitStageDiffRequestProcessor stage) return stage;
        }
        return null;
    }

    boolean navigate(SourceNavigationRequest request, NavigationOptions options, DataContext context) {
        if (!isEnabled() || request.getOffsetMarker() == null || !request.getOffsetMarker().isValid()) return false;
        if (!(options instanceof NavigationOptions.Impl flags) || flags.openInRightSplit || flags.getPreserveCaret()) {
            reason("保留原生分屏或光标行为");
            return false;
        }
        VirtualFile file = request.getFile();
        if (!file.isValid() || !file.isInLocalFileSystem() || file.isDirectory()) return false;
        ReviewSession review = session(context, true);
        if (review == null) return false;
        Location from = pending != null && pending.session == review ? pending.from.copy() : snapshot(review, context);
        if (from == null) return false;
        cancelPending();
        var document = FileDocumentManager.getInstance().getDocument(file);
        if (document == null) { from.close(); return false; }
        Location to = new Location(file, null, Side.RIGHT, NavigationPosition.capture(document, request.getOffsetMarker().getStartOffset()));
        active = review;
        IdeDocumentHistory.getInstance(project).reallyExcludeCurrentCommandAsNavigation();
        var scope = NavigationSettings.get(project).getState().targetScope;
        Wrapper target = findTarget(review.stage, file, null, scope);
        BiConsumer<Location, Location> commit = (departed, arrived) -> record(review, departed, arrived);
        if (target == null) {
            reason(scope == NavigationSettings.TargetScope.STAGED_ONLY ? "目标没有可用的已暂存 Diff，打开源码" : "目标没有可用的未暂存 Diff，打开源码");
            return openSource(review, from, to, flags.getRequestFocus(), commit);
        }
        var node = (GitFileStatusNode) target.getUserObject();
        if (!NavigationSettings.get(project).getState().openNewFilesInDiff && isNewFile(node)) {
            reason("新增文件按设置打开源码，审阅会话保留");
            to.intent = ViewIntent.SOURCE;
            return openSource(review, from, to, flags.getRequestFocus(), commit);
        }
        to.kind = kind(target);
        return start(review, target, from, to, flags.getRequestFocus(), commit);
    }

    private ReviewSession session(DataContext context, boolean autoStart) {
        if (!isEnabled()) return null;
        var stage = contextStage(context);
        if (stage != null) {
            if (stage.isDisposed() || !supported(stage.getActiveViewer())) return null;
            ReviewSession review = sessions.get(stage);
            if (review == null && autoStart && processor(context) == stage
                    && NavigationSettings.get(project).getState().autoStart && !paused.containsKey(stage)) review = createSession(stage);
            if (review != null) active = review;
            return review;
        }
        return active != null && selected(active) ? active : null;
    }

    private ReviewSession createSession(GitStageDiffRequestProcessor stage) {
        VirtualFile preview = previewFile(stage);
        if (preview == null) return null;
        var review = new ReviewSession(stage, preview, FileEditorManagerEx.getInstanceEx(project).getCurrentWindow());
        sessions.put(stage, review);
        checkpointNativeHistory(review);
        active = review;
        updateStatus();
        return review;
    }

    private boolean selected(ReviewSession session) {
        if (session.stage.isDisposed() || !FileEditorManager.getInstance(project).isFileOpen(session.preview)) return false;
        var window = FileEditorManagerEx.getInstanceEx(project).getCurrentWindow();
        if (session.window.get() != window || window == null) return false;
        VirtualFile selected = window.getSelectedFile();
        if (session.preview.equals(selected)) return true;
        Location current = session.history.current();
        return current != null && current.kind == null && current.file.equals(selected);
    }

    private boolean start(ReviewSession session, Wrapper target, Location from, Location to, boolean focus, BiConsumer<Location, Location> commit) {
        return start(session, target, from, to, focus, commit, false);
    }
    private boolean start(ReviewSession session, Wrapper target, Location from, Location to, boolean focus,
                          BiConsumer<Location, Location> commit, boolean passiveRestore) {
        if (session.parked != null) { session.parked.close(); session.parked = null; }
        if (session.stage.isDisposed()) { from.close(); to.close(); return false; }
        boolean sameChange = Objects.equals(session.stage.getCurrentChange(), target);
        pending = new Pending(session, target, from, to, focus, KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner(), commit);
        pending.passiveRestore = passiveRestore;
        Pending expected = pending;
        operation = Disposer.newDisposable("Diff review navigation");
        Disposer.register(this, operation);
        com.intellij.ide.IdeEventQueue.getInstance().addDispatcher(event -> {
            if (pending != expected) return false;
            if (event instanceof java.awt.event.KeyEvent key && key.getID() == java.awt.event.KeyEvent.KEY_PRESSED
                    || event instanceof java.awt.event.MouseEvent mouse && (mouse.getID() == java.awt.event.MouseEvent.MOUSE_PRESSED
                    || mouse.getID() == java.awt.event.MouseEvent.MOUSE_WHEEL)) interruptViewportRestore();
            return false;
        }, operation);
        session.stage.getContext().putUserData(OWNER, this);
        session.stage.addListener((com.intellij.diff.impl.DiffRequestProcessorListener) () -> {
            if (session.stage.getActiveViewer() instanceof DiffViewerBase viewer) {
                watchNavigationViewer(viewer);
                if (!viewer.hasPendingRediff()) finish(viewer);
            }
        }, operation);
        if (session.stage.getActiveViewer() instanceof DiffViewerBase viewer) watchNavigationViewer(viewer);
        session.stage.getStageTree().addSelectionListener(() -> {
            if (pending == expected && !selectionContainsTarget(expected)) cancelPending();
        }, operation);
        var timeout = new com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, operation);
        timeout.addRequest(() -> {
            if (pending == expected) {
                expected.expired = true;
                if (session.stage.getActiveViewer() instanceof DiffViewerBase viewer) finish(viewer);
                if (pending != expected) return;
                if (selected(session) && selectionContainsTarget(expected)) fallback(expected, "Diff 加载超时，打开源码");
                else cancelPending();
            }
        }, 5000);
        // A hidden preview postpones applying its request; select its existing tab before loading.
        runNavigation(project, () -> {
            openingEditor = true;
            try {
                var window = session.window.get();
                if (window != null) window.setSelectedComposite(session.preview, focus);
                GitStageDiffPreviewHandler.INSTANCE.selectChange(session.stage.getStageTree(), target);
                session.stage.setCurrentChange(target);
            } finally { openingEditor = false; }
        });
        if (sameChange && session.stage.getActiveViewer() instanceof DiffViewerBase viewer && !viewer.hasPendingRediff()) finish(viewer);
        return true;
    }

    static void viewerCreated(FrameDiffTool.DiffViewer viewer, DiffContext context, DiffRequest request) {
        StageDiffView view = StageDiffView.of(viewer);
        if ("Stage".equals(context.getUserData(com.intellij.diff.util.DiffUserDataKeys.PLACE)) && view != null) {
            view.markStagingEditors();
        }
        StageNavigationService owner = context.getUserData(OWNER);
        if (owner == null || !(viewer instanceof DiffViewerBase base)) return;
        owner.watchNavigationViewer(base);
    }

    private void watchNavigationViewer(DiffViewerBase base) {
        Pending expected = pending;
        if (expected == null || operation == null || !expected.watched.add(base)) return;
        var listener = new DiffViewerListener() {
            @Override protected void onAfterRediff() {
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (pending == expected) finish(base);
                }, ModalityState.nonModal());
            }
        };
        base.addListener(listener);
        Disposer.register(operation, () -> { if (!base.isDisposed()) base.removeListener(listener); });
    }

    private void finish(DiffViewerBase viewer) {
        runNavigation(project, () -> finishNavigation(viewer));
    }

    private void finishNavigation(DiffViewerBase viewer) {
        Pending p = pending;
        if (p == null || p.session.stage.isDisposed() || viewer.isDisposed() || p.session.stage.getActiveViewer() != viewer
                || !Objects.equals(p.session.stage.getCurrentChange(), p.wrapper) || !matchesActiveRequest(p.session.stage)) return;
        StageDiffView view = StageDiffView.current(p.session.stage);
        if (p.interrupted && view != null) {
            Location arrived = snapshotDiff(p.session.stage);
            if (arrived == null) return;
            arrived.intent = p.to.intent;
            arrived.nativeBackFirst = p.to.nativeBackFirst;
            complete(p, arrived);
            return;
        }
        Editor editor = view == null ? null : view.editor(p.to.side);
        if (editor == null) { fallback(p, "目标视图没有对应版本，打开源码"); return; }
        int offset = p.to.position.resolve(editor.getDocument());
        if (offset < 0) { fallback(p, "目标版本或位置已变化，安全回退到源码"); return; }
        boolean first = !p.positioned;
        if (first) {
            view.scrollToLine(p.to.side, editor.getDocument().getLineNumber(offset));
            editor.getCaretModel().moveToOffset(offset);
            DiffUtil.scrollToCaret(editor, false);
            view.setSide(p.to.side);
            p.positioned = true;
        }
        boolean focus = focusAllowed(p);
        if (first) {
            openingEditor = true;
            try {
                var window = p.session.window.get();
                if (window != null) window.setSelectedComposite(p.session.preview, focus);
                if (focus) IdeFocusManager.getInstance(project).requestFocus(editor.getContentComponent(), true);
            } finally { openingEditor = false; }
        }
        if (p.passiveRestore && (p.to.leftViewport != null || p.to.rightViewport != null)) {
            boolean stable = view.restoreViewport(p.to.leftViewport, p.to.rightViewport);
            p.stable = stable ? p.stable + 1 : 0;
            if (p.stable < 2 && !p.expired) {
                if (!p.queued) {
                    p.queued = true;
                    new com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, operation).addRequest(() -> {
                        p.queued = false;
                        if (pending == p) finish(viewer);
                    }, 50, ModalityState.nonModal());
                }
                return;
            }
        } else if (!p.passiveRestore) view.showLineStart();
        Location arrived = new Location(p.to.file, kind(p.wrapper), p.to.side, NavigationPosition.capture(editor.getDocument(), offset), p.to.intent);
        arrived.nativeBackFirst = p.to.nativeBackFirst;
        arrived.captureViewports(view);
        complete(p, arrived);
    }

    private void complete(Pending p, Location arrived) {
        detachPending();
        p.to.close();
        p.commit.accept(p.from, arrived);
        active = p.session;
        reason(kind(p.wrapper) == NodeKind.STAGED ? "已进入 HEAD ↔ INDEX" : kind(p.wrapper) == NodeKind.UNTRACKED ? "已进入空版本 ↔ 本地新增文件" : "已进入 INDEX ↔ 本地");
    }

    private void interruptViewportRestore() {
        Pending p = pending;
        if (p == null) return;
        // Stop moving the view, but still commit the target already displayed when rediff is ready.
        p.interrupted = true;
        if (p.session.stage.getActiveViewer() instanceof DiffViewerBase viewer) finish(viewer);
    }

    private boolean focusAllowed(Pending p) {
        if (!p.focus) return false;
        Component current = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        if (current == null || current == p.focusOwner.get()) return true;
        return p.session.stage.getActiveViewer() != null && SwingUtilities.isDescendingFrom(current, p.session.stage.getActiveViewer().getComponent());
    }

    private void fallback(Pending p, String why) {
        boolean focus = focusAllowed(p);
        detachPending();
        reason(why);
        if (p.passiveRestore && !selected(p.session)) { p.from.close(); p.to.close(); return; }
        openSource(p.session, p.from, p.to, focus, p.commit);
    }

    private boolean openSource(ReviewSession review, Location from, Location to, boolean focus, BiConsumer<Location, Location> commit) {
        if (!to.file.isValid()) { from.close(); to.close(); reason("目标文件已不存在，保留其他历史"); return false; }
        var document = FileDocumentManager.getInstance().getDocument(to.file);
        int offset = document == null ? -1 : to.position.resolve(document);
        openingEditor = true;
        Editor[] opened = new Editor[1];
        try {
            var descriptor = offset < 0 ? new OpenFileDescriptor(project, to.file) : new OpenFileDescriptor(project, to.file, offset);
            runNavigation(project, () -> opened[0] = FileEditorManager.getInstance(project).openTextEditor(descriptor.setUseCurrentWindow(true), focus));
        } finally { openingEditor = false; }
        Editor editor = opened[0];
        if (editor == null) { from.close(); to.close(); return false; }
        NavigationViewport viewport = to.side == Side.LEFT ? to.leftViewport : to.rightViewport;
        if (offset >= 0 && viewport != null) restoreSourceViewport(editor, viewport.copy());
        Location arrived = new Location(to.file, null, Side.RIGHT, NavigationPosition.capture(editor.getDocument(), editor.getCaretModel().getOffset()), to.intent);
        arrived.nativeBackFirst = to.nativeBackFirst;
        if (offset >= 0 && viewport != null) arrived.rightViewport = viewport.copy();
        else arrived.rightViewport = new NavigationViewport(editor);
        to.close();
        commit.accept(from, arrived);
        active = review;
        if (offset < 0) reason("无法确认目标位置，已打开源码文件而未使用旧坐标");
        else updateStatus();
        return true;
    }

    void cancelSourceRestore() {
        if (sourceRestore != null) { Disposer.dispose(sourceRestore); sourceRestore = null; }
    }

    private void restoreSourceViewport(Editor editor, NavigationViewport viewport) {
        cancelSourceRestore();
        Disposable lifetime = Disposer.newDisposable("Review source viewport");
        sourceRestore = lifetime;
        Disposer.register(this, lifetime);
        Disposer.register(lifetime, viewport::close);
        var alarm = new com.intellij.util.Alarm(com.intellij.util.Alarm.ThreadToUse.SWING_THREAD, lifetime);
        long stamp = editor.getDocument().getModificationStamp();
        var window = FileEditorManagerEx.getInstanceEx(project).getCurrentWindow();
        com.intellij.ide.IdeEventQueue.getInstance().addDispatcher(event -> {
            if (event instanceof java.awt.event.KeyEvent key && key.getID() == java.awt.event.KeyEvent.KEY_PRESSED
                    || event instanceof java.awt.event.MouseEvent mouse && (mouse.getID() == java.awt.event.MouseEvent.MOUSE_PRESSED
                    || mouse.getID() == java.awt.event.MouseEvent.MOUSE_WHEEL)) cancelSourceRestore();
            return false;
        }, lifetime);
        Runnable restore = new Runnable() {
            int attempts, stable;
            @Override public void run() {
                if (sourceRestore != lifetime) return;
                if (project.isDisposed() || editor.isDisposed() || editor.getDocument().getModificationStamp() != stamp
                        || FileEditorManagerEx.getInstanceEx(project).getCurrentWindow() != window
                        || FileEditorManager.getInstance(project).getSelectedTextEditor() != editor) { cancelSourceRestore(); return; }
                stable = viewport.restore(editor) ? stable + 1 : 0;
                if (stable >= 2 && !SourceStagingService.headerPending(editor) || ++attempts >= 100) cancelSourceRestore();
                else alarm.addRequest(this, 50, ModalityState.nonModal());
            }
        };
        restore.run();
    }

    boolean canTravel(DataContext context, int direction) {
        ReviewSession review = session(context, false);
        if (review == null || pending != null || review.history.current() == null || review.history.peek(direction) == null) return false;
        if (review.preview.equals(selectedFile())) {
            if (!matchesActiveRequest(review.stage)) return false;
            var node = (GitFileStatusNode) review.stage.getCurrentChange().getUserObject();
            Location current = review.history.current();
            return current.file.equals(node.getFilePath().getVirtualFile());
        }
        return selected(review);
    }

    boolean travel(DataContext context, int direction) {
        cancelPending();
        if (!canTravel(context, direction)) return false;
        ReviewSession review = session(context, false);
        Location from = snapshot(review, context);
        if (from == null) return false;
        while (review.history.peek(direction) != null && !review.history.peek(direction).file.isValid()) review.history.discardNext(direction);
        Location saved = review.history.peek(direction);
        if (saved == null) { from.close(); reason("已跳过不存在的历史文件"); return false; }
        Location to = saved.copy();
        IdeDocumentHistory.getInstance(project).reallyExcludeCurrentCommandAsNavigation();
        BiConsumer<Location, Location> commit = (departed, arrived) -> {
            review.history.commitTravel(direction, departed, arrived);
            checkpointNativeHistory(review);
        };
        var options = NavigationSettings.get(project).getState();
        boolean unstagedOnly = options.targetScope == NavigationSettings.TargetScope.FOLLOW_TARGET;
        if (to.intent == ViewIntent.SOURCE || !unstagedOnly && to.kind == null) return openSource(review, from, to, true, commit);
        Wrapper target;
        if (unstagedOnly) {
            target = findTarget(review.stage, to.file, null, options.targetScope);
            if (target != null && to.intent != ViewIntent.MANUAL_DIFF && !options.openNewFilesInDiff
                    && isNewFile((GitFileStatusNode) target.getUserObject())) {
                to.intent = ViewIntent.SOURCE;
                return openSource(review, from, to, true, commit);
            }
        } else {
            // Explicit staged-only review retains its original version-aware history behavior.
            target = findExactTarget(review.stage, to.file, to.kind);
            if (target == null) target = findTarget(review.stage, to.file, null, NavigationSettings.TargetScope.FOLLOW_TARGET);
            if (target == null) target = findTarget(review.stage, to.file, null, NavigationSettings.TargetScope.STAGED_ONLY);
        }
        if (target == null) {
            reason("历史文件已无可用 Diff，打开源码并保留审阅路径");
            return openSource(review, from, to, true, commit);
        }
        if (to.kind != kind(target)) {
            to.side = Side.RIGHT;
            to.clearViewports();
        }
        to.kind = kind(target);
        return start(review, target, from, to, true, commit, true);
    }

    boolean prepareTravel(DataContext context, int direction) {
        cancelPending();
        ReviewSession review = session(context, false);
        if (review != null) {
            // A later native tab/source transition takes precedence over the older review chain.
            // Custom Review Back/Forward still explicitly address that chain via travel().
            if (nativeHistoryChanged(review) || direction < 0 && review.history.current() != null && review.history.current().nativeBackFirst) return false;
        }
        return canTravel(context, direction);
    }

    private void record(ReviewSession review, Location from, Location to) {
        from.nativeBackFirst |= nativeHistoryChanged(review);
        review.history.record(from, to);
        checkpointNativeHistory(review);
    }

    private boolean nativeHistoryChanged(ReviewSession review) {
        var nativeHistory = (com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl) IdeDocumentHistory.getInstance(project);
        return !sameNativePlaces(review.nativeBack, nativeHistory.getBackPlaces()) || !sameNativePlaces(review.nativeForward, nativeHistory.getForwardPlaces());
    }

    private static boolean sameNativePlaces(java.util.List<com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl.PlaceInfo> saved,
                                           java.util.List<com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl.PlaceInfo> actual) {
        if (saved.size() != actual.size()) return false;
        for (int i = 0; i < saved.size(); i++) {
            var before = saved.get(i); var now = actual.get(i);
            if (before == now) continue;
            // Native Back/Forward recreates PlaceInfo. Compare exact state, not object identity
            // or the SDK's merge predicate, which may merge nearby but distinct source positions.
            if (!before.getFile().equals(now.getFile()) || before.getWindow() != now.getWindow()
                    || !Objects.equals(before.getEditorTypeId(), now.getEditorTypeId())
                    || !Objects.equals(before.getNavigationState(), now.getNavigationState())) return false;
        }
        return true;
    }

    private void checkpointNativeHistory(ReviewSession review) {
        var nativeHistory = (com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl) IdeDocumentHistory.getInstance(project);
        review.nativeBack = java.util.List.copyOf(nativeHistory.getBackPlaces());
        review.nativeForward = java.util.List.copyOf(nativeHistory.getForwardPlaces());
    }

    private Location snapshot(ReviewSession review, DataContext context) {
        if (processor(context) == review.stage || review.preview.equals(selectedFile())) return snapshotDiff(review.stage);
        Editor editor = FileEditorManager.getInstance(project).getSelectedTextEditor();
        VirtualFile file = editor == null ? null : FileDocumentManager.getInstance().getFile(editor.getDocument());
        Location current = review.history.current();
        ViewIntent intent = current != null && current.kind == null && current.file.equals(file) ? current.intent : ViewIntent.REVIEW;
        if (file == null || !file.isInLocalFileSystem()) return null;
        Location location = new Location(file, null, Side.RIGHT, NavigationPosition.capture(editor.getDocument(), editor.getCaretModel().getOffset()), intent);
        location.nativeBackFirst = current != null && current.kind == null && current.file.equals(file) && current.nativeBackFirst;
        location.rightViewport = new NavigationViewport(editor);
        return location;
    }

    private Location snapshotDiff(GitStageDiffRequestProcessor stage) {
        StageDiffView view = StageDiffView.current(stage);
        if (view == null) return null;
        var node = (GitFileStatusNode) stage.getCurrentChange().getUserObject();
        VirtualFile file = node.getFilePath().getVirtualFile();
        if (file == null) return null;
        Editor editor = view.currentEditor();
        ReviewSession review = sessions.get(stage);
        Location current = review == null ? null : review.history.current();
        ViewIntent intent = current != null && current.file.equals(file) && current.kind == node.getKind()
                ? current.intent : ViewIntent.MANUAL_DIFF;
        Location location = new Location(file, node.getKind(), view.side(editor),
                NavigationPosition.capture(editor.getDocument(), editor.getCaretModel().getOffset()), intent);
        location.nativeBackFirst = current != null && current.file.equals(file) && current.kind == node.getKind() && current.nativeBackFirst;
        location.captureViewports(view);
        return location;
    }

    private static Wrapper findTarget(GitStageDiffRequestProcessor stage, VirtualFile file, NodeKind required, NavigationSettings.TargetScope scope) {
        Wrapper best = null;
        for (Wrapper wrapper : stage.iterateAllChanges()) {
            if (!(wrapper.getUserObject() instanceof GitFileStatusNode node) || !file.equals(node.getFilePath().getVirtualFile())) continue;
            NodeKind kind = node.getKind();
            if (required != null && kind != required) continue;
            if (scope != NavigationSettings.TargetScope.STAGED_ONLY && (kind == NodeKind.UNSTAGED || kind == NodeKind.UNTRACKED)) return wrapper;
            if (scope == NavigationSettings.TargetScope.STAGED_ONLY && kind == NodeKind.STAGED) best = wrapper;
        }
        return best;
    }

    private static Wrapper findExactTarget(GitStageDiffRequestProcessor stage, VirtualFile file, NodeKind required) {
        if (required == null) return null;
        return findTarget(stage, file, required, required == NodeKind.STAGED
                ? NavigationSettings.TargetScope.STAGED_ONLY : NavigationSettings.TargetScope.FOLLOW_TARGET);
    }

    private static NodeKind kind(Wrapper wrapper) { return ((GitFileStatusNode) wrapper.getUserObject()).getKind(); }
    private static boolean isNewFile(GitFileStatusNode node) {
        var status = node.getStatus();
        return !status.isConflicted() && (status.isUntracked() || status.getIndex() == 'A' && status.getOrigPath() == null);
    }
    private static boolean supported(FrameDiffTool.DiffViewer viewer) { return StageDiffView.of(viewer) != null; }
    private static boolean selectionContainsTarget(Pending p) {
        return !p.session.stage.isDisposed() && p.session.stage.getStageTree().selectedStatusNodes().contains(p.wrapper.getUserObject());
    }
    private static boolean matchesActiveRequest(GitStageDiffRequestProcessor stage) {
        return StageDiffView.current(stage) != null;
    }
    private VirtualFile previewFile(GitStageDiffRequestProcessor stage) {
        for (var editor : FileEditorManager.getInstance(project).getAllEditors()) {
            if (editor instanceof DiffEditorViewerFileEditor diff && diff.getEditorViewer() == stage) return editor.getFile();
        }
        return null;
    }
    private VirtualFile selectedFile() {
        EditorWindow window = FileEditorManagerEx.getInstanceEx(project).getCurrentWindow();
        return window == null ? null : window.getSelectedFile();
    }
    private void reason(String text) { lastReason = text; updateStatus(); }
    private void updateStatus() {
        var status = WindowManager.getInstance().getStatusBar(project);
        if (status != null) status.updateWidget(ReviewStatusWidget.ID);
    }
    private void remove(ReviewSession review) {
        if (pending != null && pending.session == review) cancelPending();
        sessions.remove(review.stage);
        review.close();
        if (active == review) active = null;
        updateStatus();
    }
    private void detachPending() {
        if (pending != null) pending.session.stage.getContext().putUserData(OWNER, null);
        pending = null;
        if (operation != null) { Disposer.dispose(operation); operation = null; }
    }
    private void cancelPending() {
        cancelSourceRestore();
        Pending abandoned = pending;
        detachPending();
        if (abandoned != null) { abandoned.from.close(); abandoned.to.close(); }
    }
    @Override public void dispose() {
        cancelPending();
        sessions.values().forEach(ReviewSession::close);
        sessions.clear();
        paused.clear();
        active = null;
    }

    private static final class ReviewSession {
        final GitStageDiffRequestProcessor stage;
        final VirtualFile preview;
        final WeakReference<EditorWindow> window;
        final ReviewHistory<Location> history = new ReviewHistory<>(100, Location::samePlace, Location::close);
        Location parked;
        java.util.List<com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl.PlaceInfo> nativeBack = java.util.List.of(), nativeForward = java.util.List.of();
        ReviewSession(GitStageDiffRequestProcessor stage, VirtualFile preview, EditorWindow window) {
            this.stage = stage; this.preview = preview; this.window = new WeakReference<>(window);
        }
        void close() { history.clear(); if (parked != null) { parked.close(); parked = null; } }
    }
    private enum ViewIntent { REVIEW, MANUAL_DIFF, SOURCE }
    private static final class Location implements AutoCloseable {
        final VirtualFile file;
        NodeKind kind;
        Side side;
        final NavigationPosition position;
        ViewIntent intent;
        boolean nativeBackFirst;
        NavigationViewport leftViewport, rightViewport;
        Location(VirtualFile file, NodeKind kind, Side side, NavigationPosition position) {
            this(file, kind, side, position, ViewIntent.REVIEW);
        }
        Location(VirtualFile file, NodeKind kind, Side side, NavigationPosition position, ViewIntent intent) {
            this.file = file; this.kind = kind; this.side = side; this.position = position; this.intent = intent;
        }
        boolean samePlace(Location other) { return file.equals(other.file); }
        void captureViewports(StageDiffView view) {
            if (view.editor(Side.LEFT) != null) leftViewport = new NavigationViewport(view.editor(Side.LEFT));
            rightViewport = new NavigationViewport(view.editor(Side.RIGHT));
        }
        void clearViewports() {
            if (leftViewport != null) { leftViewport.close(); leftViewport = null; }
            if (rightViewport != null) { rightViewport.close(); rightViewport = null; }
        }
        Location copy() {
            Location copy = new Location(file, kind, side, position.copy(), intent);
            copy.nativeBackFirst = nativeBackFirst;
            if (leftViewport != null) copy.leftViewport = leftViewport.copy();
            if (rightViewport != null) copy.rightViewport = rightViewport.copy();
            return copy;
        }
        @Override public void close() {
            position.close();
            clearViewports();
        }
    }
    private static final class Pending {
        final ReviewSession session;
        final Wrapper wrapper;
        final Location from;
        final Location to;
        final boolean focus;
        final WeakReference<Component> focusOwner;
        final BiConsumer<Location, Location> commit;
        boolean passiveRestore;
        boolean positioned, queued, expired, interrupted;
        int stable;
        final java.util.Set<DiffViewerBase> watched = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
        Pending(ReviewSession session, Wrapper wrapper, Location from, Location to, boolean focus, Component focusOwner, BiConsumer<Location, Location> commit) {
            this.session = session; this.wrapper = wrapper; this.from = from; this.to = to;
            this.focus = focus; this.focusOwner = new WeakReference<>(focusOwner); this.commit = commit;
        }
    }
}
