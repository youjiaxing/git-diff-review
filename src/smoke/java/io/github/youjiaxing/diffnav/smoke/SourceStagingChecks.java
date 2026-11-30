package io.github.youjiaxing.diffnav.smoke;

import com.intellij.diff.editor.DiffEditorViewerFileEditor;
import com.intellij.diff.tools.util.side.TwosideTextDiffViewer;
import com.intellij.ide.DataManager;
import com.intellij.find.EditorSearchSession;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.IdeActions;
import com.intellij.openapi.actionSystem.ex.ActionUtil;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.*;
import com.intellij.openapi.editor.impl.DocumentMarkupModel;
import com.intellij.openapi.editor.markup.ActiveGutterRenderer;
import com.intellij.openapi.editor.markup.RangeHighlighter;
import com.intellij.openapi.fileEditor.*;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vcs.ex.LineStatusMarkerRenderer;
import com.intellij.openapi.vcs.impl.LineStatusTrackerManager;
import com.intellij.openapi.vfs.LocalFileSystem;
import git4idea.index.GitStageLineStatusTracker;
import git4idea.index.GitStageTracker;
import git4idea.index.ui.*;
import io.github.youjiaxing.diffnav.*;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.nio.file.*;
import java.util.List;
import java.util.function.BiConsumer;
import javax.swing.JButton;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;

/** Real source editors, native markers and actual Git writes in the isolated source-only sandbox. */
final class SourceStagingChecks {
    private static final String HEAD = "header\nold-one\nanchor\nold-two\ntail\n";
    private static final String STAGED = "header\nstaged-one\nanchor\nold-two\ntail\n";
    private static final String LOCAL = "header\nstaged-one\nanchor\nlocal-two\ntail\n";
    private final Project project;
    private final BiConsumer<Boolean, String> check;
    private Editor source;
    private com.intellij.openapi.vfs.VirtualFile file;
    private int step, ticks;
    private int cancelProbe;
    private String beforeDiff;
    private ActiveGutterRenderer original;
    private GitStageDiffRequestProcessor diff;
    private boolean rebuiltMarker;
    private JTextComponent findField;
    private String findBaseline;
    private EditorSearchSession findSession;
    private Component findHeader;
    private int expectedMatch, findNavigations;
    private long generationBeforeClose;
    private Rectangle sourceArea;
    private Component sourceHeader;
    private String beforeEnterIndex;
    private com.intellij.openapi.application.AccessToken autoSave;
    private Document vetoDocument;
    private final com.intellij.openapi.Disposable saveVetoLifetime = com.intellij.openapi.util.Disposer.newDisposable("Source staging unsaved check");
    SourceStagingChecks(Project project, BiConsumer<Boolean, String> check) { this.project = project; this.check = check; }

    boolean tick() throws Exception {
        if (ticks > 0 && ticks % 30 == 0 && source != null && binding() != null) {
            var ready = field(binding(), "ready");
            Files.writeString(Path.of(System.getProperty("diffnav.smoke.report")), "SOURCE-WAIT step=" + step + " ready=" + (ready != null)
                    + " unsaved=" + FileDocumentManager.getInstance().isDocumentUnsaved(source.getDocument())
                    + " selectedSource=" + (FileEditorManager.getInstance(project).getSelectedTextEditor() == source)
                    + " selection=" + source.getSelectionModel().getSelectionStart() + ".." + source.getSelectionModel().getSelectionEnd()
                    + " summary=" + (ready == null ? "" : field(ready, "summary"))
                    + " buttons=" + button("stage").isVisible() + "/" + button("unstage").isVisible() + "/" + button("stagedDiff").isVisible() + "\n", StandardOpenOption.APPEND);
        }
        if (++ticks > 450) throw new AssertionError("Source staging timeout at " + step + ", header=" + (source == null ? null : source.getHeaderComponent()) + ", reason=" + project.getService(StageNavigationService.class).getLastReason());
        var manager = FileEditorManager.getInstance(project);
        if (step == 0) {
            autoSave = com.intellij.ide.SaveAndSyncHandler.getInstance().disableAutoSave();
            com.intellij.openapi.fileEditor.FileDocumentSynchronizationVetoer.EP_NAME.getPoint().registerExtension(
                    new com.intellij.openapi.fileEditor.FileDocumentSynchronizationVetoer() {
                        @Override public boolean maySaveDocument(Document document, boolean explicit) { return document != vetoDocument; }
                    }, saveVetoLifetime);
            com.intellij.ide.GeneralSettings.getInstance().setAutoSaveIfInactive(false);
            com.intellij.ide.GeneralSettings.getInstance().setSaveOnFrameDeactivation(false);
            var path = Path.of(project.getBasePath(), "source-staging.txt");
            Files.writeString(path, HEAD); git("add", "--", "source-staging.txt"); git("commit", "-m", "source staging fixture", "--only", "--", "source-staging.txt");
            Files.writeString(path, STAGED); git("add", "--", "source-staging.txt"); Files.writeString(path, LOCAL);
            file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            if (file == null) return false;
            source = manager.openTextEditor(new OpenFileDescriptor(project, file), true);
            var repository = git4idea.repo.GitRepositoryManager.getInstance(project).getRepositoryForFileQuick(file);
            com.intellij.openapi.application.ApplicationManager.getApplication().executeOnPooledThread(repository::update);
            com.intellij.openapi.vcs.changes.VcsDirtyScopeManager.getInstance(project).fileDirty(file);
            GitStageTracker.getInstance(project).updateTrackerState();
            project.getService(SourceStagingService.class).refresh(); next();
        } else if (step == 1) {
            if (!ready()) return false;
            var marker = marker(); if (marker == null || !marker.getLineMarkerRenderer().getClass().getName().contains("SourceMarkerService$Proxy")) return false;
            Object proxy = marker.getLineMarkerRenderer(); original = (ActiveGutterRenderer) field(proxy, "original");
            check.accept(original.getClass().getName().contains("LineStatusGutterMarkerRendererWithPopup"), "source marker proxies native renderer without adding a track");
            check.accept(source.getInlayModel().getAfterLineEndElementsInRange(0, source.getDocument().getTextLength()).size() >= 2, "source change blocks show persistent status text");
            if (!markerState("staged-one", STAGED, true, false) || !markerState("local-two", STAGED, false, true)) return false;
            capture("source-staging-initial.png");
            sourceArea = source.getScrollingModel().getVisibleArea(); sourceHeader = source.getHeaderComponent();
            select("local-two"); next();
        } else if (step == 2) {
            if (cancelProbe == 1) {
                if (!ready()) return false;
                check.accept(index().equals(STAGED), "changing selection before queued source Stage cancels the old write");
                cancelProbe = 2; select("local-two"); return false;
            }
            if (!button("stage").isVisible() || toolbarButton("Stage 选中行") == null) return false;
            var toolbar = selectionPopup();
            check.accept(toolbar != null && toolbar.isVisible(), "source selection automatically exposes the nearby compact toolbar");
            check.accept(source.getHeaderComponent() == sourceHeader && source.getScrollingModel().getVisibleArea().equals(sourceArea),
                    "source selection toolbar leaves the editor header and viewport unchanged [before=" + sourceArea
                            + ", after=" + source.getScrollingModel().getVisibleArea() + ", sameHeader=" + (source.getHeaderComponent() == sourceHeader) + "]");
            check.accept(SwingUtilities.isDescendingFrom(KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner(), source.getContentComponent()),
                    "source selection toolbar keeps keyboard focus in code");
            check.accept(!button("unstage").isVisible(), "local-only source selection offers Stage without guessed Unstage");
            if (cancelProbe == 0) {
                toolbarButton("Stage 选中行").doClick(); source.getSelectionModel().removeSelection(); cancelProbe = 1; return false;
            }
            toolbarButton("Stage 选中行").doClick(); next();
        } else if (step == 3) {
            if (!index().equals(LOCAL) || !ready() || toolbarButton("Unstage 选中行") == null) return false;
            if (!markerState("local-two", LOCAL, true, false)) return false;
            check.accept(source.getDocument().getText().equals(LOCAL) && Files.readString(Path.of(file.getPath())).equals(LOCAL), "source Stage preserves local document and disk");
            check.accept(manager.getSelectedTextEditor() == source && source.getSelectionModel().getSelectedText().equals("local-two"), "source Stage retains editor and selection");
            check.accept(source.getScrollingModel().getVisibleArea().equals(sourceArea), "floating source Stage preserves the reading viewport");
            toolbarButton("Unstage 选中行").doClick(); next();
        } else if (step == 4) {
            if (!index().equals(STAGED) || !ready()) return false;
            if (!markerState("local-two", STAGED, false, true)) return false;
            check.accept(source.getDocument().getText().equals(LOCAL), "source Unstage only changes selected index content");
            select("staged-one"); next();
        } else if (step == 5) {
            if (!button("unstage").isVisible()) return false;
            button("unstage").doClick(); next();
        } else if (step == 6) {
            if (!index().equals(HEAD) || !ready() || !button("stage").isVisible()) return false;
            check.accept(source.getDocument().getText().equals(LOCAL), "unstaging original staged selection keeps unselected local changes");
            button("stage").doClick(); next();
        } else if (step == 7) {
            if (!index().equals(STAGED) || !ready()) return false;
            vetoDocument = source.getDocument();
            WriteCommandAction.runWriteCommandAction(project, () -> {
                int at = source.getDocument().getText().indexOf("staged-one");
                source.getDocument().replaceString(at, at + "staged-one".length(), "edited-one");
            });
            select("edited-one"); next();
        } else if (step == 8) {
            if (!ready()) return false;
            if (!markerState("edited-one", STAGED, true, true)) return false;
            check.accept(FileDocumentManager.getInstance().isDocumentUnsaved(source.getDocument()) && !button("stage").isVisible(),
                    "unsaved source does not offer executable Stage");
            check.accept(toolbarButton("Stage 选中行") != null && !toolbarButton("Stage 选中行").isEnabled(),
                    "unsaved source selection exposes a disabled nearby Stage with a save explanation");
            vetoDocument = null;
            FileDocumentManager.getInstance().saveDocument(source.getDocument()); next();
        } else if (step == 9) {
            if (!ready() || !button("stagedDiff").isVisible() || !button("stage").isVisible()) return false;
            if (!markerState("edited-one", STAGED, true, true)) return false;
            check.accept(!button("unstage").isVisible(), "edited staged content requires selecting actual INDEX content in Diff");
            check.accept(index().equals(STAGED), "editing and saving source preserves previous staged version");
            var tracker = (GitStageLineStatusTracker) LineStatusTrackerManager.getInstanceImpl(project).getLineStatusTracker(source.getDocument());
            var range = tracker.getRanges().stream().filter(r -> r.getHasStaged() && r.getHasUnstaged()).findFirst().orElse(null);
            check.accept(range != null, "native tracker exposes staged and subsequent local edit together");
            var marker = marker(); var renderer = (ActiveGutterRenderer) marker.getLineMarkerRenderer();
            var gutter = ((com.intellij.openapi.editor.ex.EditorEx) source).getGutterComponentEx();
            var area = com.intellij.openapi.diff.LineStatusMarkerDrawUtil.getGutterArea(source);
            int y = source.logicalPositionToXY(new LogicalPosition(range.getLine1(), 0)).y + source.getLineHeight() / 2;
            var event = new MouseEvent(gutter, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, area.first + 1, y, 1, false, MouseEvent.BUTTON1);
            check.accept(renderer.canDoAction(source, event), "custom marker keeps native click hit testing");
            renderer.doAction(source, event); next();
        } else if (step == 10) {
            var popupService = com.intellij.openapi.vcs.ex.LineStatusMarkerPopupService.getInstance();
            var lifetime = (com.intellij.openapi.util.CheckedDisposable) field(popupService, "activePopupDisposable");
            if (lifetime == null || lifetime.isDisposed()) return false;
            check.accept(true, "marker click opens a native code comparison popup");
            popupService.closeActivePopup();
            capture("source-staging-mixed.png");
            NavigationSettings.get(project).getState().sourceStaging = false;
            project.getService(StageNavigationService.class).settingsChanged();
            check.accept(marker().getLineMarkerRenderer() == original, "disabling source enhancement restores original renderer identity");
            check.accept(source.getInlayModel().getAfterLineEndElementsInRange(0, source.getDocument().getTextLength()).isEmpty(), "disabling source enhancement removes its text annotations");
            NavigationSettings.get(project).getState().sourceStaging = true;
            project.getService(StageNavigationService.class).settingsChanged(); next();
        } else if (step == 11) {
            if (!ready() || !button("stagedDiff").isVisible()) return false;
            if (!rebuiltMarker) {
                var tracker = (GitStageLineStatusTracker) LineStatusTrackerManager.getInstanceImpl(project).getLineStatusTracker(source.getDocument());
                marker().dispose();
                ((LineStatusMarkerRenderer) field(tracker, "renderer")).scheduleUpdate();
                rebuiltMarker = true; return false;
            }
            if (marker() == null || !marker().getLineMarkerRenderer().getClass().getName().contains("SourceMarkerService$Proxy")) return false;
            check.accept(true, "native highlighter rebuilding restores enhancement without an extra track");
            beforeDiff = index(); button("stagedDiff").doClick(); next();
        } else if (step == 12) {
            for (var editor : manager.getAllEditors()) if (editor instanceof DiffEditorViewerFileEditor e && e.getEditorViewer() instanceof GitStageDiffRequestProcessor p) diff = p;
            if (diff == null || diff.getCurrentChange() == null || !(diff.getCurrentChange().getUserObject() instanceof GitFileStatusNode node)
                    || node.getKind() != NodeKind.STAGED || !(diff.getActiveViewer() instanceof TwosideTextDiffViewer two) || two.hasPendingRediff()) return false;
            if (!two.getEditor2().getDocument().getText().contains("staged-one")) return false;
            check.accept(index().equals(beforeDiff) && java.util.Arrays.asList(manager.getOpenFiles()).contains(file), "opening staged Diff writes nothing and preserves source tab");
            select(two.getEditor2(), "staged-one"); next();
        } else if (step == 13) {
            var two = (TwosideTextDiffViewer) diff.getActiveViewer();
            var action = ActionManager.getInstance().getAction("DiffNavigation.SelectedLines");
            var context = DataManager.getInstance().getDataContext(two.getEditor2().getContentComponent());
            var presentation = action.getTemplatePresentation().clone();
            var event = com.intellij.openapi.actionSystem.AnActionEvent.createEvent(context, presentation, "SourceStagingSmoke", com.intellij.openapi.actionSystem.ActionUiKind.NONE, null);
            action.update(event); if (!presentation.isEnabledAndVisible()) return false;
            ActionUtil.invokeAction(action, context, "SourceStagingSmoke", null, null); next();
        } else if (step == 14) {
            if (!index().equals(HEAD)) return false;
            if (!markerState("edited-one", HEAD, false, true)) return false;
            check.accept(Files.readString(Path.of(file.getPath())).contains("edited-one") && source.getDocument().getText().contains("local-two"), "reselected Diff Unstage keeps subsequent source edits and unselected work");
            manager.openTextEditor(new OpenFileDescriptor(project, file), true);
            var path = Path.of(project.getBasePath(), "source-deletion.txt");
            Files.writeString(path, "a\nold\nz\n"); git("add", "--", "source-deletion.txt"); git("commit", "-m", "source deletion fixture", "--only", "--", "source-deletion.txt");
            Files.writeString(path, "a\nz\n"); git("add", "--", "source-deletion.txt");
            file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            source = manager.openTextEditor(new OpenFileDescriptor(project, file), true);
            com.intellij.openapi.vcs.changes.VcsDirtyScopeManager.getInstance(project).fileDirty(file);
            GitStageTracker.getInstance(project).updateTrackerState(); next();
        } else if (step == 15) {
            if (!ready()) return false;
            select("z"); next();
        } else if (step == 16) {
            if (!ready()) return false;
            check.accept(button("stagedDiff").isVisible() && !button("unstage").isVisible(), "staged deletion exposes Diff fallback instead of an ineffective source action");
            autoSave.finish(); com.intellij.openapi.util.Disposer.dispose(saveVetoLifetime);
            var path = Path.of(project.getBasePath(), "find-focus.txt");
            var head = "head\nneedle one\nneedle two\nneedle three\nneedle four\ntail\n";
            Files.writeString(path, head); git("add", "--", "find-focus.txt"); git("commit", "-m", "find focus fixture", "--only", "--", "find-focus.txt");
            var local = "head\nneedle one\nneedle two\nneedle three\nneedle four\nneedle five\ntail\n";
            Files.writeString(path, local);
            file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path);
            source = FileEditorManager.getInstance(project).openTextEditor(new OpenFileDescriptor(project, file), true);
            com.intellij.openapi.vcs.changes.VcsDirtyScopeManager.getInstance(project).fileDirty(file);
            GitStageTracker.getInstance(project).updateTrackerState();
            project.getService(SourceStagingService.class).refresh(); next();
        } else if (step == 17) {
            if (!ready()) return false;
            var action = ActionManager.getInstance().getAction(IdeActions.ACTION_FIND);
            ActionUtil.invokeAction(action, DataManager.getInstance().getDataContext(source.getContentComponent()), "SourceFindFocusSmoke", null, null);
            next();
        } else if (step == 18) {
            findSession = EditorSearchSession.get(source);
            if (findSession == null) return false;
            findField = findSession.getComponent().getSearchTextComponent();
            findHeader = source.getHeaderComponent();
            check.accept(selectionPopup() == null, "opening native Find closes the source selection toolbar");
            findBaseline = source.getDocument().getText();
            findField.requestFocusInWindow(); findField.setText("needle");
            next();
        } else if (step == 19) {
            if (findSession.isSearchInProgress() || findSession.getSearchResults().getMatchesCount() != 5
                    || findSession.getSearchResults().getCursor() == null || !findHasFocus()) return false;
            enterNextMatch(); next();
        } else if (step == 20) {
            if (ticks < 4) return false;
            checkFindNavigation("Enter " + (++findNavigations));
            check.accept(findHasFocus(), "Find keeps keyboard focus after Enter " + findNavigations);
            if (findNavigations < 3) { enterNextMatch(); ticks = 0; return false; }
            source.getContentComponent().requestFocusInWindow(); next();
        } else if (step == 21) {
            var focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            if (focusOwner == null || !SwingUtilities.isDescendingFrom(focusOwner, source.getContentComponent())) return false;
            project.getService(SourceStagingService.class).refresh(); next();
        } else if (step == 22) {
            if (ticks < 4) return false;
            check.accept(EditorSearchSession.get(source) == findSession && source.getHeaderComponent() == findHeader,
                    "source focus and staging refresh preserve the active native Find session and header");
            expectedMatch = nextMatch();
            var nextButton = nextOccurrenceButton(findHeader);
            check.accept(nextButton != null, "native Find next-match toolbar button is available");
            nextButton.click(); next();
        } else if (step == 23) {
            if (ticks < 4) return false;
            checkFindNavigation("native next-match toolbar button with source focus");
            source.getContentComponent().requestFocusInWindow(); next();
        } else if (step == 24) {
            var focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            if (focusOwner == null || !SwingUtilities.isDescendingFrom(focusOwner, source.getContentComponent())) return false;
            project.getService(SourceStagingService.class).refresh();
            check.accept(((com.intellij.openapi.editor.ex.EditorEx) source).getPermanentHeaderComponent() == null
                            && (boolean) field(binding(), "refreshDeferred"),
                    "Find close fixture has source focus, deferred refresh and no permanent header");
            generationBeforeClose = (long) field(binding(), "generation");
            findSession.close(); next();
        } else if (step == 25) {
            var focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
            if (focusOwner == null || !SwingUtilities.isDescendingFrom(focusOwner, source.getContentComponent())) return false;
            if (!ready()) return false;
            check.accept(EditorSearchSession.get(source) == null && (long) field(binding(), "generation") > generationBeforeClose,
                    "native Find close resumes a fresh staging calculation while source already has focus");
            select("needle five"); next();
        } else if (step == 26) {
            if (toolbarButton("Stage 选中行") == null) return false;
            dispatchKey(source.getContentComponent(), KeyEvent.VK_ESCAPE, (char) 27); next();
        } else if (step == 27) {
            if (ticks < 3) return false;
            check.accept(selectionPopup() == null, "Escape dismisses the nearby source toolbar without clearing the selection");
            check.accept(source.getSelectionModel().getSelectedText().equals("needle five"), "Escape preserves the selected source text");
            project.getService(SourceStagingService.class).refresh(); next();
        } else if (step == 28) {
            if (ticks < 5 || !ready()) return false;
            check.accept(selectionPopup() == null, "background refresh does not reopen an Escape-dismissed toolbar");
            source.getSelectionModel().removeSelection();
            source.getCaretModel().moveToOffset(source.getDocument().getText().indexOf("needle five"));
            var queue = Toolkit.getDefaultToolkit().getSystemEventQueue(); long now = System.currentTimeMillis();
            queue.postEvent(new KeyEvent(source.getContentComponent(), KeyEvent.KEY_PRESSED, now, KeyEvent.SHIFT_DOWN_MASK, KeyEvent.VK_END, KeyEvent.CHAR_UNDEFINED));
            queue.postEvent(new KeyEvent(source.getContentComponent(), KeyEvent.KEY_RELEASED, now + 1, KeyEvent.SHIFT_DOWN_MASK, KeyEvent.VK_END, KeyEvent.CHAR_UNDEFINED)); next();
        } else if (step == 29) {
            if (toolbarButton("Stage 选中行") == null) return false;
            check.accept(source.getSelectionModel().getSelectedText().equals("needle five"), "keyboard selection reopens the source toolbar for the actual selected line");
            beforeEnterIndex = git("show", ":find-focus.txt");
            dispatchKey(source.getContentComponent(), KeyEvent.VK_ENTER, '\n'); next();
        } else if (step == 30) {
            if (ticks < 5) return false;
            check.accept(!source.getDocument().getText().equals(findBaseline) && git("show", ":find-focus.txt").equals(beforeEnterIndex),
                    "Enter with the source toolbar visible edits source normally and does not Stage");
            return true;
        }
        return false;
    }
    private boolean markerState(String text, String expectedIndex, boolean staged, boolean unstaged) throws Exception {
        var tracker = LineStatusTrackerManager.getInstanceImpl(project).getLineStatusTracker(source.getDocument());
        if (!(tracker instanceof GitStageLineStatusTracker git) || !git.isValid() || !git.getStagedDocument().getText().equals(expectedIndex)) return false;
        var h = marker();
        if (h == null || h.getLineMarkerRenderer() == null || !h.getLineMarkerRenderer().getClass().getName().contains("SourceMarkerService$Proxy")) return false;
        var watch = field(h.getLineMarkerRenderer(), "watch");
        var current = watch.getClass().getDeclaredMethod("current"); current.setAccessible(true);
        if (!(boolean) current.invoke(watch)) return false;
        int line = source.getDocument().getLineNumber(source.getDocument().getText().indexOf(text));
        Object found = null;
        for (var m : (List<?>) field(watch, "marks")) {
            var range = (com.intellij.openapi.vcs.ex.Range) m;
            if (range.getLine1() <= line && line < range.getLine2()) { found = m; break; }
        }
        check.accept(found != null && (boolean) field(found, "staged") == staged && (boolean) field(found, "unstaged") == unstaged,
                "live source marker step=" + step + " text=" + text + " staged=" + staged + " unstaged=" + unstaged);
        return true;
    }
    private void next() { step++; ticks = 0; }
    private void select(String text) { select(source, text); }
    private static void select(Editor editor, String text) {
        int at = editor.getDocument().getText().indexOf(text);
        if (at < 0) throw new AssertionError("No selection text: " + text);
        editor.getCaretModel().moveToOffset(at); editor.getSelectionModel().setSelection(at, at + text.length());
    }
    private boolean findHasFocus() {
        var focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        return focus != null && SwingUtilities.isDescendingFrom(focus, findField);
    }
    private int nextMatch() {
        int current = findSession.getSearchResults().getCursor().getStartOffset();
        int next = findBaseline.indexOf("needle", current + 1);
        return next >= 0 ? next : findBaseline.indexOf("needle");
    }
    private void enterNextMatch() {
        expectedMatch = nextMatch();
        dispatchKey(KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner(), KeyEvent.VK_ENTER, '\n');
    }
    private void checkFindNavigation(String trigger) {
        check.accept(EditorSearchSession.get(source) == findSession && source.getHeaderComponent() == findHeader && findField.isShowing(),
                trigger + " preserves the displayed native Find session and header");
        check.accept(findSession.getSearchResults().getCursor().getStartOffset() == expectedMatch
                        && source.getSelectionModel().getSelectionStart() == expectedMatch,
                trigger + " advances to the expected next match (expected=" + expectedMatch + ", cursor="
                        + findSession.getSearchResults().getCursor().getStartOffset() + ", selection="
                        + source.getSelectionModel().getSelectionStart() + ")");
        check.accept(findField.getText().equals("needle") && source.getDocument().getText().equals(findBaseline),
                trigger + " preserves query and source contents");
    }
    private static com.intellij.openapi.actionSystem.impl.ActionButton nextOccurrenceButton(Component component) {
        if (component instanceof com.intellij.openapi.actionSystem.impl.ActionButton button
                && button.getAction().getClass().getSimpleName().equals("NextOccurrenceAction")) return button;
        if (component instanceof Container parent) for (var child : parent.getComponents()) {
            var found = nextOccurrenceButton(child); if (found != null) return found;
        }
        return null;
    }
    private static void dispatchKey(Component target, int code, char character) {
        long now = System.currentTimeMillis();
        var queue = Toolkit.getDefaultToolkit().getSystemEventQueue();
        queue.postEvent(new KeyEvent(target, KeyEvent.KEY_PRESSED, now, 0, code, character));
        queue.postEvent(new KeyEvent(target, KeyEvent.KEY_TYPED, now, 0, KeyEvent.VK_UNDEFINED, character));
        queue.postEvent(new KeyEvent(target, KeyEvent.KEY_RELEASED, now + 1, 0, code, character));
    }
    private boolean ready() throws Exception {
        if (source == null || source.isDisposed() || binding() == null || field(binding(), "ready") == null || (boolean) field(binding(), "busy")) return false;
        var ticket = field(field(binding(), "ready"), "ticket");
        var method = ticket.getClass().getDeclaredMethod("current"); method.setAccessible(true);
        return (boolean) method.invoke(ticket);
    }
    private Object binding() throws Exception {
        var type = Class.forName("io.github.youjiaxing.diffnav.SourceStagingService");
        var method = type.getDeclaredMethod("binding", Editor.class); method.setAccessible(true); return method.invoke(null, source);
    }
    private JButton button(String field) throws Exception { return (JButton) field(binding(), field); }
    private com.intellij.openapi.ui.popup.JBPopup selectionPopup() throws Exception {
        if (binding() == null) return null;
        var toolbar = field(binding(), "selectionToolbar");
        if (toolbar == null) return null;
        var method = toolbar.getClass().getDeclaredMethod("popup"); method.setAccessible(true);
        return (com.intellij.openapi.ui.popup.JBPopup) method.invoke(toolbar);
    }
    private JButton toolbarButton(String text) throws Exception {
        var popup = selectionPopup(); return popup == null || !popup.isVisible() ? null : findButton(popup.getContent(), text);
    }
    private static JButton findButton(Component component, String text) {
        if (component instanceof JButton button && button.getText().equals(text)) return button;
        if (component instanceof Container parent) for (var child : parent.getComponents()) {
            var found = findButton(child, text); if (found != null) return found;
        }
        return null;
    }
    private static Object field(Object owner, String name) throws Exception { var f = owner.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(owner); }
    private RangeHighlighter marker() {
        for (var h : DocumentMarkupModel.forDocument(source.getDocument(), project, false).getAllHighlighters())
            if (Boolean.TRUE.equals(h.getUserData(LineStatusMarkerRenderer.Companion.getMAIN_KEY()))) return h;
        return null;
    }
    private String index() throws Exception { return git("show", ":source-staging.txt"); }
    private String git(String... args) throws Exception {
        var command = new java.util.ArrayList<String>(List.of("git", "-C", project.getBasePath())); command.addAll(List.of(args));
        var process = new ProcessBuilder(command).redirectErrorStream(true).start(); var output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new AssertionError(output); return output.replace("\r\n", "\n");
    }
    private void capture(String name) throws Exception {
        var component = source.getComponent();
        if (component.getWidth() <= 0 || component.getHeight() <= 0) return;
        var image = new java.awt.image.BufferedImage(component.getWidth(), component.getHeight(), java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics(); try { component.paint(g); } finally { g.dispose(); }
        javax.imageio.ImageIO.write(image, "png", Path.of(System.getProperty("diffnav.smoke.report")).getParent().resolve(name).toFile());
    }
}
