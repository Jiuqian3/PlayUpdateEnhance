package io.github.jiuqian3.playupdateenhance;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minimal pure-Java DEX scanner.
 *
 * Replaces DexKit (native lib + Kotlin stdlib) for the only job this module
 * needs: find methods whose bytecode references a known anchor string.
 * Runs on a background thread inside the Play process, once per Play
 * version; results (including "not found") are cached by the caller so a
 * failed lookup never rescans on every Play start.
 */
final class DexScan {

    static final class Result {
        /** anchor substring -> method descriptors referencing it */
        final Map<String, List<String>> byAnchor = new HashMap<>();
    }

    static Result scan(String apkPath, String[] anchors) {
        Result result = new Result();
        for (String a : anchors) result.byAnchor.put(a, new ArrayList<String>());
        ZipFile zip = null;
        try {
            zip = new ZipFile(new File(apkPath));
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                String name = e.getName();
                if (!name.startsWith("classes") || !name.endsWith(".dex")) continue;
                byte[] dex = readAll(zip.getInputStream(e));
                if (dex != null) scanDex(dex, anchors, result);
            }
        } catch (Throwable ignored) {
            // Scanning is best-effort; hooks that need it simply stay off.
        } finally {
            if (zip != null) {
                try { zip.close(); } catch (Throwable ignored) {}
            }
        }
        return result;
    }

    private static byte[] readAll(InputStream in) {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            return out.toByteArray();
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- little-endian helpers ----
    private static int u16(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8);
    }

    private static int u32(byte[] d, int o) {
        return (d[o] & 0xff) | ((d[o + 1] & 0xff) << 8)
                | ((d[o + 2] & 0xff) << 16) | ((d[o + 3] & 0xff) << 24);
    }

    private static final class Cursor { int pos; }

    private static int uleb(byte[] d, Cursor c) {
        int result = 0, shift = 0;
        while (true) {
            int b = d[c.pos++] & 0xff;
            result |= (b & 0x7f) << shift;
            if ((b & 0x80) == 0) return result;
            shift += 7;
        }
    }

    private static void scanDex(byte[] d, String[] anchors, Result result) {
        if (d.length < 0x70) return;
        int strSize = u32(d, 0x38), strOff = u32(d, 0x3c);
        int typeSize = u32(d, 0x40), typeOff = u32(d, 0x44);
        int protoOff = u32(d, 0x4c);
        int methOff = u32(d, 0x5c);
        int clsSize = u32(d, 0x60), clsOff = u32(d, 0x64);

        String[] strings = new String[strSize];
        Map<Integer, String> wantString = new HashMap<>();
        for (int i = 0; i < strSize; i++) {
            String s = readString(d, u32(d, strOff + i * 4));
            strings[i] = s;
            if (s == null) continue;
            for (String a : anchors) {
                if (s.contains(a)) { wantString.put(i, a); break; }
            }
        }
        if (wantString.isEmpty()) return;

        String[] types = new String[typeSize];
        for (int i = 0; i < typeSize; i++) {
            int idx = u32(d, typeOff + i * 4);
            types[i] = idx < strSize ? strings[idx] : "?";
        }

        Cursor c = new Cursor();
        for (int ci = 0; ci < clsSize; ci++) {
            int co = clsOff + ci * 32;
            int access = u32(d, co + 4);
            int dataOff = u32(d, co + 24);
            if (dataOff == 0) continue;
            String className = types[u32(d, co)];
            c.pos = dataOff;
            int staticFields = uleb(d, c);
            int instanceFields = uleb(d, c);
            int directMethods = uleb(d, c);
            int virtualMethods = uleb(d, c);
            for (int i = 0; i < staticFields + instanceFields; i++) {
                uleb(d, c); uleb(d, c);
            }
            for (int group = 0; group < 2; group++) {
                int count = group == 0 ? directMethods : virtualMethods;
                int methodIdx = 0;
                for (int i = 0; i < count; i++) {
                    methodIdx += uleb(d, c);
                    uleb(d, c); // access flags
                    int codeOff = uleb(d, c);
                    if (codeOff == 0) continue;
                    Set<String> found = scanCode(d, codeOff, wantString);
                    if (found.isEmpty()) continue;
                    String desc = methodDescriptor(d, methOff, protoOff, types, strings, methodIdx);
                    for (String anchor : found) {
                        List<String> list = result.byAnchor.get(anchor);
                        if (list != null && !list.contains(desc)) list.add(desc);
                    }
                }
            }
        }
    }

    private static Set<String> scanCode(byte[] d, int codeOff, Map<Integer, String> want) {
        Set<String> found = new HashSet<>();
        int insnsSize = u32(d, codeOff + 12);
        int io = codeOff + 16;
        int j = 0;
        while (j < insnsSize) {
            int op = d[io + j * 2] & 0xff;
            if (op == 0x1a && j + 1 < insnsSize) {          // const-string
                String a = want.get(u16(d, io + (j + 1) * 2));
                if (a != null) found.add(a);
                j += 2;
            } else if (op == 0x1b && j + 2 < insnsSize) {   // const-string/jumbo
                String a = want.get(u32(d, io + (j + 1) * 2));
                if (a != null) found.add(a);
                j += 3;
            } else {
                j += 1;
            }
        }
        return found;
    }

    private static String readString(byte[] d, int off) {
        Cursor c = new Cursor();
        c.pos = off;
        try {
            uleb(d, c); // utf16 length
            int start = c.pos;
            int end = start;
            while (end < d.length && d[end] != 0) end++;
            return new String(d, start, end - start, "UTF-8");
        } catch (Throwable t) {
            return null;
        }
    }

    private static String methodDescriptor(byte[] d, int methOff, int protoOff,
                                           String[] types, String[] strings, int methodIdx) {
        int o = methOff + methodIdx * 8;
        String cls = types[u16(d, o)];
        int protoIdx = u16(d, o + 2);
        String name = strings[u32(d, o + 4)];
        int po = protoOff + protoIdx * 12;
        String ret = types[u32(d, po + 4)];
        int paramsOff = u32(d, po + 8);
        StringBuilder sb = new StringBuilder();
        sb.append(cls).append("->").append(name).append('(');
        if (paramsOff != 0) {
            int n = u32(d, paramsOff);
            for (int i = 0; i < n; i++) sb.append(types[u16(d, paramsOff + 4 + i * 2)]);
        }
        sb.append(')').append(ret);
        return sb.toString();
    }

    /** Resolve "Lcls;->name(params)return" to a reflective Method, or null. */
    static Method resolve(String descriptor, ClassLoader cl) {
        try {
            int arrow = descriptor.indexOf("->");
            int paren = descriptor.indexOf('(', arrow);
            int close = descriptor.indexOf(')', paren);
            String className = descriptor.substring(1, arrow - 1).replace('/', '.');
            String name = descriptor.substring(arrow + 2, paren);
            String params = descriptor.substring(paren + 1, close);
            List<Class<?>> paramTypes = new ArrayList<>();
            int i = 0;
            while (i < params.length()) {
                int[] next = new int[1];
                paramTypes.add(parseType(params, i, cl, next));
                i = next[0];
            }
            Class<?> cls = Class.forName(className, false, cl);
            Method m = cls.getDeclaredMethod(name,
                    paramTypes.toArray(new Class<?>[0]));
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Class<?> parseType(String s, int i, ClassLoader cl, int[] next)
            throws Exception {
        char ch = s.charAt(i);
        switch (ch) {
            case 'Z': next[0] = i + 1; return boolean.class;
            case 'B': next[0] = i + 1; return byte.class;
            case 'C': next[0] = i + 1; return char.class;
            case 'S': next[0] = i + 1; return short.class;
            case 'I': next[0] = i + 1; return int.class;
            case 'J': next[0] = i + 1; return long.class;
            case 'F': next[0] = i + 1; return float.class;
            case 'D': next[0] = i + 1; return double.class;
            case 'V': next[0] = i + 1; return void.class;
            case 'L': {
                int semi = s.indexOf(';', i);
                next[0] = semi + 1;
                return Class.forName(s.substring(i + 1, semi).replace('/', '.'), false, cl);
            }
            case '[': {
                Class<?> elem = parseType(s, i + 1, cl, next);
                return java.lang.reflect.Array.newInstance(elem, 0).getClass();
            }
            default:
                throw new IllegalArgumentException("bad type " + ch);
        }
    }
}
