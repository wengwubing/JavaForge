package com.javforge.app.core;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Inflater;

/**
 * 纯 Java 实现的最小 Git 客户端：只支持克隆公开仓库（smart HTTP 协议 v0 / 无认证）。
 * 流程：GET info/refs → POST git-upload-pack(want/done) → 解析 PACK v2（含 ofs-delta / ref-delta）
 *       → 按 HEAD 指向的 commit 的 tree 把文件写入目标目录。
 */
public final class GitClient {

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset ASCII = Charset.forName("US-ASCII");
    private static final String UA = "git/2.39.0 (JavaForge)";
    private static final int MAX_OBJECT_SIZE = 128 * 1024 * 1024;

    public interface Progress {
        void onProgress(String message);
    }

    public static class GitException extends Exception {
        public GitException(String message) {
            super(message);
        }

        public GitException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class CloneResult {
        public int files;
        public int objects;
        public int skipped;
        public String ref = "";
        public String commit = "";
        public long packBytes;
    }

    private GitClient() {
    }

    // ======================= 对外入口 =======================

    public static CloneResult cloneRepository(String url, File destDir, Progress cb) throws GitException {
        if (url == null || url.trim().isEmpty()) {
            throw new GitException("仓库地址为空");
        }
        String base = normalizeUrl(url.trim());
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            throw new GitException("仅支持 http(s) 仓库地址，例如 https://github.com/user/repo.git");
        }
        if (base.startsWith("http://")) {
            base = "https://" + base.substring("http://".length());
        }
        if (destDir.exists() && destDir.isDirectory()) {
            String[] exist = destDir.list();
            if (exist != null && exist.length > 0) {
                throw new GitException("目标目录已存在且不为空：" + destDir.getName());
            }
        }

        // 1) 获取引用
        progress(cb, "获取仓库引用信息…");
        Refs refs = fetchRefs(base);
        if (refs.headSha == null || refs.headSha.isEmpty()) {
            throw new GitException("仓库没有 HEAD 引用（空仓库？）");
        }
        progress(cb, "默认分支：" + refs.headRef + " @ " + refs.headSha.substring(0, Math.min(8, refs.headSha.length())));

        // 2) 下载 pack
        progress(cb, "下载仓库对象（PACK）…");
        PackData pack = downloadPack(base, refs.headSha, refs.capabilities);

        // 3) 解析 pack
        progress(cb, "解析仓库对象…");
        Map<Long, PackObject> byOffset = new HashMap<Long, PackObject>();
        Map<String, PackObject> bySha = new HashMap<String, PackObject>();
        parsePack(pack, byOffset, bySha, cb);

        // 4) HEAD 可能是带注释的 tag，逐层解引用到 commit
        PackObject head = bySha.get(refs.headSha);
        if (head == null) {
            throw new GitException("仓库对象中缺少 HEAD 指向的对象 " + refs.headSha);
        }
        int guard = 0;
        while (head.type == 4 && guard++ < 8) {
            String next = firstLineValue(head.data, "object ");
            if (next == null) {
                break;
            }
            head = bySha.get(next);
            if (head == null) {
                throw new GitException("tag 指向的对象缺失：" + next);
            }
        }
        if (head.type != 1) {
            throw new GitException("HEAD 没有指向 commit（可能是空仓库）");
        }
        String treeSha = firstLineValue(head.data, "tree ");
        if (treeSha == null) {
            throw new GitException("commit 对象损坏：没有 tree 行");
        }

        // 5) 检出到工作目录
        progress(cb, "写入工作区文件…");
        CloneResult result = new CloneResult();
        result.objects = (int) pack.count;
        result.ref = refs.headRef;
        result.commit = refs.headSha;
        result.packBytes = pack.packBytes;
        String rootCanonical;
        try {
            rootCanonical = destDir.getCanonicalPath();
        } catch (IOException e) {
            throw new GitException("无法解析目标目录：" + e.getMessage(), e);
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            throw new GitException("无法创建目录：" + destDir.getAbsolutePath());
        }
        checkoutTree(treeSha, destDir, rootCanonical, bySha, result, cb);
        return result;
    }

    /** 把 https://host/a/b(.git) 规范化成无尾斜杠、无 .git 后缀的 base 地址，并返回仓库名 */
    public static String repoNameOf(String url) {
        String s = url == null ? "" : url.trim();
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".git")) {
            s = s.substring(0, s.length() - 4);
        }
        int slash = s.lastIndexOf('/');
        String name = slash >= 0 ? s.substring(slash + 1) : s;
        int colon = name.lastIndexOf(':');
        if (colon >= 0) {
            name = name.substring(colon + 1);
        }
        // 去掉非法文件名字符
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == '.') {
                sb.append(c);
            }
        }
        String out = sb.toString();
        if (out.isEmpty() || ".".equals(out) || "..".equals(out)) {
            out = "repo";
        }
        return out;
    }

    private static String normalizeUrl(String url) {
        String s = url;
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.endsWith(".git")) {
            s = s.substring(0, s.length() - 4);
        }
        return s;
    }

    private static void progress(Progress cb, String msg) {
        if (cb != null) {
            try {
                cb.onProgress(msg);
            } catch (Throwable ignored) {
            }
        }
    }

    // ======================= HTTP =======================

    private static class Refs {
        String headSha;
        String headRef = "HEAD";
        final Map<String, String> refs = new HashMap<String, String>();
        final List<String> capabilities = new ArrayList<String>();
    }

    private static HttpURLConnection open(String url, String method, String contentType, String accept) throws IOException {
        URL u = new URL(url);
        HttpURLConnection conn = (HttpURLConnection) u.openConnection();
        conn.setInstanceFollowRedirects(true);
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(180000);
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("Accept", accept == null ? "*/*" : accept);
        if (contentType != null) {
            conn.setRequestProperty("Content-Type", contentType);
        }
        conn.setUseCaches(false);
        return conn;
    }

    private static GitException httpError(int code, String what) {
        if (code == 401 || code == 403) {
            return new GitException(what + "：HTTP " + code + "（仓库不存在，或为私有仓库需要登录，仅支持公开仓库）");
        }
        if (code == 404) {
            return new GitException(what + "：HTTP 404（仓库不存在或地址有误）");
        }
        return new GitException(what + "：HTTP " + code);
    }

    private static Refs fetchRefs(String base) throws GitException {
        HttpURLConnection conn = null;
        try {
            String url = base + "/info/refs?service=git-upload-pack";
            conn = open(url, "GET", null, "*/*");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw httpError(code, "无法读取仓库引用");
            }
            InputStream in = new BufferedInputStream(conn.getInputStream());
            Refs refs = new Refs();
            String symref = null;
            boolean firstRef = true;
            while (true) {
                byte[] pkt = readPkt(in);
                if (pkt == null) {
                    break;
                }
                if (pkt.length == 0) {
                    continue;
                }
                String line = new String(pkt, UTF8);
                if (line.startsWith("#")) {
                    continue;
                }
                if (line.endsWith("\n")) {
                    line = line.substring(0, line.length() - 1);
                }
                String capsPart = null;
                int nul = line.indexOf('\0');
                if (nul >= 0) {
                    capsPart = line.substring(nul + 1);
                    line = line.substring(0, nul);
                }
                int sp = line.indexOf(' ');
                if (sp <= 0) {
                    continue;
                }
                String sha = line.substring(0, sp);
                String name = line.substring(sp + 1);
                if (firstRef) {
                    firstRef = false;
                    if (capsPart != null) {
                        for (String c : capsPart.split(" ")) {
                            if (!c.isEmpty()) {
                                refs.capabilities.add(c);
                                if (c.startsWith("symref=HEAD:")) {
                                    symref = c.substring("symref=HEAD:".length());
                                }
                            }
                        }
                    }
                }
                refs.refs.put(name, sha);
            }
            // 选择默认分支：symref 优先 → main → master → 任意分支 → HEAD
            String chosenRef = null;
            if (symref != null && refs.refs.containsKey(symref)) {
                chosenRef = symref;
            } else if (refs.refs.containsKey("refs/heads/main")) {
                chosenRef = "refs/heads/main";
            } else if (refs.refs.containsKey("refs/heads/master")) {
                chosenRef = "refs/heads/master";
            } else {
                for (String name : refs.refs.keySet()) {
                    if (name.startsWith("refs/heads/")) {
                        chosenRef = name;
                        break;
                    }
                }
            }
            if (chosenRef != null) {
                refs.headRef = chosenRef;
                refs.headSha = refs.refs.get(chosenRef);
            } else if (refs.refs.containsKey("HEAD")) {
                refs.headRef = "HEAD";
                refs.headSha = refs.refs.get("HEAD");
            } else if (!refs.refs.isEmpty()) {
                // 仓库可能 HEAD 指向不存在的分支（空仓库），但存在其他引用，放弃
                refs.headSha = null;
            }
            return refs;
        } catch (GitException e) {
            throw e;
        } catch (IOException e) {
            throw new GitException("连接仓库失败：" + e.getMessage(), e);
        } catch (NumberFormatException e) {
            throw new GitException("服务器响应格式异常：" + e.getMessage(), e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static class PackData {
        InputStream in;      // 位于 PACK 首字节的输入流（不缓冲，避免越过边界）
        long count;
        long packBytes = -1;
    }

    private static PackData downloadPack(String base, String headSha, List<String> serverCaps) throws GitException {
        HttpURLConnection conn = null;
        try {
            StringBuilder caps = new StringBuilder();
            if (serverCaps.contains("ofs-delta")) {
                caps.append("ofs-delta");
            }
            if (serverCaps.contains("no-progress")) {
                if (caps.length() > 0) {
                    caps.append(' ');
                }
                caps.append("no-progress");
            }
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            String want = "want " + headSha + (caps.length() > 0 ? " " + caps : "") + "\n";
            writePkt(body, want.getBytes(UTF8));
            body.write("0000".getBytes(ASCII)); // flush
            writePkt(body, "done\n".getBytes(UTF8));
            byte[] reqBytes = body.toByteArray();

            String url = base + "/git-upload-pack";
            conn = open(url, "POST", "application/x-git-upload-pack-request", "application/x-git-upload-pack-result");
            conn.setDoOutput(true);
            conn.setFixedLengthStreamingMode(reqBytes.length);
            OutputStream os = conn.getOutputStream();
            try {
                os.write(reqBytes);
                os.flush();
            } finally {
                os.close();
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                throw httpError(code, "请求仓库对象失败");
            }
            InputStream raw = conn.getInputStream();
            // 跳过 NAK / ACK 等 pkt，之后紧跟原始 PACK 数据
            while (true) {
                byte[] pkt = readPkt(raw);
                if (pkt == null) {
                    break;
                }
                String s = new String(pkt, UTF8);
                if (s.startsWith("ERR ")) {
                    throw new GitException("服务器返回错误：" + s.trim());
                }
                if (s.startsWith("NAK") || s.startsWith("ACK")) {
                    break;
                }
            }
            PackData pd = new PackData();
            String cl = conn.getHeaderField("Content-Length");
            long totalLen = -1;
            if (cl != null) {
                try {
                    totalLen = Long.parseLong(cl.trim());
                } catch (NumberFormatException ignored) {
                }
            }
            // 读取 4 字节魔数并用 PushbackInputStream 放回（HttpURLConnection 的流不支持 mark）
            java.io.PushbackInputStream in = new java.io.PushbackInputStream(raw, 8);
            byte[] head = new byte[4];
            if (!readFullyOrFail(in, head)) {
                throw new GitException("服务器未返回 PACK 数据");
            }
            String magic = new String(head, ASCII);
            if (!"PACK".equals(magic)) {
                throw new GitException("服务器响应不是 PACK 数据（收到：" + sanitize(magic) + "）");
            }
            in.unread(head);
            pd.in = in;
            pd.packBytes = totalLen;
            return pd;
        } catch (GitException e) {
            if (conn != null) {
                conn.disconnect();
            }
            throw e;
        } catch (IOException e) {
            if (conn != null) {
                conn.disconnect();
            }
            throw new GitException("下载仓库数据失败：" + e.getMessage(), e);
        }
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && i < 8; i++) {
            char c = s.charAt(i);
            sb.append(c >= 32 && c < 127 ? c : '?');
        }
        return sb.toString();
    }

    private static void writePkt(OutputStream os, byte[] data) throws IOException {
        os.write(String.format(Locale.US, "%04x", data.length + 4).getBytes(ASCII));
        os.write(data);
    }

    /** 读取一个 pkt-line；flush(0000) 或 EOF 返回 null */
    private static byte[] readPkt(InputStream in) throws IOException {
        byte[] hdr = new byte[4];
        int got = 0;
        while (got < 4) {
            int n = in.read(hdr, got, 4 - got);
            if (n < 0) {
                return got == 0 ? null : null;
            }
            got += n;
        }
        String s = new String(hdr, ASCII);
        int len;
        try {
            len = Integer.parseInt(s, 16);
        } catch (NumberFormatException e) {
            // 可能是没有 pkt 包装的裸数据（少数服务端），把头部也算作数据的一部分——这里直接报错
            throw new IOException("无法解析 pkt 长度：" + sanitize(s));
        }
        if (len == 0 || len < 4) {
            // flush / 特殊包：返回长度为 0 的数组；EOF 才返回 null
            return new byte[0];
        }
        byte[] data = new byte[len - 4];
        if (!readFullyOrFail(in, data)) {
            throw new IOException("pkt 数据不完整");
        }
        return data;
    }

    private static boolean readFullyOrFail(InputStream in, byte[] buf) throws IOException {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) {
                return false;
            }
            got += n;
        }
        return true;
    }

    // ======================= PACK 解析 =======================

    static final class PackObject {
        int type;      // 1=commit 2=tree 3=blob 4=tag
        byte[] data;
        String sha = "";
    }

    private static final class RawObject {
        long offset;
        int type; // 1-4 或 6(ofs-delta) 7(ref-delta)
        long baseOffset = -1;
        String baseSha;
        byte[] raw; // 普通对象=内容；delta=delta 指令
    }

    /** 带 64KB 缓冲、记录逻辑位置的输入流包装（Inflater 结束后会把未消费字节留在缓冲里） */
    private static final class PackIn {
        final InputStream in;
        final byte[] buf = new byte[65536];
        int pos = 0;
        int len = 0;
        long totalRead = 0;

        PackIn(InputStream in) {
            this.in = in;
        }

        long position() {
            return totalRead - (len - pos);
        }

        int readByte() throws IOException {
            if (pos >= len) {
                fill();
                if (len <= 0) {
                    throw new IOException("PACK 数据意外结束");
                }
            }
            return buf[pos++] & 0xff;
        }

        void readFully(byte[] b, int off, int n) throws IOException {
            while (n > 0) {
                if (pos >= len) {
                    fill();
                    if (len <= 0) {
                        throw new IOException("PACK 数据意外结束");
                    }
                }
                int take = Math.min(n, len - pos);
                System.arraycopy(buf, pos, b, off, take);
                pos += take;
                off += take;
                n -= take;
            }
        }

        private void fill() throws IOException {
            int n = in.read(buf);
            if (n < 0) {
                pos = 0;
                len = 0;
            } else {
                pos = 0;
                len = n;
                totalRead += n;
            }
        }

        byte[] inflate(int size) throws IOException {
            Inflater inf = new Inflater();
            try {
                byte[] out = new byte[size];
                int outPos = 0;
                byte[] tmp = null;
                int fedPos = pos; // 缓冲区中尚未喂给 inflater 的起始位置
                try {
                    while (true) {
                        if (inf.needsInput()) {
                            if (fedPos >= len) {
                                // 缓冲已喂完，再从流里补
                                pos = 0;
                                len = 0;
                                fedPos = 0;
                                int n = in.read(buf);
                                if (n <= 0) {
                                    throw new IOException("zlib 数据不完整");
                                }
                                len = n;
                                totalRead += n;
                            }
                            inf.setInput(buf, fedPos, len - fedPos);
                            fedPos = len;
                        }
                        if (outPos < size) {
                            int got = inf.inflate(out, outPos, size - outPos);
                            outPos += got;
                        } else {
                            if (tmp == null) {
                                tmp = new byte[256];
                            }
                            inf.inflate(tmp);
                        }
                        if (inf.finished()) {
                            break;
                        }
                        if (inf.needsDictionary()) {
                            throw new IOException("不支持带 dictionary 的 zlib 流");
                        }
                    }
                } catch (java.util.zip.DataFormatException dfe) {
                    throw new IOException("zlib 数据损坏：" + dfe.getMessage());
                }
                int rem = inf.getRemaining();
                pos = fedPos - rem;
                if (outPos != size) {
                    throw new IOException("解压后长度不符：期望 " + size + " 实际 " + outPos);
                }
                return out;
            } finally {
                inf.end();
            }
        }
    }

    private static void parsePack(PackData pd, Map<Long, PackObject> byOffset, Map<String, PackObject> bySha, Progress cb)
            throws GitException {
        PackIn pin = new PackIn(pd.in);
        try {
            byte[] magic = new byte[4];
            pin.readFully(magic, 0, 4);
            if (!"PACK".equals(new String(magic, ASCII))) {
                throw new GitException("PACK 魔数错误");
            }
            long version = readIntBE(pin);
            if (version != 2 && version != 3) {
                throw new GitException("不支持的 PACK 版本：" + version);
            }
            long count = readIntBE(pin);
            if (count < 0 || count > 20000000L) {
                throw new GitException("PACK 对象数量异常：" + count);
            }
            pd.count = count;

            List<RawObject> raws = new ArrayList<RawObject>((int) Math.min(count, 4096));
            for (long i = 0; i < count; i++) {
                long entryPos = pin.position();
                RawObject ro = new RawObject();
                ro.offset = entryPos;
                int c = pin.readByte();
                int type = (c >> 4) & 7;
                long size = c & 15;
                int shift = 4;
                while ((c & 0x80) != 0) {
                    c = pin.readByte();
                    size |= ((long) (c & 0x7f)) << shift;
                    shift += 7;
                    if (shift > 56) {
                        throw new GitException("PACK 对象大小编码非法");
                    }
                }
                if (size < 0 || size > MAX_OBJECT_SIZE) {
                    throw new GitException("PACK 对象过大：" + size + "（上限 128MB）");
                }
                ro.type = type;
                if (type == 6) {
                    c = pin.readByte();
                    long off = c & 0x7f;
                    while ((c & 0x80) != 0) {
                        c = pin.readByte();
                        off = ((off + 1) << 7) | (c & 0x7f);
                    }
                    if (off <= 0 || off > entryPos) {
                        throw new GitException("OFS_DELTA 偏移非法");
                    }
                    ro.baseOffset = entryPos - off;
                } else if (type == 7) {
                    byte[] sha = new byte[20];
                    pin.readFully(sha, 0, 20);
                    ro.baseSha = hex(sha);
                } else if (type < 1 || type > 4) {
                    throw new GitException("未知 PACK 对象类型：" + type);
                }
                ro.raw = pin.inflate((int) size);
                raws.add(ro);
                if (cb != null && count > 0 && i % 64 == 0) {
                    cb.onProgress("解析对象 " + (i + 1) + "/" + count);
                }
            }

            // 迭代解析：普通对象直接结算；delta 依赖的基对象可能尚未解析（ref-delta 可后置）
            boolean[] done = new boolean[raws.size()];
            int remaining = raws.size();
            boolean progressed = true;
            while (remaining > 0 && progressed) {
                progressed = false;
                for (int i = 0; i < raws.size(); i++) {
                    if (done[i]) {
                        continue;
                    }
                    RawObject ro = raws.get(i);
                    PackObject result = null;
                    if (ro.type >= 1 && ro.type <= 4) {
                        result = new PackObject();
                        result.type = ro.type;
                        result.data = ro.raw;
                    } else if (ro.type == 6) {
                        PackObject base = byOffset.get(ro.baseOffset);
                        if (base != null) {
                            result = new PackObject();
                            result.type = base.type;
                            result.data = applyDelta(base.data, ro.raw);
                        }
                    } else if (ro.type == 7) {
                        PackObject base = bySha.get(ro.baseSha);
                        if (base != null) {
                            result = new PackObject();
                            result.type = base.type;
                            result.data = applyDelta(base.data, ro.raw);
                        }
                    }
                    if (result != null) {
                        result.sha = objectSha(result.type, result.data);
                        byOffset.put(ro.offset, result);
                        bySha.put(result.sha, result);
                        raws.set(i, null); // 释放 delta 原始数据
                        done[i] = true;
                        remaining--;
                        progressed = true;
                    }
                }
            }
            if (remaining > 0) {
                throw new GitException("有 " + remaining + " 个 delta 对象找不到基对象（可能是 thin pack）");
            }
        } catch (GitException e) {
            throw e;
        } catch (IOException e) {
            throw new GitException("解析 PACK 失败：" + e.getMessage(), e);
        } catch (OutOfMemoryError e) {
            throw new GitException("仓库对象过大，内存不足");
        }
    }

    private static long readIntBE(PackIn pin) throws IOException {
        long v = 0;
        for (int i = 0; i < 4; i++) {
            v = (v << 8) | pin.readByte();
        }
        return v;
    }

    private static byte[] applyDelta(byte[] base, byte[] delta) throws GitException {
        int p = 0;
        try {
            long baseSize = 0;
            int shift = 0;
            while (true) {
                int c = delta[p++] & 0xff;
                baseSize |= ((long) (c & 0x7f)) << shift;
                shift += 7;
                if ((c & 0x80) == 0) {
                    break;
                }
            }
            if (baseSize != base.length) {
                throw new GitException("delta 基对象长度不符：期望 " + baseSize + " 实际 " + base.length);
            }
            long resSize = 0;
            shift = 0;
            while (true) {
                int c = delta[p++] & 0xff;
                resSize |= ((long) (c & 0x7f)) << shift;
                shift += 7;
                if ((c & 0x80) == 0) {
                    break;
                }
            }
            if (resSize < 0 || resSize > MAX_OBJECT_SIZE) {
                throw new GitException("delta 结果过大：" + resSize);
            }
            byte[] out = new byte[(int) resSize];
            int outPos = 0;
            while (p < delta.length) {
                int cmd = delta[p++] & 0xff;
                if ((cmd & 0x80) != 0) {
                    int cpOff = 0;
                    int cpSize = 0;
                    if ((cmd & 0x01) != 0) cpOff |= delta[p++] & 0xff;
                    if ((cmd & 0x02) != 0) cpOff |= (delta[p++] & 0xff) << 8;
                    if ((cmd & 0x04) != 0) cpOff |= (delta[p++] & 0xff) << 16;
                    if ((cmd & 0x08) != 0) cpOff |= (delta[p++] & 0xff) << 24;
                    if ((cmd & 0x10) != 0) cpSize |= delta[p++] & 0xff;
                    if ((cmd & 0x20) != 0) cpSize |= (delta[p++] & 0xff) << 8;
                    if ((cmd & 0x40) != 0) cpSize |= (delta[p++] & 0xff) << 16;
                    if (cpSize == 0) {
                        cpSize = 0x10000;
                    }
                    if (cpOff < 0 || cpSize < 0 || cpOff + cpSize > base.length || outPos + cpSize > out.length) {
                        throw new GitException("delta 拷贝越界");
                    }
                    System.arraycopy(base, cpOff, out, outPos, cpSize);
                    outPos += cpSize;
                } else if (cmd != 0) {
                    if (p + cmd > delta.length || outPos + cmd > out.length) {
                        throw new GitException("delta 插入越界");
                    }
                    System.arraycopy(delta, p, out, outPos, cmd);
                    p += cmd;
                    outPos += cmd;
                } else {
                    throw new GitException("delta 含非法指令 0");
                }
            }
            if (outPos != out.length) {
                throw new GitException("delta 结果长度不符：期望 " + out.length + " 实际 " + outPos);
            }
            return out;
        } catch (ArrayIndexOutOfBoundsException e) {
            throw new GitException("delta 数据损坏");
        }
    }

    // ======================= 检出 =======================

    private static void checkoutTree(String treeSha, File dir, String rootCanonical,
                                     Map<String, PackObject> bySha, CloneResult result, Progress cb) throws GitException {
        PackObject tree = bySha.get(treeSha);
        if (tree == null) {
            throw new GitException("缺少 tree 对象：" + treeSha);
        }
        if (tree.type != 2) {
            throw new GitException("对象类型不是 tree：" + treeSha);
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new GitException("无法创建目录：" + dir.getAbsolutePath());
        }
        byte[] data = tree.data;
        int p = 0;
        while (p < data.length) {
            // "<mode> <name>\0<20字节 sha>"
            int sp = indexOf(data, (byte) ' ', p);
            if (sp < 0) {
                throw new GitException("tree 对象格式损坏");
            }
            int nul = indexOf(data, (byte) 0, sp + 1);
            if (nul < 0 || nul + 21 > data.length) {
                throw new GitException("tree 对象格式损坏");
            }
            String mode = new String(data, p, sp - p, ASCII);
            String name = new String(data, sp + 1, nul - sp - 1, UTF8);
            byte[] shaBytes = new byte[20];
            System.arraycopy(data, nul + 1, shaBytes, 0, 20);
            String sha = hex(shaBytes);
            p = nul + 21;

            if (!isSafeName(name)) {
                result.skipped++;
                continue;
            }
            File target = new File(dir, name);
            String targetCanonical;
            try {
                targetCanonical = target.getCanonicalPath();
            } catch (IOException e) {
                result.skipped++;
                continue;
            }
            if (!targetCanonical.startsWith(rootCanonical + File.separator)) {
                result.skipped++;
                continue;
            }
            if ("40000".equals(mode) || "040000".equals(mode)) {
                checkoutTree(sha, target, rootCanonical, bySha, result, cb);
            } else if ("160000".equals(mode)) {
                // gitlink（子模块）：不克隆子模块
                result.skipped++;
            } else if ("120000".equals(mode)) {
                // 符号链接：出于安全考虑跳过
                result.skipped++;
            } else {
                PackObject blob = bySha.get(sha);
                if (blob == null || blob.type != 3) {
                    throw new GitException("缺少 blob 对象：" + name + " (" + sha + ")");
                }
                FileOutputStream fos = null;
                try {
                    File parent = target.getParentFile();
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs();
                    }
                    fos = new FileOutputStream(target);
                    fos.write(blob.data);
                    fos.flush();
                } catch (IOException e) {
                    throw new GitException("写入文件失败：" + name + "：" + e.getMessage(), e);
                } finally {
                    if (fos != null) {
                        try {
                            fos.close();
                        } catch (IOException ignored) {
                        }
                    }
                }
                result.files++;
                if (cb != null && result.files % 20 == 0) {
                    cb.onProgress("写入文件 " + result.files + " 个…");
                }
            }
        }
    }

    private static boolean isSafeName(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name)) {
            return false;
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) < 32) {
                return false;
            }
        }
        return true;
    }

    private static int indexOf(byte[] data, byte b, int from) {
        for (int i = Math.max(0, from); i < data.length; i++) {
            if (data[i] == b) {
                return i;
            }
        }
        return -1;
    }

    private static String firstLineValue(byte[] data, String prefix) {
        String text = new String(data, UTF8);
        int start = 0;
        while (start < text.length()) {
            int nl = text.indexOf('\n', start);
            String line;
            if (nl < 0) {
                line = text.substring(start);
                start = text.length();
            } else {
                line = text.substring(start, nl);
                start = nl + 1;
            }
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).trim();
            }
            if (line.isEmpty()) {
                break;
            }
        }
        return null;
    }

    // ======================= SHA-1 / hex =======================

    private static String typeName(int type) {
        switch (type) {
            case 1:
                return "commit";
            case 2:
                return "tree";
            case 3:
                return "blob";
            case 4:
                return "tag";
            default:
                return "unknown";
        }
    }

    private static String objectSha(int type, byte[] data) throws GitException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            md.update((typeName(type) + " " + data.length).getBytes(ASCII));
            md.update((byte) 0);
            md.update(data);
            return hex(md.digest());
        } catch (Exception e) {
            throw new GitException("SHA-1 不可用：" + e.getMessage());
        }
    }

    private static String hex(byte[] bytes) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0f];
        }
        return new String(out);
    }
}
