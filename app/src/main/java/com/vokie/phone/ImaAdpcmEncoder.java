package com.vokie.phone;

/**
 * IMA ADPCM 帧编码器（16 kHz 单声道，20 ms / 320 样本一帧）。
 *
 * 帧布局与 AI Passport / PC 端 adpcmDecoder.ts 一致：
 *
 * | 偏移 | 大小 | 值                                  |
 * | ---- | ---- | ----------------------------------- |
 * | 0    | 2    | 初始预测值 int16 LE（即样本 0）      |
 * | 2    | 1    | IMA 步长索引 0..88                   |
 * | 3    | 2    | 样本数 uint16 LE                     |
 * | 5    | 1    | 保留，必须为 0                       |
 * | 6    | N    | IMA 半字节，低半字节在前              |
 *
 * 320 样本编码为 166 字节（8.3 kB/s）。每帧携带自己的预测值和步长索引，
 * 丢帧不会污染后续帧的解码状态；编码器在会话内跨帧复用步长索引。
 */
final class ImaAdpcmEncoder {
    static final int[] STEP_TABLE = {
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37,
            41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173,
            190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
            724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
            2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894,
            6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289,
            16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
    };
    private static final int[] INDEX_TABLE = {
            -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8
    };
    private static final int HEADER_BYTES = 6;

    private int stepIndex;

    /** 每次录音会话开始时调用，重置跨帧步长。 */
    void reset() {
        stepIndex = 0;
    }

    int stepIndex() {
        return stepIndex;
    }

    /** 编码一帧 PCM（320 样本）为 166 字节 ADPCM 帧。 */
    byte[] encode(short[] pcm) {
        if (pcm == null || pcm.length == 0 || pcm.length > 4096) {
            throw new IllegalArgumentException("ADPCM 输入长度非法");
        }
        int nibbleBytes = (pcm.length - 1 + 1) / 2;
        byte[] output = new byte[HEADER_BYTES + nibbleBytes];
        int predictor = pcm[0];
        output[0] = (byte) (predictor & 0xff);
        output[1] = (byte) ((predictor >> 8) & 0xff);
        int startIndex = stepIndex;
        output[2] = (byte) startIndex;
        output[3] = (byte) (pcm.length & 0xff);
        output[4] = (byte) ((pcm.length >> 8) & 0xff);
        output[5] = 0;
        for (int i = 1; i < pcm.length; i++) {
            int step = STEP_TABLE[stepIndex];
            int diff = pcm[i] - predictor;
            int nibble = diff < 0 ? 8 : 0;
            if (nibble != 0) diff = -diff;
            if (diff >= step) {
                nibble |= 4;
                diff -= step;
            }
            if (diff >= (step >> 1)) {
                nibble |= 2;
                diff -= (step >> 1);
            }
            if (diff >= (step >> 2)) nibble |= 1;
            int delta = (step >> 3)
                    + ((nibble & 4) != 0 ? step : 0)
                    + ((nibble & 2) != 0 ? (step >> 1) : 0)
                    + ((nibble & 1) != 0 ? (step >> 2) : 0);
            if ((nibble & 8) != 0) {
                predictor = Math.max(-32768, predictor - delta);
            } else {
                predictor = Math.min(32767, predictor + delta);
            }
            stepIndex = Math.max(0, Math.min(88, stepIndex + INDEX_TABLE[nibble]));
            int nibbleOffset = i - 1;
            if ((nibbleOffset & 1) != 0) {
                output[HEADER_BYTES + (nibbleOffset >> 1)] |= (byte) ((nibble << 4) & 0xf0);
            } else {
                output[HEADER_BYTES + (nibbleOffset >> 1)] |= (byte) (nibble & 0x0f);
            }
        }
        return output;
    }
}
