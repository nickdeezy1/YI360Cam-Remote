package com.yi360.remote;

import java.io.IOException;

/** Call on a single queue shared by all instances using the same store. */
final class LanRtspSession {
    interface Store {
        String readHost();
        boolean writeHost(String host);
    }

    interface BeforeStart {
        void run() throws IOException;
    }

    interface Start {
        String run(BeforeStart beforeStart) throws Exception;
    }

    interface Stop {
        void run(String host) throws Exception;
    }

    private final Store store;
    private boolean startedHere;

    LanRtspSession(Store store) {
        this.store = store;
    }

    String pendingHost() {
        return store.readHost();
    }

    boolean startedHere() {
        return startedHere;
    }

    String start(String host, Start start) throws Exception {
        if (pendingHost() != null) throw new IOException("Stop the pending RTSP preview first");
        try {
            return start.run(() -> {
                writeHost(host);
                startedHere = true;
            });
        } catch (PreviewActivator.StartRejected failure) {
            forget();
            throw failure;
        }
    }

    void stop(Stop stop) throws Exception {
        String host = pendingHost();
        if (host == null) return;
        stop.run(host);
        forget();
    }

    void forget() throws IOException {
        writeHost(null);
        startedHere = false;
    }

    private void writeHost(String host) throws IOException {
        if (!store.writeHost(host)) throw new IOException("Unable to save the RTSP recovery state");
    }
}
