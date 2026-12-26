package com.javforge.app.ui;

import android.view.KeyEvent;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;

/** 1.8.1 拆分：补全弹窗打开时的按键/输入法接管（方向键、回车、Tab、返回）。 */
final class CompletionKeyRouter {
    interface Listener {
        boolean onCompletionKey(int keyCode, KeyEvent event);
        boolean onCompletionText(CharSequence text);
    }
    private Listener listener;
    void setListener(Listener l) { this.listener = l; }
    boolean onKeyDown(int keyCode, KeyEvent event) { return listener != null && listener.onCompletionKey(keyCode, event); }
    boolean onKeyPreIme(int keyCode, KeyEvent event) { return listener != null && listener.onCompletionKey(keyCode, event); }
    InputConnection wrap(final InputConnection ic) {
        if (ic == null) return null;
        return new InputConnectionWrapper(ic, true) {
            @Override public boolean commitText(CharSequence text, int newCursorPosition) {
                if (listener != null && text != null) {
                    String t = text.toString();
                    if ("\n".equals(t) || "\t".equals(t)) { if (listener.onCompletionText(t)) return true; }
                }
                return super.commitText(text, newCursorPosition);
            }
        };
    }
}
