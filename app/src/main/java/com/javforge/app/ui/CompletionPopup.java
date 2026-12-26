package com.javforge.app.ui;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.javforge.app.core.JavaCompletion;

import java.util.ArrayList;
import java.util.List;

/** LSP 风格补全弹窗：锚定光标 + VS Code Dark+ 染色。 */
public final class CompletionPopup {
    public interface Listener { void onPick(JavaCompletion.Candidate c); }

    private static final int COL_METHOD = 0xFFDCDCAA;
    private static final int COL_FIELD = 0xFF9CDCFE;
    private static final int COL_CLASS = 0xFF4EC9B0;
    private static final int COL_KEYWORD = 0xFFC586C0;
    private static final int COL_PARAM = 0xFF9CDCFE;
    private static final int COL_DETAIL = 0xFF808080;
    private static final int COL_IMPORT = 0xFF4EC9B0;
    private static final int COL_BADGE = 0xFF6A9955;

    private final Activity act;
    private PopupWindow popup;
    private ListView list;
    private List<JavaCompletion.Candidate> candidates = new ArrayList<JavaCompletion.Candidate>();

    public CompletionPopup(Activity act) { this.act = act; }
    public boolean isShowing() { return popup != null && popup.isShowing(); }
    public void hide() { if (isShowing()) { try { popup.dismiss(); } catch (Throwable ignored) {} } }

    public void show(final CodeEditText editor, List<JavaCompletion.Candidate> cands, int anchorOffset, final Listener listener) {
        if (editor == null || cands == null || cands.isEmpty()) { hide(); return; }
        candidates = cands;
        final int total = Math.min(candidates.size(), 80);
        List<CharSequence> rows = new ArrayList<CharSequence>(total);
        for (int i = 0; i < total; i++) rows.add(styled(candidates.get(i)));
        if (list == null) {
            list = new ListView(act);
            list.setBackgroundColor(Color.TRANSPARENT);
            list.setDivider(new ColorDrawable(0xFF333333));
            list.setDividerHeight(1);
            list.setCacheColorHint(Color.TRANSPARENT);
            list.setVerticalScrollBarEnabled(true);
            list.setScrollbarFadingEnabled(false);
            list.setSelector(new ColorDrawable(0xFF094771));
            list.setDrawSelectorOnTop(false);
        }
        list.setAdapter(new ArrayAdapter<CharSequence>(act, android.R.layout.simple_list_item_1, rows) {
            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView tv = (TextView) super.getView(position, convertView, parent);
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                tv.setSingleLine(true);
                tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setPadding(dp(9), dp(7), dp(9), dp(7));
                tv.setTextColor(0xFFD4D4D4);
                return tv;
            }
        });
        list.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < candidates.size()) { hide(); listener.onPick(candidates.get(position)); }
        });
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int w = Math.min(dm.widthPixels - dp(16), dp(380));
        if (w < dp(200)) w = Math.max(dp(160), dm.widthPixels - dp(8));
        int h = Math.min(dp(300), dp(34) * total + dp(8));
        if (h < dp(64)) h = dp(64);
        if (popup == null) {
            popup = new PopupWindow(list, w, h, false);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1E1E1E); bg.setCornerRadius(dp(6)); bg.setStroke(Math.max(1, dp(1)), 0xFF454545);
            popup.setBackgroundDrawable(bg);
            popup.setOutsideTouchable(true);
            popup.setTouchable(true);
            popup.setFocusable(false);
            popup.setElevation(dp(10));
            popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
        }
        place(editor, anchorOffset, w, h);
    }

    public void reposition(CodeEditText editor, int anchorOffset) {
        if (!isShowing() || editor == null) return;
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int w = Math.min(dm.widthPixels - dp(16), dp(380));
        if (w < dp(200)) w = Math.max(dp(160), dm.widthPixels - dp(8));
        int total = Math.min(candidates.size(), 80);
        int h = Math.min(dp(300), dp(34) * total + dp(8));
        if (h < dp(64)) h = dp(64);
        place(editor, anchorOffset, w, h);
    }

    private void place(CodeEditText editor, int cur, int w, int desiredH) {
        if (popup == null) return;
        if (cur < 0 || cur > editor.length()) cur = Math.max(0, Math.min(cur, editor.length()));
        int xInEditor = editor.getPaddingLeft();
        int yTopInEditor = editor.getPaddingTop();
        int yBottomInEditor = editor.getPaddingTop() + editor.getLineHeight();
        if (editor.getLayout() != null) {
            android.text.Layout lay = editor.getLayout();
            int line = lay.getLineForOffset(cur);
            yTopInEditor = editor.getPaddingTop() + lay.getLineTop(line) - editor.getScrollY();
            yBottomInEditor = editor.getPaddingTop() + lay.getLineBottom(line) - editor.getScrollY();
            float horizontal = lay.getPrimaryHorizontal(cur);
            if (horizontal <= 0 && cur > lay.getLineStart(line)) horizontal = lay.getSecondaryHorizontal(cur);
            xInEditor = editor.getPaddingLeft() + Math.round(horizontal) - editor.getScrollX();
        }
        int[] locWin = new int[2]; editor.getLocationInWindow(locWin);
        int[] locScreen = new int[2]; editor.getLocationOnScreen(locScreen);
        int winToScreenX = locScreen[0] - locWin[0];
        int winToScreenY = locScreen[1] - locWin[1];
        Rect vis = new Rect();
        act.getWindow().getDecorView().getWindowVisibleDisplayFrame(vis);
        if (vis.width() <= 0 || vis.height() <= 0) { DisplayMetrics dm = act.getResources().getDisplayMetrics(); vis.set(0, 0, dm.widthPixels, dm.heightPixels); }
        int visLeft = vis.left - winToScreenX;
        int visTop = vis.top - winToScreenY;
        int visRight = vis.right - winToScreenX;
        int visBottom = vis.bottom - winToScreenY;
        int cursorX = locWin[0] + xInEditor;
        int cursorTopY = locWin[1] + yTopInEditor;
        int cursorBottomY = locWin[1] + yBottomInEditor;
        int gap = dp(2);
        int below = visBottom - cursorBottomY - gap - dp(6);
        int above = cursorTopY - visTop - gap - dp(6);
        boolean placeAbove = below < dp(96) && above > below;
        int avail = placeAbove ? above : below;
        int actualH = Math.max(dp(48), Math.min(desiredH, avail));
        actualH = Math.min(actualH, dp(300));
        int y;
        if (placeAbove) {
            y = cursorTopY - gap - actualH;
            if (y < visTop + dp(4)) y = visTop + dp(4);
        } else {
            y = cursorBottomY + gap;
            if (y + actualH > visBottom - dp(4)) {
                int upY = cursorTopY - gap - actualH;
                if (upY >= visTop + dp(4)) y = upY; else y = Math.max(visTop + dp(4), visBottom - dp(4) - actualH);
            }
        }
        int x = cursorX;
        int minX = visLeft + dp(4);
        int maxX = visRight - w - dp(4);
        if (x > maxX) x = maxX;
        if (x < minX) x = minX;
        try {
            popup.setWidth(w); popup.setHeight(actualH);
            if (popup.isShowing()) popup.update(x, y, w, actualH);
            else popup.showAtLocation(act.getWindow().getDecorView(), Gravity.TOP | Gravity.LEFT, x, y);
        } catch (Throwable ignored) {}
    }

    public CharSequence styled(JavaCompletion.Candidate c) {
        int col; String badge;
        switch (c.kind) {
            case JavaCompletion.KIND_METHOD: col = COL_METHOD; badge = "M"; break;
            case JavaCompletion.KIND_FIELD: col = COL_FIELD; badge = "F"; break;
            case JavaCompletion.KIND_CLASS: col = COL_CLASS; badge = "C"; break;
            case JavaCompletion.KIND_VAR: col = COL_FIELD; badge = "V"; break;
            case JavaCompletion.KIND_KEYWORD: col = COL_KEYWORD; badge = "K"; break;
            default: col = COL_FIELD; badge = "·";
        }
        SpannableStringBuilder sb = new SpannableStringBuilder();
        int start = sb.length(); sb.append(badge);
        sb.setSpan(new ForegroundColorSpan(COL_BADGE), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new StyleSpan(Typeface.BOLD), start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("  ");
        String label = c.label == null ? (c.insert == null ? "" : c.insert) : c.label;
        int sep = label.indexOf("  :  ");
        String left = sep >= 0 ? label.substring(0, sep) : label;
        String right = sep >= 0 ? label.substring(sep + 5) : (c.detail == null ? "" : c.detail);
        if (c.kind == JavaCompletion.KIND_METHOD) {
            int lp = left.indexOf('(');
            if (lp >= 0) { appendColored(sb, left.substring(0, lp), COL_METHOD, true); appendColored(sb, left.substring(lp), COL_PARAM, false); }
            else appendColored(sb, left, COL_METHOD, true);
        } else if (c.kind == JavaCompletion.KIND_CLASS) appendColored(sb, left, COL_CLASS, false);
        else if (c.kind == JavaCompletion.KIND_KEYWORD) appendColored(sb, left, COL_KEYWORD, false);
        else appendColored(sb, left, col, false);
        if (right != null && !right.isEmpty()) { sb.append("  "); appendColored(sb, right, COL_DETAIL, false); }
        if (c.importFqn != null && !c.importFqn.isEmpty()) { sb.append("  "); appendColored(sb, "⟵ 自动 import", COL_IMPORT, false); }
        return sb;
    }

    private static void appendColored(SpannableStringBuilder sb, String text, int color, boolean bold) {
        if (text == null || text.isEmpty()) return;
        int s = sb.length(); sb.append(text);
        sb.setSpan(new ForegroundColorSpan(color), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (bold) sb.setSpan(new StyleSpan(Typeface.BOLD), s, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    private int dp(int v) { return Math.round(act.getResources().getDisplayMetrics().density * v); }
}
