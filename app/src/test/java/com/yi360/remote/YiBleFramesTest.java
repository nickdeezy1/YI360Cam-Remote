package com.yi360.remote;

import static org.junit.Assert.*;
import java.nio.charset.StandardCharsets;
import org.junit.Test;

public class YiBleFramesTest {
    @Test public void exactMultipleUsesEmptyLastFragmentLikeTheCameraClient() {
        String text = "123456789012345678";
        byte[][] frames = YiBleFrames.encode(text);
        assertArrayEquals(new byte[]{(byte) 254, 2}, frames[0]);
        assertEquals(20, frames[1].length);
        assertEquals(text, new String(frames[1], 2, 18, StandardCharsets.US_ASCII));
        assertArrayEquals(new byte[]{2, 0}, frames[2]);
        assertArrayEquals(new byte[]{(byte) 255}, frames[3]);
        assertEquals(text, decode(frames));
    }

    @Test public void nonAsciiNetworkNamesTravelAsJsonEscapesWithinTheAttLimit() {
        byte[][] frames = YiBleFrames.encode("{\"ssid\":\"café📷\"}");
        for (byte[] frame : frames) assertTrue(frame.length <= 20);
        assertEquals("{\"ssid\":\"caf\\u00e9\\ud83d\\udcf7\"}", decode(frames));
    }

    @Test public void malformedOrMissingFragmentsCannotCompleteAResponse() {
        YiBleFrames.Reader reader = new YiBleFrames.Reader();
        assertThrows(IllegalArgumentException.class, () -> reader.read(new byte[]{(byte) 255}));
        reader.read(new byte[]{(byte) 254, 2});
        assertThrows(IllegalArgumentException.class, () -> reader.read(new byte[]{2, 0}));
        assertThrows(IllegalArgumentException.class, () -> reader.read(new byte[]{1, 3, 0}));
        reader.read(new byte[]{1, 1, 'a'});
        assertThrows(IllegalArgumentException.class, () -> reader.read(new byte[]{(byte) 255}));
    }

    @Test public void cameraMayPadPacketsAndSplitUtf8AcrossFragments() {
        YiBleFrames.Reader reader = new YiBleFrames.Reader();
        assertNull(reader.read(new byte[]{(byte) 254, 2, 0}));
        assertNull(reader.read(new byte[]{1, 1, (byte) 0xc3, 0}));
        assertNull(reader.read(new byte[]{2, 1, (byte) 0xa9, 0}));
        assertEquals("é", reader.read(new byte[]{(byte) 255, 0}));
    }

    private static String decode(byte[][] frames) {
        YiBleFrames.Reader reader = new YiBleFrames.Reader();
        for (int i = 0; i < frames.length - 1; i++) assertNull(reader.read(frames[i]));
        return reader.read(frames[frames.length - 1]);
    }
}
