package com.javforge.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.Layout;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.BackgroundColorSpan;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.EditText;

import com.javforge.app.core.Folding;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * 带行号、语法高亮、语法错误行底色和“代码块折叠”的代码编辑框。
 * 点击左侧行号栏（gutter）：该行有可折叠块（class / 方法 / for / if / while / try…）时切换折叠/展开。
 * 折叠状态下显示的是渲染后的文本，用户输入会被拦截并还原；真实代码保存在 modelText 里，展开后完全还原。
 */
public class CodeEditText extends EditText {

    public interface OnFoldTapListener {
        void onFoldTap(int origLine);
    }

    public interface OnFoldStateListener {
        void onFoldStateChanged(boolean folded);
    }

    private static final int MAX_ANALYZE_LEN = 200000;

    private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean wrapped = false;
    private final Handler handler = new Handler(Looper.getMainLooper());

    // ---- 折叠状态 ----
    private List<Folding.Block> blocks = new ArrayList<Folding.Block>();
    private final Map<Integer, Folding.Block> blockByStart = new HashMap<Integer, Folding.Block>();
    private final TreeSet<Integer> foldedStarts = new TreeSet<Integer>();
    private boolean folded = false;
    private String modelText = null;
    private Folding.Render render = null;
    private boolean internalChange = false;
    private OnFoldTapListener foldTapListener;
    private OnFoldStateListener foldStateListener;

    private float downX;
    private float downY;

    // ---- 语法提示（错误行底色）----
    private static final class LintSpan extends BackgroundColorSpan {
        LintSpan() {
            super(0x33FF5555);
        }
    }

    private final List<LintSpan> lintSpans = new ArrayList<LintSpan>();

    private final Runnable highlightTask = new Runnable() {
        @Override
        public void run() {
            Editable e = getText();
            if (e != null && !folded && !internalChange) {
                JavaHighlighter.highlight(e);
                recomputeBlocks(e.toString());
            }
        }
    };

    private final TextWatcher highlightWatcher = new TextWatcher() {
        @Override
        public void beforeTextChanged(CharSequence s, int start, int count, int after) {
        }

        @Override
        public void onTextChanged(CharSequence s, int start, int before, int count) {
        }

        @Override
        public void afterTextChanged(Editable s) {
            if (internalChange) {
                return;
            }
            if (folded) {
                // 折叠时禁止编辑：把被修改的显示文本还原成折叠渲染结果
                restoreFoldView();
                return;
            }
            handler.removeCallbacks(highlightTask);
            handler.postDelayed(highlightTask, 250);
        }
    };

    public CodeEditText(Context context) {
        super(context);
        init();
    }

    public CodeEditText(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public CodeEditText(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        numPaint.setTextSize(getResources().getDisplayMetrics().scaledDensity * 11f);
        numPaint.setColor(0xFF5C6370);
        numPaint.setTypeface(Typeface.MONOSPACE);
        numPaint.setTextAlign(Paint.Align.RIGHT);

        foldPaint.setTextSize(getResources().getDisplayMetrics().scaledDensity * 12f);
        foldPaint.setColor(0xFF4EC9B0);
        foldPaint.setTypeface(Typeface.MONOSPACE);
        foldPaint.setTextAlign(Paint.Align.LEFT);

        addTextChangedListener(highlightWatcher);
    }

    public void setOnFoldTapListener(OnFoldTapListener l) {
        this.foldTapListener = l;
    }

    public void setOnFoldStateListener(OnFoldStateListener l) {
        this.foldStateListener = l;
    }

    private Runnable selectionListener;

    /** 光标/选区变化监听（用于隐藏代码补全弹窗） */
    public void setOnSelectionChangedListener(Runnable r) {
        this.selectionListener = r;
    }

    @Override
    protected void onSelectionChanged(int selStart, int selEnd) {
        super.onSelectionChanged(selStart, selEnd);
        if (selectionListener != null && !isFolded()) {
            selectionListener.run();
        }
    }

    /** 开启/关闭自动换行 */
    public void setWrapEnabled(boolean w) {
        wrapped = w;
        setHorizontallyScrolling(!w);
        requestLayout();
        invalidate();
    }

    /** 当前是否处于（至少有一个块被）折叠状态 */
    public boolean isFolded() {
        return folded;
    }

    /** 真实代码文本：折叠中返回保存的完整原文，否则返回编辑框内容 */
    public String getCodeText() {
        if (folded && modelText != null) {
            return modelText;
        }
        CharSequence cs = getText();
        return cs == null ? "" : cs.toString();
    }

    /** 已折叠块的数量 */
    public int getFoldedCount() {
        return folded ? foldedStarts.size() : 0;
    }

    // ------------------------- 折叠切换 -------------------------

    /**
     * 在原文第 origLine 行（0 起始）切换折叠/展开。
     *
     * @return true 表示切换成功（该行有可折叠块，或原本就处于折叠状态）
     */
    public boolean toggleFoldAt(int origLine) {
        if (origLine < 0) {
            return false;
        }
        if (!folded) {
            String code = getText() == null ? "" : getText().toString();
            if (code.length() > MAX_ANALYZE_LEN) {
                return false;
            }
            List<Folding.Block> bs = Folding.blocks(code);
            Folding.Block b = Folding.blockAt(bs, origLine);
            if (b == null) {
                return false;
            }
            modelText = code;
            blocks = bs;
            rebuildMap();
            foldedStarts.clear();
            foldedStarts.add(b.startLine);
            applyFoldRender();
            notifyFoldState();
            return true;
        } else {
            if (modelText == null) {
                return false;
            }
            if (blocks.isEmpty()) {
                blocks = Folding.blocks(modelText);
                rebuildMap();
            }
            if (foldedStarts.contains(origLine)) {
                foldedStarts.remove(origLine);
            } else {
                Folding.Block b = Folding.blockAt(blocks, origLine);
                if (b == null) {
                    return false;
                }
                if (render != null && (origLine >= render.origToDisplay.length || render.origToDisplay[origLine] < 0)) {
                    return false; // 该行目前被其他折叠块隐藏，无法操作
                }
                foldedStarts.add(origLine);
            }
            if (foldedStarts.isEmpty()) {
                exitFoldMode();
            } else {
                applyFoldRender();
            }
            notifyFoldState();
            return true;
        }
    }

    /** 展开全部折叠块，还原完整原文 */
    public void unfoldAll() {
        if (folded) {
            foldedStarts.clear();
            exitFoldMode();
            notifyFoldState();
        }
    }

    private void notifyFoldState() {
        if (foldStateListener != null) {
            foldStateListener.onFoldStateChanged(folded);
        }
    }

    private void applyFoldRender() {
        render = Folding.render(modelText, foldedStarts);
        folded = render.folded;
        if (!folded) {
            exitFoldMode();
            return;
        }
        internalChange = true;
        setText(render.text);
        internalChange = false;
        clearLintSpans();
        Editable e = getText();
        if (e != null) {
            JavaHighlighter.highlight(e);
        }
        int firstStart = foldedStarts.first();
        int dl = (render.origToDisplay != null && firstStart < render.origToDisplay.length)
                ? render.origToDisplay[firstStart] : 0;
        if (dl < 0) {
            dl = 0;
        }
        int off = Folding.displayLineOffset(render.text, dl);
        setSelection(Math.min(off, getText() == null ? 0 : getText().length()));
        invalidate();
    }

    private void exitFoldMode() {
        String restore = modelText == null ? "" : modelText;
        foldedStarts.clear();
        render = null;
        folded = false;
        internalChange = true;
        setText(restore);
        internalChange = false;
        clearLintSpans();
        Editable e = getText();
        if (e != null) {
            JavaHighlighter.highlight(e);
        }
        recomputeBlocks(restore);
        setSelection(Math.min(getSelectionStart(), getText() == null ? 0 : getText().length()));
        invalidate();
    }

    /** 折叠状态下用户尝试输入时调用：丢弃修改，重新显示折叠渲染文本 */
    private void restoreFoldView() {
        if (render == null) {
            return;
        }
        internalChange = true;
        setText(render.text);
        internalChange = false;
        Editable e = getText();
        if (e != null) {
            JavaHighlighter.highlight(e);
        }
        invalidate();
    }

    private void recomputeBlocks(String code) {
        if (code == null || code.length() > MAX_ANALYZE_LEN) {
            blocks = new ArrayList<Folding.Block>();
            blockByStart.clear();
            return;
        }
        blocks = Folding.blocks(code);
        rebuildMap();
    }

    private void rebuildMap() {
        blockByStart.clear();
        for (Folding.Block b : blocks) {
            if (!b.foldable()) {
                continue;
            }
            Folding.Block cur = blockByStart.get(b.startLine);
            if (cur == null || b.endLine > cur.endLine) {
                blockByStart.put(b.startLine, b);
            }
        }
    }

    // ------------------------- 语法提示：错误行底色 -------------------------

    /** 给指定的原文件行（0 起始）加红色底色；折叠状态下忽略 */
    public void setLintLines(int[] origLines) {
        clearLintSpans();
        if (folded || origLines == null || origLines.length == 0) {
            return;
        }
        Editable e = getText();
        if (e == null) {
            return;
        }
        String text = e.toString();
        for (int line : origLines) {
            int start = Folding.lineOffset(text, line);
            if (start < 0 || start >= text.length()) {
                continue;
            }
            int end = text.indexOf('\n', start);
            if (end < 0) {
                end = text.length();
            }
            if (end <= start) {
                continue;
            }
            if (end - start > 500) {
                end = start + 500;
            }
            LintSpan span = new LintSpan();
            e.setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            lintSpans.add(span);
        }
    }

    public void clearLintSpans() {
        Editable e = getText();
        if (e != null) {
            for (LintSpan s : lintSpans) {
                e.removeSpan(s);
            }
        }
        lintSpans.clear();
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(highlightTask);
        super.onDetachedFromWindow();
    }

    // ------------------------- 触摸：点行号栏折叠 -------------------------

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = event.getX();
            downY = event.getY();
        } else if (action == MotionEvent.ACTION_UP && foldTapListener != null) {
            float xInView = event.getX() + getScrollX();
            if (xInView < getPaddingLeft() && Math.abs(event.getX() - downX) < dp(14) && Math.abs(event.getY() - downY) < dp(14)) {
                int origLine = lineAtY(event.getY());
                if (origLine >= 0) {
                    foldTapListener.onFoldTap(origLine);
                    return true;
                }
            }
        }
        return super.onTouchEvent(event);
    }

    /** 触摸点 y 坐标 → 当前显示的逻辑行（折叠时映射回原文行号） */
    private int lineAtY(float y) {
        Layout layout = getLayout();
        if (layout == null) {
            return -1;
        }
        int yy = (int) (y - getExtendedPaddingTop() + getScrollY());
        int visual = layout.getLineForVertical(Math.max(0, yy));
        if (visual < 0 || visual >= layout.getLineCount()) {
            return -1;
        }
        int dispLogical;
        if (wrapped) {
            dispLogical = -1;
            for (int l = 0; l <= visual && l < layout.getLineCount(); l++) {
                int st = layout.getLineStart(l);
                if (st == 0 || getText().charAt(st - 1) == '\n') {
                    dispLogical++;
                }
            }
            if (dispLogical < 0) {
                dispLogical = 0;
            }
        } else {
            dispLogical = visual;
        }
        if (folded && render != null) {
            if (dispLogical >= render.displayToOrig.length) {
                return -1;
            }
            return render.displayToOrig[dispLogical];
        }
        return dispLogical;
    }

    // ------------------------- 绘制行号与折叠标记 -------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        Layout layout = getLayout();
        if (layout != null) {
            int scrollY = getScrollY();
            int first = layout.getLineForVertical(scrollY);
            int last = layout.getLineForVertical(scrollY + getHeight());
            int top = getExtendedPaddingTop();
            int x = getScrollX() + getPaddingLeft() - dp(8);
            int markerX = getScrollX() + dp(6);
            int lineNo = 0;
            if (wrapped && first > 0) {
                lineNo = countNewlinesBefore(layout, first);
            }
            for (int l = first; l <= last && l < layout.getLineCount(); l++) {
                boolean show;
                if (wrapped) {
                    int start = layout.getLineStart(l);
                    show = start == 0 || getText().charAt(start - 1) == '\n';
                } else {
                    show = true;
                }
                if (show) {
                    lineNo++;
                    int baseline = top + layout.getLineBaseline(l) - scrollY;
                    canvas.drawText(String.valueOf(lineNo), x, baseline, numPaint);

                    // 折叠标记
                    int dispIdx = lineNo - 1;
                    int origLine = -1;
                    if (folded && render != null) {
                        if (dispIdx < render.displayToOrig.length) {
                            origLine = render.displayToOrig[dispIdx];
                        }
                    } else {
                        origLine = dispIdx;
                    }
                    if (origLine >= 0) {
                        boolean isFoldedHere = folded && foldedStarts.contains(origLine)
                                && render != null && origLine < render.origToDisplay.length
                                && render.origToDisplay[origLine] == dispIdx;
                        if (isFoldedHere) {
                            canvas.drawText("▸", markerX, baseline, foldPaint);
                        } else if (blockByStart.containsKey(origLine)) {
                            canvas.drawText("▾", markerX, baseline, foldPaint);
                        }
                    }
                }
            }
        }
        super.onDraw(canvas);
    }

    /** 统计从文本开头到第 visualLine 条视觉行之前出现了多少个逻辑行号 */
    private int countNewlinesBefore(Layout layout, int visualLine) {
        int offset = layout.getLineStart(visualLine);
        CharSequence text = getText();
        int count = 0;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    private int dp(int v) {
        return (int) (getResources().getDisplayMetrics().density * v + 0.5f);
    }
}
