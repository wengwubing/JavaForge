package com.javforge.app.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.Layout;
import android.text.TextWatcher;
import android.util.AttributeSet;
import android.widget.EditText;

/** 带行号与语法高亮的代码编辑框 */
public class CodeEditText extends EditText {

    private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean wrapped = false;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable highlightTask = new Runnable() {
        @Override
        public void run() {
            Editable e = getText();
            if (e != null) {
                JavaHighlighter.highlight(e);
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
        addTextChangedListener(highlightWatcher);
    }

    /** 开启/关闭自动换行 */
    public void setWrapEnabled(boolean w) {
        wrapped = w;
        setHorizontallyScrolling(!w);
        requestLayout();
        invalidate();
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(highlightTask);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        Layout layout = getLayout();
        if (layout != null) {
            int scrollY = getScrollY();
            int first = layout.getLineForVertical(scrollY);
            int last = layout.getLineForVertical(scrollY + getHeight());
            int top = getExtendedPaddingTop();
            int x = getScrollX() + getPaddingLeft() - dp(8);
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
