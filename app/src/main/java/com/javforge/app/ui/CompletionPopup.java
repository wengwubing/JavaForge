package com.javforge.app.ui;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Paint;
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
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.PopupWindow;
import android.widget.TextView;

import com.javforge.app.core.JavaCompletion;

import java.util.ArrayList;
import java.util.List;

/** 1.8.0 仿 LSP 客户端（VS Code SuggestWidget）的补全弹窗：非焦点、原地刷新、高亮首项、回车/Tab 采纳。 */
public final class CompletionPopup {
    public interface Listener { void onPick(JavaCompletion.Candidate c); }
    private static final int COL_METHOD = 0xFFDCDCAA, COL_FIELD = 0xFF9CDCFE, COL_CLASS = 0xFF4EC9B0,
            COL_KEYWORD = 0xFFC586C0, COL_PARAM = 0xFF9CDCFE, COL_DETAIL = 0xFF808080,
            COL_IMPORT = 0xFF4EC9B0, COL_BADGE = 0xFF6A9955, COL_SELECTED = 0xFF094771,
            COL_POPUP_BG = 0xFF252526, MAX_ROWS = 80;
    private final Activity act;
    private PopupWindow popup;
    private ListView list;
    private RowAdapter adapter;
    private List<JavaCompletion.Candidate> candidates = new ArrayList<JavaCompletion.Candidate>();
    private final List<CharSequence> rows = new ArrayList<CharSequence>();
    private int selectedIndex = 0;
    private Listener listener;
    private final Paint measurePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public CompletionPopup(Activity act) { this.act = act; measurePaint.setTextSize(sp(13f)); }
    public boolean isShowing() { return popup != null && popup.isShowing(); }
    public int getSelectedIndex() { return selectedIndex; }
    public void hide() { if (isShowing()) { try { popup.dismiss(); } catch (Throwable ignored) {} } }

    public boolean containsRawPoint(float rawX, float rawY) {
        if (!isShowing() || list == null) return false;
        int[] loc = new int[2]; list.getLocationOnScreen(loc);
        return rawX >= loc[0] && rawX <= loc[0] + list.getWidth() && rawY >= loc[1] && rawY <= loc[1] + list.getHeight();
    }

    public void show(final CodeEditText editor, List<JavaCompletion.Candidate> cands, int anchorOffset, final Listener l) {
        if (editor == null || cands == null || cands.isEmpty()) { hide(); return; }
        this.listener = l;
        candidates = cands;
        int total = Math.min(candidates.size(), MAX_ROWS);
        rows.clear();
        for (int i = 0; i < total; i++) rows.add(styled(candidates.get(i)));
        selectedIndex = 0;
        if (list == null) {
            list = new ListView(act);
            list.setBackgroundColor(Color.TRANSPARENT);
            list.setDivider(new ColorDrawable(0xFF333333)); list.setDividerHeight(1);
            list.setCacheColorHint(Color.TRANSPARENT);
            list.setVerticalScrollBarEnabled(true); list.setScrollbarFadingEnabled(false);
            list.setSelector(new ColorDrawable(Color.TRANSPARENT)); list.setDrawSelectorOnTop(false);
            list.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            adapter = new RowAdapter(); list.setAdapter(adapter);
            list.setOnItemClickListener((parent, view, position, id) -> {
                if (position >= 0 && position < candidates.size()) { selectedIndex = position; acceptSelected(); }
            });
        } else adapter.notifyDataSetChanged();
        list.setSelection(0);
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int maxW = Math.min(dm.widthPixels - dp(16), dp(360));
        int minW = Math.min(dp(200), dm.widthPixels - dp(8));
        int w = Math.max(minW, Math.min(maxW, contentWidth(total) + dp(28)));
        int h = Math.max(dp(60), Math.min(dp(280), dp(35) * total + dp(8)));
        if (popup == null) {
            popup = new PopupWindow(list, w, h, false);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COL_POPUP_BG); bg.setCornerRadius(dp(6)); bg.setStroke(Math.max(1, dp(1)), 0xFF454545);
            popup.setBackgroundDrawable(bg);
            popup.setOutsideTouchable(false); popup.setTouchable(true); popup.setFocusable(false);
            popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NOT_NEEDED);
            popup.setElevation(dp(12)); popup.setClippingEnabled(true);
        }
        place(editor, anchorOffset, w, h);
    }

    public void moveSelection(int delta) {
        if (!isShowing() || rows.isEmpty()) return;
        selectedIndex = Math.max(0, Math.min(rows.size() - 1, selectedIndex + delta));
        if (adapter != null) adapter.notifyDataSetChanged();
        list.setSelection(selectedIndex);
    }

    public void acceptSelected() {
        if (!isShowing() || candidates.isEmpty()) return;
        JavaCompletion.Candidate c = candidates.get(Math.max(0, Math.min(selectedIndex, candidates.size() - 1)));
        Listener l = listener; hide(); if (l != null) l.onPick(c);
    }

    public void reposition(CodeEditText editor, int anchorOffset) {
        if (!isShowing() || editor == null) return;
        DisplayMetrics dm = act.getResources().getDisplayMetrics();
        int maxW = Math.min(dm.widthPixels - dp(16), dp(360));
        int minW = Math.min(dp(200), dm.widthPixels - dp(8));
        int w = Math.max(minW, Math.min(maxW, contentWidth(rows.size()) + dp(28)));
        int h = Math.max(dp(60), Math.min(dp(280), dp(35) * rows.size() + dp(8)));
        place(editor, anchorOffset, w, h);
    }

    private int contentWidth(int total) {
        int max = 0;
        for (int i = 0; i < total; i++) {
            CharSequence cs = rows.get(i);
            int w = (int) Math.ceil(measurePaint.measureText(cs == null ? "" : cs.toString()));
            if (w > max) max = w;
        }
        return max;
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
        int winToScreenX = locScreen[0] - locWin[0], winToScreenY = locScreen[1] - locWin[1];
        Rect vis = new Rect(); act.getWindow().getDecorView().getWindowVisibleDisplayFrame(vis);
        if (vis.width() <= 0 || vis.height() <= 0) { DisplayMetrics dm = act.getResources().getDisplayMetrics(); vis.set(0, 0, dm.widthPixels, dm.heightPixels); }
        int visLeft = vis.left - winToScreenX, visTop = vis.top - winToScreenY;
        int visRight = vis.right - winToScreenX, visBottom = vis.bottom - winToScreenY;
        int cursorX = locWin[0] + xInEditor, cursorTopY = locWin[1] + yTopInEditor, cursorBottomY = locWin[1] + yBottomInEditor;
        int gap = dp(2);
        int below = visBottom - cursorBottomY - gap - dp(6), above = cursorTopY - visTop - gap - dp(6);
        boolean placeAbove = below < dp(96) && above > below;
        int actualH = Math.min(dp(280), Math.max(dp(48), Math.min(desiredH, placeAbove ? above : below)));
        int y;
        if (placeAbove) { y = Math.max(visTop + dp(4), cursorTopY - gap - actualH); }
        else {
            y = cursorBottomY + gap;
            if (y + actualH > visBottom - dp(4)) {
                int upY = cursorTopY - gap - actualH;
                if (upY >= visTop + dp(4)) y = upY; else y = Math.max(visTop + dp(4), visBottom - dp(4) - actualH);
            }
        }
        int minX = visLeft + dp(4), maxX = visRight - w - dp(4);
        int x = Math.min(Math.max(cursorX, minX), Math.max(minX, maxX));
        try {
            popup.setWidth(w); popup.setHeight(actualH);
            if (popup.isShowing()) popup.update(x, y, w, actualH);
            else popup.showAtLocation(act.getWindow().getDecorView(), Gravity.TOP | Gravity.LEFT, x, y);
        } catch (Throwable ignored) {}
    }

    private final class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public View getView(int position, View convertView, ViewGroup parent) {
            TextView tv;
            if (convertView instanceof TextView) tv = (TextView) convertView;
            else {
                tv = new TextView(act);
                tv.setSingleLine(true); tv.setEllipsize(TextUtils.TruncateAt.END);
                tv.setIncludeFontPadding(false); tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
                tv.setGravity(Gravity.CENTER_VERTICAL); tv.setPadding(dp(9), dp(6), dp(9), dp(6));
                tv.setMinHeight(dp(35)); tv.setLayoutParams(new ListView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(35)));
            }
            tv.setText(rows.get(position));
            tv.setBackgroundColor(position == selectedIndex ? COL_SELECTED : Color.TRANSPARENT);
            return tv;
        }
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
    private float sp(float v) { return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, act.getResources().getDisplayMetrics()); }
}
