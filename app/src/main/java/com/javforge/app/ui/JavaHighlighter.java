package com.javforge.app.ui;

import android.text.Editable;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 简易 Java 语法高亮：注释 / 字符串 / 字符 / 注解 / 关键字 / 数字 */
public final class JavaHighlighter {

    private JavaHighlighter() {
    }

    public static class SyntaxSpan extends ForegroundColorSpan {
        public SyntaxSpan(int color) {
            super(color);
        }
    }

    private static final int C_COMMENT = 0xFF6A737D;
    private static final int C_STRING = 0xFF98C379;
    private static final int C_KEYWORD = 0xFFC678DD;
    private static final int C_NUMBER = 0xFFD19A66;
    private static final int C_ANNOTATION = 0xFFE5C07B;

    private static final Pattern PATTERN = Pattern.compile(
            "//[^\\n]*"
                    + "|/\\*[\\s\\S]*?\\*/"
                    + "|\"(?:\\\\.|[^\"\\\\\\n])*\""
                    + "|'(?:\\\\.|[^'\\\\\\n])*'"
                    + "|@[A-Za-z_$][\\w$]*"
                    + "|\\b(?:abstract|assert|boolean|break|byte|case|catch|char|class|const|continue|default|do|double|else|enum|extends|final|finally|float|for|goto|if|implements|import|instanceof|int|interface|long|native|new|package|private|protected|public|return|short|static|strictfp|super|switch|synchronized|this|throw|throws|transient|try|void|volatile|while|true|false|null)\\b"
                    + "|\\b(?:0[xX][0-9a-fA-F_]+|\\d[\\d_]*(?:\\.\\d[\\d_]*)?(?:[eE][+-]?\\d+)?)[fFdDlL]?\\b"
    );

    private static final int MAX_LENGTH = 200000;

    public static void highlight(Editable e) {
        int len = e.length();
        for (SyntaxSpan s : e.getSpans(0, len, SyntaxSpan.class)) {
            e.removeSpan(s);
        }
        if (len == 0 || len > MAX_LENGTH) {
            return;
        }
        String text = e.toString();
        Matcher m = PATTERN.matcher(text);
        while (m.find()) {
            String g = m.group();
            int color;
            char c0 = g.charAt(0);
            if (g.startsWith("//") || g.startsWith("/*")) {
                color = C_COMMENT;
            } else if (c0 == '"') {
                color = C_STRING;
            } else if (c0 == '\'') {
                color = C_STRING;
            } else if (c0 == '@') {
                color = C_ANNOTATION;
            } else if (c0 >= '0' && c0 <= '9') {
                color = C_NUMBER;
            } else {
                color = C_KEYWORD;
            }
            e.setSpan(new SyntaxSpan(color), m.start(), m.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }
}
