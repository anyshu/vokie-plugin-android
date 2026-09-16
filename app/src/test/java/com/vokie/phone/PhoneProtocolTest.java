package com.vokie.phone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;

import java.nio.charset.StandardCharsets;

public final class PhoneProtocolTest {
    @Test
    public void createsSendAndUndoControls() {
        assertEquals(
                "{\"v\":1,\"type\":\"send_enter\",\"sessionId\":0,\"seq\":7}",
                new String(PhoneProtocol.sendEnter(7), StandardCharsets.UTF_8));
        assertEquals(
                "{\"v\":1,\"type\":\"undo_last_output\",\"sessionId\":0,\"seq\":8}",
                new String(PhoneProtocol.undoLastOutput(8), StandardCharsets.UTF_8));
    }

    @Test
    public void includesRecordingModeWhenStartingAudio() {
        assertEquals(
                "{\"v\":1,\"type\":\"ptt_down\",\"sessionId\":12,\"seq\":3," +
                        "\"recordingMode\":\"handsfree\"}",
                new String(PhoneProtocol.pttDown(12, 3, "handsfree"),
                        StandardCharsets.UTF_8));
    }

    @Test
    public void bleConfigDeclaresAdpcmCodecAndAppVersion() throws Exception {
        JSONObject config = new JSONObject(new String(
                PhoneProtocol.config("android", "adpcm", "0.4.0"),
                StandardCharsets.UTF_8));
        assertEquals(1, config.getInt("v"));
        assertEquals("vokie-phone", config.getString("device"));
        assertEquals("android", config.getString("platform"));
        assertEquals("0.4.0", config.getString("appVersion"));
        JSONObject audio = config.getJSONObject("audio");
        assertEquals("adpcm", audio.getString("codec"));
        assertEquals(16000, audio.getInt("sampleRate"));
        assertEquals(1, audio.getInt("channels"));
        assertEquals(20, audio.getInt("frameMs"));
        // PC 端 parsePhoneDeviceConfig 拒绝缺失字段，这里确保 JSON 可解析。
        assertTrue(config.toString().contains("codec"));
    }
}
