package com.yi360.remote;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.SocketTimeoutException;
import org.junit.Test;

public class LanRtspSessionTest {
    private static final String HOST = "192.168.1.23";
    private final TestStore store = new TestStore();

    @Test public void recoversStopAfterTheStartReplyIsLost() throws Exception {
        LanRtspSession original = new LanRtspSession(store);
        assertThrows(SocketTimeoutException.class, () -> original.start(HOST, beforeStart -> {
            beforeStart.run();
            assertEquals(HOST, store.readHost());
            throw new SocketTimeoutException();
        }));

        LanRtspSession reopened = new LanRtspSession(store);
        assertEquals(HOST, reopened.pendingHost());
        assertThrows(IOException.class, () -> reopened.start(HOST, beforeStart -> {
            fail("A pending preview must be stopped before starting another");
            return null;
        }));
        assertThrows(SocketTimeoutException.class, () -> reopened.stop(host -> {
            throw new SocketTimeoutException();
        }));
        assertEquals(HOST, reopened.pendingHost());
        reopened.stop(host -> assertEquals(HOST, host));
        assertNull(new LanRtspSession(store).pendingHost());
    }

    @Test public void failureBeforeSendingDoesNotCreatePendingStop() {
        LanRtspSession session = new LanRtspSession(store);
        assertThrows(IOException.class, () -> session.start(HOST, beforeStart -> {
            throw new IOException("Unable to connect");
        }));
        assertNull(session.pendingHost());
    }

    @Test public void explicitRejectionClearsPendingStop() {
        LanRtspSession session = new LanRtspSession(store);
        assertThrows(PreviewActivator.StartRejected.class, () -> session.start(HOST, beforeStart -> {
            beforeStart.run();
            throw new PreviewActivator.StartRejected(-1);
        }));
        assertNull(session.pendingHost());
    }

    @Test public void writeFailurePreventsSendingTheStartCommand() {
        store.writable = false;
        LanRtspSession session = new LanRtspSession(store);
        assertThrows(IOException.class, () -> session.start(HOST, beforeStart -> {
            beforeStart.run();
            fail("The start command must not be sent");
            return null;
        }));
        assertNull(session.pendingHost());
    }

    private static final class TestStore implements LanRtspSession.Store {
        private String host;
        boolean writable = true;

        @Override public String readHost() { return host; }
        @Override public boolean writeHost(String host) {
            if (!writable) return false;
            this.host = host;
            return true;
        }
    }
}
