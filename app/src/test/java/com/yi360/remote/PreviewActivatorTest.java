package com.yi360.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import org.junit.Test;

public class PreviewActivatorTest {
    @Test public void usesTheAddressReturnedByWifiSetupWhenTheCameraAdvertisesItsAccessPoint() throws Exception {
        assertEquals("rtsp://192.168.1.23/live",
            PreviewActivator.streamUrl("192.168.1.23", "rtsp://192.168.42.1/live"));
        assertEquals("rtsp://root@192.168.1.23:8554/viewfinder?name=a%2Bb",
            PreviewActivator.streamUrl("192.168.1.23", "rtsp://root@192.168.42.1:8554/viewfinder?name=a%2Bb"));
        assertEquals("rtsp://192.168.1.23/live", PreviewActivator.streamUrl("192.168.1.23", ""));
    }

    @Test public void preservesAStreamUrlOnTheSelectedCamera() throws Exception {
        String address = "rtsp://root@192.168.42.1:8554/viewfinder";
        assertEquals(address, PreviewActivator.streamUrl("192.168.42.1", address));
    }

    @Test(expected = IOException.class) public void rejectsADifferentHost() throws Exception {
        PreviewActivator.streamUrl("192.168.42.1", "rtsp://192.168.42.1@192.168.42.12/live");
    }

    @Test public void acceptsOnlyUnambiguousUnicastCameraAddresses() {
        assertTrue(CameraWifiProvisioner.isCameraIpv4("192.168.1.23"));
        assertFalse(CameraWifiProvisioner.isCameraIpv4("000.000.000.000"));
        assertFalse(CameraWifiProvisioner.isCameraIpv4("192.168.1.023"));
        assertFalse(CameraWifiProvisioner.isCameraIpv4("127.0.0.1"));
        assertFalse(CameraWifiProvisioner.isCameraIpv4("224.0.0.1"));
        assertFalse(CameraWifiProvisioner.isCameraIpv4("192.168.1.256"));
    }
}
