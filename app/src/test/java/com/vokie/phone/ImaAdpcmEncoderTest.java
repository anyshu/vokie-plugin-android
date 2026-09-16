package com.vokie.phone;

import static org.junit.Assert.*;

import org.junit.Test;

public class ImaAdpcmEncoderTest {
    private static final int FRAME_SAMPLES = 320;

    private short[] buildWave(int frames) {
        short[] pcm = new short[frames * FRAME_SAMPLES];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) Math.round(
                    Math.sin((i / (double) pcm.length) * Math.PI * 8) * 12000 +
                            Math.sin((i / (double) pcm.length) * Math.PI * 31) * 3000);
        }
        return pcm;
    }

    @Test
    public void encodes320SamplesInto166ByteFrame() {
        ImaAdpcmEncoder encoder = new ImaAdpcmEncoder();
        short[] pcm = buildWave(1);
        byte[] frame = encoder.encode(pcm);
        assertEquals(166, frame.length);
        // 帧头：预测值 = 样本 0，样本数 = 320。
        assertEquals(pcm[0], (short) ((frame[0] & 0xff) | (frame[1] << 8)));
        assertEquals(320, (frame[3] & 0xff) | ((frame[4] & 0xff) << 8));
        assertEquals(0, frame[5]);
    }

    @Test
    public void roundTripsAgainstReferenceDecoder() {
        ImaAdpcmEncoder encoder = new ImaAdpcmEncoder();
        short[] pcm = buildWave(4);
        int maxError = 0;
        for (int frameIndex = 0; frameIndex < 4; frameIndex++) {
            short[] slice = new short[FRAME_SAMPLES];
            System.arraycopy(pcm, frameIndex * FRAME_SAMPLES, slice, 0, FRAME_SAMPLES);
            byte[] frame = encoder.encode(slice);
            short[] decoded = decode(frame);
            assertEquals(FRAME_SAMPLES, decoded.length);
            if (frameIndex > 0) {
                // 第一帧承担步长爬坡误差；后续帧必须紧跟信号。
                for (int i = 0; i < FRAME_SAMPLES; i++) {
                    maxError = Math.max(maxError, Math.abs(decoded[i] - slice[i]));
                }
            }
        }
        assertTrue("max reconstruction error too large: " + maxError, maxError <= 1800);
    }

    @Test
    public void silentFrameEncodesToZeroSamples() {
        ImaAdpcmEncoder encoder = new ImaAdpcmEncoder();
        byte[] frame = encoder.encode(new short[FRAME_SAMPLES]);
        short[] decoded = decode(frame);
        for (short sample : decoded) assertEquals(0, sample);
    }

    @Test
    public void stepIndexCarriesAcrossFramesButResetsPerSession() {
        ImaAdpcmEncoder encoder = new ImaAdpcmEncoder();
        encoder.encode(buildWave(2));
        int carried = encoder.stepIndex();
        assertTrue(carried > 0);
        encoder.reset();
        assertEquals(0, encoder.stepIndex());
    }

    @Test
    public void rejectsInvalidInput() {
        ImaAdpcmEncoder encoder = new ImaAdpcmEncoder();
        try {
            encoder.encode(new short[0]);
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
        }
    }

    /**
     * 参考解码器，与 PC 端 decodeImaAdpcmFrame 算法一致：
     * predictor int16 LE + stepIndex + sampleCount u16 LE + reserved + nibbles。
     */
    private static short[] decode(byte[] frame) {
        int predictor = (short) ((frame[0] & 0xff) | (frame[1] << 8));
        int stepIndex = Math.min(88, frame[2] & 0xff);
        int sampleCount = (frame[3] & 0xff) | ((frame[4] & 0xff) << 8);
        int[] stepTable = ImaAdpcmEncoder.STEP_TABLE;
        int[] indexTable = {-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8};
        short[] pcm = new short[sampleCount];
        pcm[0] = (short) predictor;
        for (int i = 1; i < sampleCount; i++) {
            int nibbleOffset = i - 1;
            int b = frame[6 + (nibbleOffset >> 1)] & 0xff;
            int nibble = (nibbleOffset & 1) != 0 ? b >> 4 : b & 0x0f;
            int step = stepTable[stepIndex];
            int delta = step >> 3;
            if ((nibble & 4) != 0) delta += step;
            if ((nibble & 2) != 0) delta += step >> 1;
            if ((nibble & 1) != 0) delta += step >> 2;
            predictor = (nibble & 8) != 0
                    ? Math.max(-32768, predictor - delta)
                    : Math.min(32767, predictor + delta);
            pcm[i] = (short) predictor;
            stepIndex = Math.max(0, Math.min(88, stepIndex + indexTable[nibble]));
        }
        return pcm;
    }
}
