package com.javforge.app.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * 代码块折叠的纯 Java 模型：
 *   - blocks(code)：用花括号配对找出所有跨行的可折叠块（class / 方法 / for / while / if / try …）
 *   - render(code, foldedStarts)：把已折叠块内部的行合并成一行占位提示，并给出“显示行 ↔ 原行”映射
 */
public final class Folding {

    public static final class Block {
        public final int startLine; // 0 起始，含 '{' 的行
        public final int endLine;   // 0 起始，含对应 '}' 的行（>= startLine）

        public Block(int startLine, int endLine) {
            this.startLine = startLine;
            this.endLine = endLine;
        }

        public boolean foldable() {
            return endLine > startLine;
        }
    }

    public static final class Render {
        public final String text;
        public final int[] displayToOrig; // 显示第 i 行 → 原文件行号
        public final int[] origToDisplay; // 原文件第 i 行 → 显示行号（被隐藏的为 -1）
        public final boolean folded;

        Render(String text, int[] displayToOrig, int[] origToDisplay, boolean folded) {
            this.text = text;
            this.displayToOrig = displayToOrig;
            this.origToDisplay = origToDisplay;
            this.folded = folded;
        }
    }

    private Folding() {
    }

    // ------------------------- 行切分 -------------------------

    /** 按 '\n' 切行，保留行尾的空行（"a\n" → ["a", ""]），保证用 "\n" 重新拼接可完全还原 */
    public static List<String> splitLines(String code) {
        List<String> lines = new ArrayList<String>();
        if (code == null) {
            lines.add("");
            return lines;
        }
        int start = 0;
        for (int i = 0; i < code.length(); i++) {
            if (code.charAt(i) == '\n') {
                lines.add(code.substring(start, i));
                start = i + 1;
            }
        }
        lines.add(code.substring(start));
        return lines;
    }

    // ------------------------- 块扫描 -------------------------

    /** 扫描代码中的所有可折叠块，按 startLine 升序；同一 startLine 外层块排在前面 */
    public static List<Block> blocks(String code) {
        List<Block> out = new ArrayList<Block>();
        if (code == null || code.isEmpty()) {
            return out;
        }
        String clean = JavaLint.stripNoise(code, null);
        int[] openStack = new int[256];
        int[] lineStack = new int[256];
        int sp = 0;
        int line = 0;
        List<Block> all = new ArrayList<Block>();
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c == '\n') {
                line++;
            } else if (c == '{') {
                if (sp == openStack.length) {
                    openStack = java.util.Arrays.copyOf(openStack, sp * 2);
                    lineStack = java.util.Arrays.copyOf(lineStack, sp * 2);
                }
                openStack[sp] = i;
                lineStack[sp] = line;
                sp++;
            } else if (c == '}') {
                if (sp > 0) {
                    sp--;
                    int startLine = lineStack[sp];
                    int endLine = line;
                    if (endLine > startLine) {
                        all.add(new Block(startLine, endLine));
                    }
                }
            }
        }
        Collections.sort(all, new Comparator<Block>() {
            @Override
            public int compare(Block a, Block b) {
                if (a.startLine != b.startLine) {
                    return a.startLine - b.startLine;
                }
                return b.endLine - a.endLine;
            }
        });
        out.addAll(all);
        return out;
    }

    /** 找出以 origLine 为起始行的最内层可折叠块（同一行最内层=endLine 最小），没有返回 null */
    public static Block blockAt(List<Block> blocks, int origLine) {
        Block best = null;
        for (Block b : blocks) {
            if (b.startLine == origLine && b.foldable()) {
                if (best == null || b.endLine < best.endLine) {
                    best = b;
                }
            }
        }
        return best;
    }

    /** 找出包含 origLine 的最内层可折叠块（startLine <= origLine <= endLine），没有返回 null */
    public static Block enclosing(List<Block> blocks, int origLine) {
        Block best = null;
        for (Block b : blocks) {
            if (b.foldable() && b.startLine <= origLine && origLine <= b.endLine) {
                if (best == null || (b.endLine - b.startLine) < (best.endLine - best.startLine)) {
                    best = b;
                }
            }
        }
        return best;
    }

    // ------------------------- 渲染 -------------------------

    /**
     * 按折叠状态生成显示文本。
     *
     * @param foldedStarts 需要折叠的块起始行号（0 起始）集合；只认 blocks(code) 里存在的块
     */
    public static Render render(String code, Set<Integer> foldedStarts) {
        List<String> lines = splitLines(code);
        int n = lines.size();
        boolean any = foldedStarts != null && !foldedStarts.isEmpty();
        if (!any) {
            return unfolded(code, n);
        }
        List<Block> blocks = blocks(code);
        Map<Integer, Block> byStart = new HashMap<Integer, Block>();
        for (Block b : blocks) {
            if (b.foldable() && foldedStarts.contains(b.startLine)) {
                // 同一 startLine 取最外层（endLine 最大）
                Block cur = byStart.get(b.startLine);
                if (cur == null || b.endLine > cur.endLine) {
                    byStart.put(b.startLine, b);
                }
            }
        }
        if (byStart.isEmpty()) {
            return unfolded(code, n);
        }
        List<String> display = new ArrayList<String>();
        List<Integer> d2o = new ArrayList<Integer>();
        int[] o2d = new int[n];
        java.util.Arrays.fill(o2d, -1);
        int i = 0;
        while (i < n) {
            Block b = byStart.get(i);
            if (b != null) {
                int hidden = b.endLine - b.startLine;
                String marker = lines.get(i) + "  …  // 已折叠 " + hidden + " 行";
                o2d[i] = display.size();
                display.add(marker);
                d2o.add(i);
                i = b.endLine + 1;
            } else {
                o2d[i] = display.size();
                display.add(lines.get(i));
                d2o.add(i);
                i++;
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < display.size(); k++) {
            if (k > 0) {
                sb.append('\n');
            }
            sb.append(display.get(k));
        }
        int[] arr = new int[d2o.size()];
        for (int k = 0; k < arr.length; k++) {
            arr[k] = d2o.get(k);
        }
        return new Render(sb.toString(), arr, o2d, true);
    }

    private static Render unfolded(String code, int lineCount) {
        int[] d2o = new int[lineCount];
        int[] o2d = new int[lineCount];
        for (int i = 0; i < lineCount; i++) {
            d2o[i] = i;
            o2d[i] = i;
        }
        return new Render(code, d2o, o2d, false);
    }

    /** 显示文本中第 displayLine 行（0 起始）的首字符偏移 */
    public static int displayLineOffset(String text, int displayLine) {
        if (displayLine <= 0) {
            return 0;
        }
        int line = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
                if (line == displayLine) {
                    return i + 1;
                }
            }
        }
        return text.length();
    }

    /** 原文本中第 origLine 行（0 起始）的首字符偏移 */
    public static int lineOffset(String text, int origLine) {
        return displayLineOffset(text, origLine);
    }
}
