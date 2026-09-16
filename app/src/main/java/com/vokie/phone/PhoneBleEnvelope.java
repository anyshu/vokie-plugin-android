package com.vokie.phone;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * BLE 控制消息分片信封，与 PC 端 src/shared/phoneBleEnvelope.ts 完全一致。
 *
 * GATT 写入与通知必须落在单个 ATT 载荷内；v2 配对消息携带 base64 的 P-256
 * 公钥（约 300 字节），超过保守 MTU 预算，因此每条 JSON 控制/状态消息都拆成
 * [version, fragmentIndex, fragmentCount] + UTF-8 块。音频沿用 0x5041 16 字节
 * 头封装，不走此信封。
 */
final class PhoneBleEnvelope {
    static final int HEADER_BYTES = 3;
    static final int VERSION = 1;

    private PhoneBleEnvelope() { }

    static List<byte[]> encode(byte[] payload, int maxChunkBytes) {
        int chunkBytes = Math.max(1, maxChunkBytes - HEADER_BYTES);
        int count = Math.max(1, (payload.length + chunkBytes - 1) / chunkBytes);
        if (count > 255) {
            throw new IllegalArgumentException("控制消息超过分片上限");
        }
        List<byte[]> chunks = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            int offset = index * chunkBytes;
            int length = Math.min(chunkBytes, payload.length - offset);
            byte[] chunk = new byte[HEADER_BYTES + Math.max(0, length)];
            chunk[0] = VERSION;
            chunk[1] = (byte) index;
            chunk[2] = (byte) count;
            if (length > 0) {
                System.arraycopy(payload, offset, chunk, HEADER_BYTES, length);
            }
            chunks.add(chunk);
        }
        return chunks;
    }

    static List<byte[]> encode(String text, int maxChunkBytes) {
        return encode(text.getBytes(StandardCharsets.UTF_8), maxChunkBytes);
    }

    /** 收端重组器；每个 characteristic 一个实例。 */
    static final class Decoder {
        private int count = 0;
        private byte[][] parts;

        /** 返回完整消息字节，尚未收齐时返回 null；分片非法时抛异常。 */
        byte[] push(byte[] fragment) {
            if (fragment == null || fragment.length < HEADER_BYTES) {
                throw new IllegalArgumentException("信封分片过短");
            }
            if (fragment[0] != VERSION) {
                throw new IllegalArgumentException("信封版本不支持");
            }
            int index = fragment[1] & 0xff;
            int total = fragment[2] & 0xff;
            if (total == 0 || index >= total) {
                throw new IllegalArgumentException("信封分片序号非法");
            }
            byte[] body = new byte[fragment.length - HEADER_BYTES];
            System.arraycopy(fragment, HEADER_BYTES, body, 0, body.length);
            if (total == 1) {
                count = 0;
                parts = null;
                return body;
            }
            if (count != total) {
                // 新消息开始：丢弃未收齐的旧消息。
                count = total;
                parts = new byte[total][];
            }
            parts[index] = body;
            for (byte[] part : parts) {
                if (part == null) return null;
            }
            int length = 0;
            for (byte[] part : parts) length += part.length;
            byte[] message = new byte[length];
            int offset = 0;
            for (byte[] part : parts) {
                System.arraycopy(part, 0, message, offset, part.length);
                offset += part.length;
            }
            count = 0;
            parts = null;
            return message;
        }

        void reset() {
            count = 0;
            parts = null;
        }
    }
}
