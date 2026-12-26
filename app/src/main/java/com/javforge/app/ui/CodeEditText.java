package com.javforge.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.EditText;

import com.javforge.app.core.Folding;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/** 带行号、语法高亮、错误行底色、代码块折叠的编辑框（1.8.1 行号绘制与按键路由已拆出）。 */
public class CodeEditText extends EditText {
    public interface OnFoldTapListener { void onFoldTap(int origLine); }
    public interface OnFoldStateListener { void onFoldStateChanged(boolean folded); }
    public interface OnCompletionKeyListener {
        boolean onCompletionKey(int keyCode, KeyEvent event);
        boolean onCompletionText(CharSequence text);
    }

    private final CompletionKeyRouter keyRouter = new CompletionKeyRouter();
    public void setOnCompletionKeyListener(final OnCompletionKeyListener l) {
        if (l == null) keyRouter.setListener(null);
        else keyRouter.setListener(new CompletionKeyRouter.Listener() {
            @Override public boolean onCompletionKey(int keyCode, KeyEvent event) { return l.onCompletionKey(keyCode, event); }
            @Override public boolean onCompletionText(CharSequence text) { return l.onCompletionText(text); }
        });
    }
    @Override public InputConnection onCreateInputConnection(EditorInfo outAttrs) { return keyRouter.wrap(super.onCreateInputConnection(outAttrs)); }
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) { if (keyRouter.onKeyDown(keyCode, event)) return true; return super.onKeyDown(keyCode, event); }
    @Override public boolean onKeyPreIme(int keyCode, KeyEvent event) { if (keyRouter.onKeyPreIme(keyCode, event)) return true; return super.onKeyPreIme(keyCode, event); }

    private static final int MAX_ANALYZE_LEN = 200000;
    private GutterRenderer gutterRenderer;
    private boolean wrapped = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private List<Folding.Block> blocks = new ArrayList<Folding.Block>();
    private final Map<Integer, Folding.Block> blockByStart = new HashMap<Integer, Folding.Block>();
    private final TreeSet<Integer> foldedStarts = new TreeSet<Integer>();
    private boolean folded = false;
    private String modelText = null;
    private Folding.Render render = null;
    private boolean internalChange = false;
    private OnFoldTapListener foldTapListener;
    private OnFoldStateListener foldStateListener;
    private float downX, downY;

    private static final class LintSpan extends BackgroundColorSpan { LintSpan() { super(0x33FF5555); } }
    private final List<LintSpan> lintSpans = new ArrayList<LintSpan>();

    private final Runnable highlightTask = new Runnable() {
        @Override public void run() {
            Editable e = getText();
            if (e != null && !folded && !internalChange) { JavaHighlighter.highlight(e); recomputeBlocks(e.toString()); }
        }
    };
    private final TextWatcher highlightWatcher = new TextWatcher() {
        @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
        @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        @Override public void afterTextChanged(Editable s) {
            if (internalChange) return;
            if (folded) { restoreFoldView(); return; }
            handler.removeCallbacks(highlightTask);
            handler.postDelayed(highlightTask, 250);
        }
    };

    public CodeEditText(Context context) { super(context); init(); }
    public CodeEditText(Context context, AttributeSet attrs) { super(context, attrs); init(); }
    public CodeEditText(Context context, AttributeSet attrs, int defStyleAttr) { super(context, attrs, defStyleAttr); init(); }
    private void init() {
        gutterRenderer = new GutterRenderer(getResources().getDisplayMetrics().scaledDensity, getResources().getDisplayMetrics().density);
        addTextChangedListener(highlightWatcher);
    }

    public void setOnFoldTapListener(OnFoldTapListener l) { this.foldTapListener = l; }
    public void setOnFoldStateListener(OnFoldStateListener l) { this.foldStateListener = l; }
    private Runnable selectionListener;
    public void setOnSelectionChangedListener(Runnable r) { this.selectionListener = r; }
    @Override protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        if (selectionListener != null && !isFolded()) selectionListener.run();
    }
    public void setWrapEnabled(boolean w) { wrapped = w; setHorizontallyScrolling(!w); requestLayout(); invalidate(); }
    public boolean isFolded() { return folded; }
    public String getCodeText() {
        if (folded && modelText != null) return modelText;
        CharSequence cs = getText(); return cs == null ? "" : cs.toString();
    }
    public int getFoldedCount() { return folded ? foldedStarts.size() : 0; }

    public boolean toggleFoldAt(int origLine) {
        if (origLine < 0) return false;
        if (!folded) {
            String code = getText() == null ? "" : getText().toString();
            if (code.length() > MAX_ANALYZE_LEN) return false;
            List<Folding.Block> bs = Folding.blocks(code);
            Folding.Block b = Folding.blockAt(bs, origLine);
            if (b == null) return false;
            modelText = code; blocks = bs; rebuildMap(); foldedStarts.clear(); foldedStarts.add(b.startLine);
            applyFoldRender(); notifyFoldState(); return true;
        } else {
            if (modelText == null) return false;
            if (blocks.isEmpty()) { blocks = Folding.blocks(modelText); rebuildMap(); }
            if (foldedStarts.contains(origLine)) foldedStarts.remove(origLine);
            else {
                Folding.Block b = Folding.blockAt(blocks, origLine);
                if (b == null) return false;
                if (render != null && (origLine >= render.origToDisplay.length || render.origToDisplay[origLine] < 0)) return false;
                foldedStarts.add(origLine);
            }
            if (foldedStarts.isEmpty()) exitFoldMode(); else applyFoldRender();
            notifyFoldState(); return true;
        }
    }
    public void unfoldAll() { if (folded) { foldedStarts.clear(); exitFoldMode(); notifyFoldState(); } }
    private void notifyFoldState() { if (foldStateListener != null) foldStateListener.onFoldStateChanged(folded); }
    private void applyFoldRender() {
        render = Folding.render(modelText, foldedStarts); folded = render.folded;
        if (!folded) { exitFoldMode(); return; }
        internalChange = true; setText(render.text); internalChange = false;
        clearLintSpans();
        Editable e = getText(); if (e != null) JavaHighlighter.highlight(e);
        int firstStart = foldedStarts.first();
        int dl = (render.origToDisplay != null && firstStart < render.origToDisplay.length) ? render.origToDisplay[firstStart] : 0;
        if (dl < 0) dl = 0;
        int off = Folding.displayLineOffset(render.text, dl);
        setSelection(Math.min(off, getText() == null ? 0 : getText().length())); invalidate();
    }
    private void exitFoldMode() {
        String restore = modelText == null ? "" : modelText;
        foldedStarts.clear(); render = null; folded = false;
        internalChange = true; setText(restore); internalChange = false; clearLintSpans();
        Editable e = getText(); if (e != null) JavaHighlighter.highlight(e);
        recomputeBlocks(restore);
        setSelection(Math.min(getSelectionStart(), getText() == null ? 0 : getText().length())); invalidate();
    }
    private void restoreFoldView() {
        if (render == null) return;
        internalChange = true; setText(render.text); internalChange = false;
        Editable e = getText(); if (e != null) JavaHighlighter.highlight(e);
        invalidate();
    }
    private void recomputeBlocks(String code) {
        if (code == null || code.length() > MAX_ANALYZE_LEN) { blocks = new ArrayList<Folding.Block>(); blockByStart.clear(); return; }
        blocks = Folding.blocks(code); rebuildMap();
    }
    private void rebuildMap() {
        blockByStart.clear();
        for (Folding.Block b : blocks) {
            if (!b.foldable()) continue;
            Folding.Block cur = blockByStart.get(b.startLine);
            if (cur == null || b.endLine > cur.endLine) blockByStart.put(b.startLine, b);
        }
    }

    public void setLintLines(int[] origLines) {
        clearLintSpans();
        if (folded || origLines == null || origLines.length == 0) return;
        Editable e = getText(); if (e == null) return;
        String text = e.toString();
        for (int line : origLines) {
            int start = Folding.lineOffset(text, line);
            if (start < 0 || start >= text.length()) continue;
            int end = text.indexOf('\n', start); if (end < 0) end = text.length();
            if (end <= start) continue;
            if (end - start > 500) end = start + 500;
            LintSpan span = new LintSpan(); e.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE); lintSpans.add(span);
        }
    }
    public void clearLintSpans() {
        Editable e = getText();
        if (e != null) for (LintSpan s : lintSpans) e.removeSpan(s);
        lintSpans.clear();
    }
    @Override protected void onDetachedFromWindow() { handler.removeCallbacks(highlightTask); super.onDetachedFromWindow(); }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) { downX = event.getX(); downY = event.getY(); }
        else if (action == MotionEvent.ACTION_UP && foldTapListener != null) {
            float xInView = event.getX() + getScrollX();
            if (xInView < getPaddingLeft() && Math.abs(event.getX() - downX) < dp(14) && Math.abs(event.getY() - downY) < dp(14)) {
                int origLine = lineAtY(event.getY());
                if (origLine >= 0) { foldTapListener.onFoldTap(origLine); return true; }
            }
        }
        return super.onTouchEvent(event);
    }
    private int lineAtY(float y) {
        Layout layout = getLayout(); if (layout == null) return -1;
        int yy = (int) (y - getExtendedPaddingTop() + getScrollY());
        int visual = layout.getLineForVertical(Math.max(0, yy));
        if (visual < 0 || visual >= layout.getLineCount()) return -1;
        int dispLogical;
        if (wrapped) {
            dispLogical = -1;
            for (int l = 0; l <= visual && l < layout.getLineCount(); l++) {
                int st = layout.getLineStart(l);
                if (st == 0 || getText().charAt(st - 1) == '\n') dispLogical++;
            }
            if (dispLogical < 0) dispLogical = 0;
        } else dispLogical = visual;
        if (folded && render != null) return dispLogical >= render.displayToOrig.length ? -1 : render.displayToOrig[dispLogical];
        return dispLogical;
    }

    @Override protected void onDraw(Canvas canvas) {
        Layout layout = getLayout();
        if (layout != null && gutterRenderer != null) {
            gutterRenderer.draw(canvas, layout, getText(), getScrollY(), getHeight(), getExtendedPaddingTop(),
                    getPaddingLeft(), getScrollX(), wrapped, folded, render, foldedStarts, blockByStart);
        }
        super.onDraw(canvas);
    }
    private int dp(int v) { return (int) (getResources().getDisplayMetrics().density * v + 0.5f); }
}
