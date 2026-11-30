package io.github.youjiaxing.diffnav;

import com.intellij.openapi.editor.Editor;
import java.awt.Point;

/** A copyable history viewport, anchored to content rather than an obsolete line number. */
final class NavigationViewport implements AutoCloseable {
    private final NavigationPosition caret, anchor;
    private final int relativeY, x;

    NavigationViewport(Editor editor) {
        caret = NavigationPosition.capture(editor.getDocument(), editor.getCaretModel().getOffset());
        var area = editor.getScrollingModel().getVisibleArea();
        int offset = editor.visualPositionToOffset(editor.xyToVisualPosition(new Point(0, area.y)));
        anchor = NavigationPosition.capture(editor.getDocument(), offset);
        relativeY = editor.offsetToXY(offset).y - area.y;
        x = area.x;
    }
    private NavigationViewport(NavigationPosition caret, NavigationPosition anchor, int relativeY, int x) {
        this.caret = caret; this.anchor = anchor; this.relativeY = relativeY; this.x = x;
    }
    NavigationViewport copy() { return new NavigationViewport(caret.copy(), anchor.copy(), relativeY, x); }

    /** Returns true once layout and scroll already match; ambiguous anchors retain caret positioning. */
    boolean restore(Editor editor) {
        int offset = anchor.resolve(editor.getDocument());
        if (offset < 0) return true;
        var area = editor.getScrollingModel().getVisibleArea();
        if (!editor.getContentComponent().isShowing() || area.width <= 0 || area.height <= 0) return false;
        int savedCaret = caret.resolve(editor.getDocument());
        boolean sameCaret = savedCaret < 0 || editor.getCaretModel().getOffset() == savedCaret;
        int y = Math.max(0, editor.offsetToXY(offset).y - relativeY);
        boolean sameScroll = Math.abs(area.x - x) <= 1 && Math.abs(area.y - y) <= 1;
        if (sameCaret && sameScroll) return true;
        if (savedCaret >= 0) editor.getCaretModel().moveToOffset(savedCaret);
        var scroll = editor.getScrollingModel(); scroll.disableAnimation();
        try { scroll.scroll(x, y); } finally { scroll.enableAnimation(); }
        // At document ends the platform may clamp the requested scroll; don't retry forever.
        return sameCaret && area.equals(scroll.getVisibleArea());
    }
    @Override public void close() { caret.close(); anchor.close(); }
}
