package com.example.musicplayer;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;

/** 从本地音频文件解析内嵌封面（ID3v2 APIC / FLAC METADATA_BLOCK_PICTURE） */
public final class EmbeddedArt {
    private static final String TAG = "EmbeddedArt";

    /** 返回封面图，失败返回 null */
    public static Bitmap read(String path) {
        if (path == null) return null;
        try {
            byte[] head = readHead(path, 2 * 1024 * 1024); // 只读前 2MB，封面通常在开头
            if (head == null) return null;
            Bitmap bm = fromId3(head);
            if (bm == null) bm = fromFlac(head);
            return bm;
        } catch (Throwable e) {
            Log.w(TAG, "read art failed: " + e.getMessage());
            return null;
        }
    }

    private static byte[] readHead(String path, int max) throws Exception {
        File f = new File(path);
        if (!f.exists()) return null;
        int len = (int) Math.min(f.length(), max);
        byte[] buf = new byte[len];
        RandomAccessFile raf = new RandomAccessFile(f, "r");
        try { raf.readFully(buf); } finally { raf.close(); }
        return buf;
    }

    /** ID3v2: "ID3" + 版本 + flags + synchsafe size(4) → frames → APIC */
    private static Bitmap fromId3(byte[] d) {
        if (d.length < 10 || d[0] != 'I' || d[1] != 'D' || d[2] != '3') return null;
        int size = synchsafe(d, 6);
        int end = Math.min(d.length, 10 + size);
        int p = 10;
        // ID3v2.4 可能有 extended header，简单跳过常见情况
        while (p + 10 <= end) {
            String id = new String(d, p, 4, StandardCharsets.ISO_8859_1);
            if (id.charAt(0) == 0) break;
            int frameSize;
            if (d[3] >= 4) {
                frameSize = synchsafe(d, p + 4);
            } else {
                frameSize = ((d[p+4]&0xFF)<<24) | ((d[p+5]&0xFF)<<16) | ((d[p+6]&0xFF)<<8) | (d[p+7]&0xFF);
            }
            if (frameSize <= 0 || p + 10 + frameSize > d.length) break;
            int dataStart = p + 10;
            int dataLen = frameSize;
            if ("APIC".equals(id)) {
                return decodeApic(d, dataStart, dataLen);
            }
            p = dataStart + frameSize;
        }
        return null;
    }

    private static Bitmap decodeApic(byte[] d, int start, int len) {
        try {
            int p = start;
            int enc = d[p] & 0xFF; p++;
            // mime 字符串，以 0 结尾
            StringBuilder mime = new StringBuilder();
            while (p < start + len && d[p] != 0) { mime.append((char)(d[p] & 0xFF)); p++; }
            p++; // 跳过结尾 0
            p++; // picture type
            // 描述字段，按编码跳过
            if (enc == 0 || enc == 3) {
                while (p < start + len && d[p] != 0) p++;
                p++;
            } else if (enc == 1 || enc == 2) {
                while (p + 1 < start + len && !(d[p] == 0 && d[p+1] == 0)) p += 2;
                p += 2;
            }
            if (p >= start + len) return null;
            int imgLen = start + len - p;
            return BitmapFactory.decodeByteArray(d, p, imgLen);
        } catch (Throwable e) {
            return null;
        }
    }

    /** FLAC: "fLaC" + metadata blocks, block type 6 = PICTURE */
    private static Bitmap fromFlac(byte[] d) {
        if (d.length < 8 || d[0] != 'f' || d[1] != 'L' || d[2] != 'a' || d[3] != 'C') return null;
        int p = 4;
        while (p + 4 <= d.length) {
            int type = d[p] & 0x7F;
            int len = ((d[p+1]&0xFF)<<16) | ((d[p+2]&0xFF)<<8) | (d[p+3]&0xFF);
            int body = p + 4;
            if (type == 6 && body + 32 <= d.length) {
                try {
                    int q = body;
                    q += 4; // picture type
                    int mimeLen = ((d[q]&0xFF)<<24)|((d[q+1]&0xFF)<<16)|((d[q+2]&0xFF)<<8)|(d[q+3]&0xFF);
                    q += 4 + mimeLen;
                    int imgLen = ((d[q]&0xFF)<<24)|((d[q+1]&0xFF)<<16)|((d[q+2]&0xFF)<<8)|(d[q+3]&0xFF);
                    q += 4;
                    if (imgLen > 0 && q + imgLen <= d.length)
                        return BitmapFactory.decodeByteArray(d, q, imgLen);
                } catch (Throwable ignored) {}
            }
            if (len <= 0) break;
            p = body + len;
        }
        return null;
    }

    private static int synchsafe(byte[] d, int p) {
        return ((d[p]&0x7F)<<21) | ((d[p+1]&0x7F)<<14) | ((d[p+2]&0x7F)<<7) | (d[p+3]&0x7F);
    }
}
