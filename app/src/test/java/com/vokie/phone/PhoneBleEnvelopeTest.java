package com.vokie.phone;

import static org.junit.Assert.*;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class PhoneBleEnvelopeTest {
    @Test
    public void shortMessageStaysInSingleFragment() {
        String text = "{\"v\":1,\"type\":\"ptt_down\",\"sessionId\":1,\"seq\":0}";
        List<byte[]> chunks = PhoneBleEnvelope.encode(text, 180);
        assertEquals(1, chunks.size());
        assertEquals(1, chunks.get(0)[0]);
        assertEquals(0, chunks.get(0)[1]);
        assertEquals(1, chunks.get(0)[2]);
        PhoneBleEnvelope.Decoder decoder = new PhoneBleEnvelope.Decoder();
        assertEquals(text, new String(decoder.push(chunks.get(0)), StandardCharsets.UTF_8));
    }

    @Test
    public void longPairingMessageRoundTripsAcrossFragments() {
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i < 40; i++) builder.append("abcdefghij");
        String text = builder.toString();
        List<byte[]> chunks = PhoneBleEnvelope.encode(text, 64);
        assertTrue(chunks.size() > 1);
        PhoneBleEnvelope.Decoder decoder = new PhoneBleEnvelope.Decoder();
        String assembled = null;
        for (int i = 0; i < chunks.size() - 1; i++) {
            assertNull(decoder.push(chunks.get(i)));
        }
        assembled = new String(
                decoder.push(chunks.get(chunks.size() - 1)), StandardCharsets.UTF_8);
        assertEquals(text, assembled);
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i)[1] & 0xff);
            assertEquals(chunks.size(), chunks.get(i)[2] & 0xff);
            assertTrue(chunks.get(i).length <= 64);
        }
    }

    @Test
    public void invalidFragmentsAreRejected() {
        PhoneBleEnvelope.Decoder decoder = new PhoneBleEnvelope.Decoder();
        try {
            decoder.push(new byte[]{1, 0});
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
        }
        try {
            decoder.push(new byte[]{2, 0, 1, 'a'});
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
        }
        try {
            decoder.push(new byte[]{1, 2, 1, 'a'});
            fail("expected rejection");
        } catch (IllegalArgumentException expected) {
        }
    }

    @Test
    public void newMessageResetsIncompletePredecessor() {
        List<byte[]> first = PhoneBleEnvelope.encode("x".repeat(300), 64);
        List<byte[]> second = PhoneBleEnvelope.encode("y".repeat(100), 64);
        PhoneBleEnvelope.Decoder decoder = new PhoneBleEnvelope.Decoder();
        decoder.push(first.get(0));
        for (int i = 0; i < second.size() - 1; i++) {
            assertNull(decoder.push(second.get(i)));
        }
        String assembled = new String(
                decoder.push(second.get(second.size() - 1)), StandardCharsets.UTF_8);
        assertEquals("y".repeat(100), assembled);
    }

    @Test
    public void emptyPayloadProducesOneEmptyFragment() {
        List<byte[]> chunks = PhoneBleEnvelope.encode(new byte[0], 180);
        assertEquals(1, chunks.size());
        assertEquals(PhoneBleEnvelope.HEADER_BYTES, chunks.get(0).length);
        assertEquals(0, new PhoneBleEnvelope.Decoder().push(chunks.get(0)).length);
    }

    @Test
    public void fragmentCountMatchesPcEnvelopeEncoder() {
        // 与 PC 端 encodePhoneBleEnvelope 的分片规则保持一致：
        // ceil(len / (max-3))，至少一片。
        int payloadLength = 350;
        List<byte[]> chunks = PhoneBleEnvelope.encode(
                "a".repeat(payloadLength).getBytes(StandardCharsets.UTF_8), 180);
        assertEquals((int) Math.ceil(payloadLength / 177.0), chunks.size());
        assertEquals(payloadLength, totalBytes(chunks));
    }

    private int totalBytes(List<byte[]> chunks) {
        int total = 0;
        for (byte[] chunk : chunks) total += chunk.length - PhoneBleEnvelope.HEADER_BYTES;
        return total;
    }
}
