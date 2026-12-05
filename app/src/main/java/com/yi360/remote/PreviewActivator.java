package com.yi360.remote;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import javax.net.SocketFactory;

/** Enables the camera's RTSP viewfinder in standby via its JSON TCP control API. */
public final class PreviewActivator {
    private PreviewActivator() {}
    private static final String HOST = "192.168.42.1";

    public static String enable() throws Exception {
        return enable(HOST, SocketFactory.getDefault(), () -> {});
    }

    static String enable(String host, SocketFactory sockets, LanRtspSession.BeforeStart beforeStart) throws Exception {
        try (Socket socket = sockets.createSocket()) {
            socket.connect(new InetSocketAddress(host, 7878), 6000);
            socket.setSoTimeout(10000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();

            JSONObject hello = new JSONObject();
            hello.put("msg_id", 257);
            hello.put("token", 0);
            send(output, hello);
            JSONObject auth = readJson(input, 257);
            if (auth.optInt("rval", -1) != 0) {
                throw new IOException("Camera authentication rejected: " + auth);
            }
            int token = auth.getInt("param");
            String url = streamUrl(host, auth.optString("rtsp"));

            JSONObject enable = new JSONObject();
            enable.put("msg_id", 259);
            enable.put("token", token);
            enable.put("param", "none_force");
            beforeStart.run();
            send(output, enable);
            JSONObject answer = readJson(input, 259);
            int result = answer.getInt("rval");
            if (result != 0) throw new StartRejected(result);
            return url;
        }
    }

    static final class StartRejected extends IOException {
        StartRejected(int result) {
            super("Camera refused preview (" + result + ")");
        }
    }

    static String streamUrl(String host, String advertised) throws IOException {
        if (advertised.isEmpty()) return "rtsp://" + host + "/live";
        try {
            URI uri = URI.create(advertised);
            if ("rtsp".equals(uri.getScheme())) {
                if (host.equals(uri.getHost())) return uri.toASCIIString();
                // The firmware may still advertise its direct Wi-Fi address in station mode.
                if (HOST.equals(uri.getHost())) {
                    int hostOffset = "rtsp://".length();
                    if (uri.getRawUserInfo() != null) hostOffset += uri.getRawUserInfo().length() + 1;
                    return URI.create(advertised.substring(0, hostOffset) + host
                        + advertised.substring(hostOffset + HOST.length())).toASCIIString();
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Report malformed and unexpected addresses without echoing credentials.
        }
        throw new IOException("Camera returned an unexpected RTSP address");
    }

    /** Read-only authenticated idle heartbeat. Does not start the viewfinder.
     * This behavior is experimental on YI 360 VR V10 firmware.
     */
    public static void ping() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, 7878), 2500);
            socket.setSoTimeout(3500);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            int token = authenticate(input, output);
            // Finish session to avoid leaving 'App Connected' displayed.
            // Some firmware closes the socket immediately after logout;
            // successful authentication alone is the heartbeat signal.
            try { issue(input, output, token, 258); } catch (Exception ignored) { }
        }
    }

    /** A single idle camera session. Only call on MainActivity's serialized cameraQueue. */
    public static final class IdleSession implements AutoCloseable {
        private final Socket socket;
        private final InputStream input;
        private final OutputStream output;
        private final int token;
        private boolean closed;
        // An unsupported battery-status command is NOT a dead TCP connection.
        private boolean batteryQuerySupported = true;
        private boolean storageQuerySupported = true;
        private Integer cachedBattery;
        private Integer cachedUsed;
        private String lastBatteryReply = "not queried";
        public IdleSession() throws Exception {
            socket = new Socket();
            try {
                socket.connect(new InetSocketAddress(HOST, 7878), 2500);
                socket.setSoTimeout(2500);
                socket.setKeepAlive(true);
                input = socket.getInputStream();
                output = socket.getOutputStream();
                token = authenticate(input, output);
            } catch (Exception ex) {
                try { socket.close(); } catch (Exception ignored) {}
                throw ex;
            }
        }
        /** Use one authentication across ticks. If battery command is unsupported,
         * rely on the held socket and a non-authenticating HTTP health check.
         * Whether an open socket alone prevents YI Wi-Fi shutdown requires device testing.
         */
        public void heartbeat() throws Exception {
            if (closed || socket.isClosed()) throw new IOException("Idle session closed");
            if (batteryQuerySupported) {
                try {
                    JSONObject response = issue(input, output, token, 13);
                    lastBatteryReply = response.toString();
                    if (response.optInt("rval", -1) == 0) {
                        Integer level = percentage(response.opt("level"));
                        if (level == null) level = percentage(response.opt("param"));
                        if (level != null) cachedBattery = level;
                    } else {
                        batteryQuerySupported = false; // Firmware doesn't implement this query.
                    }
                } catch (java.net.SocketTimeoutException ex) {
                    lastBatteryReply = "timeout: " + ex.getMessage();
                    batteryQuerySupported = false; // Don't repeatedly timeout or relogin.
                }
            }
            // Verify the camera is accessible without opening another control session.
            httpPing();
        }
        /** Status readings through the existing session. No extra beep-producing login. */
        public DeviceStatus readDeviceStatus(java.util.function.Consumer<String> log) {
            if (closed) return new DeviceStatus(cachedBattery, cachedUsed);
            log.accept("battery msg13=" + lastBatteryReply + "; parsed=" + cachedBattery);
            if (storageQuerySupported) {
                try {
                    JSONObject totalResult = issueWithType(input, output, token, 5, "total");
                    log.accept("SD GET_SPACE(5) type=total: " + totalResult);
                    JSONObject freeResult = issueWithType(input, output, token, 5, "free");
                    log.accept("SD GET_SPACE(5) type=free: " + freeResult);
                    if (totalResult.optInt("rval", -1) == 0 && freeResult.optInt("rval", -1) == 0) {
                        Long total = count(totalResult.opt("param"));
                        Long free = count(freeResult.opt("param"));
                        if (total != null && free != null && free <= total) {
                            cachedUsed = (int)Math.max(0, Math.min(100,
                                Math.round(100.0 * (total - free) / total)));
                        } else log.accept("SD values not usable as capacity counts; showing --");
                    } else { storageQuerySupported = false;
                        log.accept("SD command rejected; no unsupported repeated polls this session"); }
                } catch (Exception ex) {
                    storageQuerySupported = false;
                    log.accept("SD status read error: " + ex.getClass().getSimpleName() + ": " + ex.getMessage());
                }
            } else log.accept("SD GET_SPACE unsupported in this session");
            log.accept("parsed status: battery=" + cachedBattery + "%, SD used=" + cachedUsed + "%");
            return new DeviceStatus(cachedBattery, cachedUsed);
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            try { issue(input, output, token, 258); } catch (Exception ignored) {}
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    /** Structured status readings, without treating unsupported fields as real percentages. */
    public static final class DeviceStatus {
        public final Integer batteryPercent;
        public final Integer sdUsedPercent;
        public DeviceStatus(Integer batteryPercent, Integer sdUsedPercent) {
            this.batteryPercent = batteryPercent; this.sdUsedPercent = sdUsedPercent;
        }
    }
    private static Integer percentage(Object value) {
        if (value == null || value == JSONObject.NULL) return null;
        try {
            int n = Integer.parseInt(String.valueOf(value));
            return n >= 0 && n <= 100 ? n : null;
        } catch (Exception ignored) { return null; }
    }
    private static Long count(Object value) {
        if (value == null || value == JSONObject.NULL) return null;
        try { long n = Long.parseLong(String.valueOf(value)); return n > 0 ? n : null; }
        catch (Exception ignored) { return null; }
    }
    public static DeviceStatus readDeviceStatus() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, 7878), 3000);
            socket.setSoTimeout(2500);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            int token = authenticate(input, output);
            Integer battery = null, used = null;
            Long total = null, free = null;
            try {
                JSONObject v = issue(input, output, token, 13);
                if (v.optInt("rval", -1) == 0) {
                    battery = percentage(v.opt("level"));
                    if (battery == null) battery = percentage(v.opt("param"));
                }
            } catch (Exception ignored) {}
            try {
                JSONObject v = issueWithType(input, output, token, 5, "total");
                if (v.optInt("rval", -1) == 0) total = count(v.opt("param"));
            } catch (Exception ignored) {}
            try {
                JSONObject v = issueWithType(input, output, token, 5, "free");
                if (v.optInt("rval", -1) == 0) free = count(v.opt("param"));
            } catch (Exception ignored) {}
            if (total != null && free != null && free <= total) {
                used = (int)Math.max(0, Math.min(100, Math.round(100.0 * (total - free) / total)));
            }
            try { issue(input, output, token, 258); } catch (Exception ignored) {}
            return new DeviceStatus(battery, used);
        }
    }

    /** Silent HTTP reachability heartbeat. Does not authenticate or change camera mode. */
    public static void httpPing() throws Exception {
        HttpURLConnection c = (HttpURLConnection)new URL("http://" + HOST + "/DCIM/").openConnection();
        c.setConnectTimeout(2600); c.setReadTimeout(2600);
        c.setUseCaches(false);
        try {
            int response = c.getResponseCode();
            if (response < 200 || response >= 400)
                throw new IOException("Camera HTTP " + response);
            try (InputStream in = c.getInputStream()) {
                // Consume a small portion to complete the request without fetching camera media.
                byte[] b = new byte[256]; in.read(b);
            }
        } finally { c.disconnect(); }
    }

    /** Read-only best-effort V10 information; these Ambarella commands are unverified on V10. */
    public static String readCameraInfo() throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, 7878), 4500);
            socket.setSoTimeout(3500);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            int token = authenticate(input, output);
            String battery = "Unavailable", capacity = "Unavailable", free = "Unavailable";
            String firmware = "Unavailable", model = "YI 360 VR V10";
            try {
                JSONObject v = issue(input, output, token, 13);
                if (v.optInt("rval", -1) == 0) {
                    Object level = v.opt("level");
                    if (level == null) level = v.opt("param");
                    if (level instanceof Number) battery = level + "%";
                    else if (level != null && String.valueOf(level).matches("\\d{1,3}")) battery = level + "%";
                    else if (v.has("type")) battery = v.optString("type", "Unavailable") + " (percentage unavailable)";
                }
            } catch (Exception ignored) { }
            try {
                JSONObject v = issueWithType(input, output, token, 5, "total");
                if (v.optInt("rval", -1) == 0 && v.opt("param") instanceof Number)
                    capacity = formatCapacity(v.getLong("param"));
            } catch (Exception ignored) { }
            try {
                JSONObject v = issueWithType(input, output, token, 5, "free");
                if (v.optInt("rval", -1) == 0 && v.opt("param") instanceof Number)
                    free = formatCapacity(v.getLong("param"));
            } catch (Exception ignored) { }
            try {
                JSONObject v = issue(input, output, token, 11);
                if (v.optInt("rval", -1) == 0) {
                    model = v.optString("model", model);
                    firmware = v.optString("firmwareVersion", v.optString("fw_ver", "Unavailable"));
                }
            } catch (Exception ignored) { }
            try { issue(input, output, token, 258); } catch (Exception ignored) { }
            return "Model: " + model + "\nBattery: " + battery
                + "\nSD card total: " + capacity + "\nSD card free: " + free
                + "\nFirmware: " + firmware
                + "\n\nValues marked unavailable are not confirmed by this camera firmware.";
        }
    }

    private static String formatCapacity(long value) {
        // Ambarella GET_SPACE typically uses KiB, but units vary by firmware.
        return String.format(java.util.Locale.US, "%,d (camera-reported units)", value);
    }
    private static JSONObject issueWithType(InputStream input, OutputStream output, int token, int id, String type) throws Exception {
        JSONObject cmd = new JSONObject(); cmd.put("msg_id", id); cmd.put("token", token); cmd.put("type", type);
        send(output, cmd); return readJson(input, id);
    }

    /** Camera-side cleanup: 260 stops the viewfinder; 258 releases the control session. */
    public static void stop() throws Exception {
        stop(HOST, SocketFactory.getDefault());
    }

    static void stop(String host, SocketFactory sockets) throws Exception {
        try (Socket socket = sockets.createSocket()) {
            socket.connect(new InetSocketAddress(host, 7878), 6000);
            socket.setSoTimeout(10000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            int token = authenticate(input, output);
            Exception stopError = null;
            try {
                JSONObject answer = issue(input, output, token, 260);
                if (answer.optInt("rval", -1) != 0)
                    throw new IOException("Camera rejected stop viewfinder (260): " + answer);
            } catch (Exception ex) { stopError = ex; }
            // Always try to close the session, even if 260 was rejected.
            try {
                JSONObject answer = issue(input, output, token, 258);
                if (answer.optInt("rval", -1) != 0)
                    throw new IOException("Camera rejected end session (258): " + answer);
            } catch (Exception ex) {
                // Firmware may close the session itself after STOP_VF.
                // A successful STOP_VF is sufficient to proceed with capture.
                if (stopError != null) stopError.addSuppressed(ex);
            }
            if (stopError != null) throw stopError;
        }
    }

    /** Send a photo / video command in its own authenticated control session. */
    public static void command(int command) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(HOST, 7878), 6000);
            socket.setSoTimeout(10000);
            InputStream input = socket.getInputStream();
            OutputStream output = socket.getOutputStream();
            int token = authenticate(input, output);
            JSONObject result = issue(input, output, token, command);
            if (result.optInt("rval", -1) != 0)
                throw new IOException("Camera rejected " + command + ": " + result);
            // Avoid holding the camera in remote-session mode after a capture command.
            try { issue(input, output, token, 258); } catch (Exception ignored) { }
        }
    }

    private static int authenticate(InputStream input, OutputStream output) throws Exception {
        JSONObject hello = new JSONObject();
        hello.put("msg_id", 257);
        hello.put("token", 0);
        send(output, hello);
        JSONObject answer = readJson(input, 257);
        if (answer.optInt("rval", -1) != 0)
            throw new IOException("Camera authentication failed: " + answer);
        return answer.getInt("param");
    }

    private static JSONObject issue(InputStream input, OutputStream output, int token, int id) throws Exception {
        JSONObject cmd = new JSONObject();
        cmd.put("msg_id", id);
        cmd.put("token", token);
        send(output, cmd);
        return readJson(input, id);
    }

    private static void send(OutputStream output, JSONObject command) throws IOException {
        byte[] bytes = (command.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        output.write(bytes);
        output.flush();
    }

    /** Reads a complete JSON object even if the device does not append newline characters. */
    private static JSONObject readJson(InputStream input, int expectedMessage) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean insideString = false;
        boolean escaped = false;
        int depth = 0;
        boolean started = false;
        while (bytes.size() < 65536) {
            int n = input.read(); // Socket read timeout is enforced by caller.
            if (n < 0) throw new IOException("Camera closed control connection");
            char c = (char)n;
            if (!started) {
                if (c != '{') continue;
                started = true;
            }
            bytes.write(n);
            if (insideString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') insideString = false;
            } else {
                if (c == '"') insideString = true;
                else if (c == '{') depth++;
                else if (c == '}') depth--;
            }
            if (started && depth == 0) {
                JSONObject message = new JSONObject(bytes.toString("UTF-8"));
                if (message.optInt("msg_id", -1) == expectedMessage) return message;
                bytes.reset();
                started = false;
                escaped = false;
                insideString = false;
            }
        }
        throw new IOException("Camera JSON response too large");
    }
}
