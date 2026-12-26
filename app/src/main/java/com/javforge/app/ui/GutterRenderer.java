package com.javforge.app.ui;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Layout;

import com.javforge.app.core.Folding;

import java.util.Map;
import java.util.TreeSet;

/** 1.8.1 拆分：绘制编辑器行号、折叠标记（▾/▸）。 */
final class GutterRenderer {
    private final Paint numPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint foldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float density;

    GutterRenderer(float scaledDensity, float density) {
        this.density = density;
        numPaint.setTextSize(scaledDensity * 11f); numPaint.setColor(0xFF5C6370);
        numPaint.setTypeface(Typeface.MONOSPACE); numPaint.setTextAlign(Paint.Align.RIGHT);
        foldPaint.setTextSize(scaledDensity * 12f); foldPaint.setColor(0xFF4EC9B0);
        foldPaint.setTypeface(Typeface.MONOSPACE); foldPaint.setTextAlign(Paint.Align.LEFT);
    }

    void draw(Canvas canvas, Layout layout, CharSequence text, int scrollY, int viewHeight,
              int extPadTop, int padLeft, int scrollX, boolean wrapped, boolean folded,
              Folding.Render render, TreeSet<Integer> foldedStarts, Map<Integer, Folding.Block> blockByStart) {
        int first = layout.getLineForVertical(scrollY);
        int last = layout.getLineForVertical(scrollY + viewHeight);
        int x = scrollX + padLeft - dp(8), markerX = scrollX + dp(6);
        int lineNo = 0;
        if (wrapped && first > 0) lineNo = countNewlinesBefore(layout, first, text);
        for (int l = first; l <= last && l < layout.getLineCount(); l++) {
            boolean show = true;
            if (wrapped) {
                int start = layout.getLineStart(l);
                show = start == 0 || (text != null && start - 1 < text.length() && text.charAt(start - 1) == '\n');
            }
            if (!show) continue;
            lineNo++;
            int baseline = extPadTop + layout.getLineBaseline(l) - scrollY;
            canvas.drawText(String.valueOf(lineNo), x, baseline, numPaint);
            int dispIdx = lineNo - 1;
            int origLine;
            if (folded && render != null) origLine = dispIdx < render.displayToOrig.length ? render.displayToOrig[dispIdx] : -1;
            else origLine = dispIdx;
            if (origLine >= 0) {
                boolean isFoldedHere = folded && foldedStarts.contains(origLine)
                        && render != null && origLine < render.origToDisplay.length
                        && render.origToDisplay[origLine] == dispIdx;
                if (isFoldedHere) canvas.drawText("▸", markerX, baseline, foldPaint);
                else if (blockByStart.containsKey(origLine)) canvas.drawText("▾", markerX, baseline, foldPaint);
            }
        }
    }

    private static int countNewlinesBefore(Layout layout, int visualLine, CharSequence text) {
        if (text == null) return 0;
        int offset = layout.getLineStart(visualLine), count = 0;
        for (int i = 0; i < offset && i < text.length(); i++) { if (text.charAt(i) == '\n') count++; }
        return count;
    }
    private int dp(int v) { return (int) (density * v + 0.5f); }
}
