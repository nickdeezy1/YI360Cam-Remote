package com.yi360.remote;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.UUID;

/** Call from the main thread after requesting Bluetooth permissions. */
@SuppressLint("MissingPermission")
final class CameraWifiProvisioner {
    interface Listener {
        void onDevice(BluetoothDevice device, String name);
        void onConnected(String ip);
        void onError(String message);
    }

    private static UUID uuid(int channel) {
        return UUID.fromString("0" + channel + "000000-6179-696a-656b-69796f616978");
    }

    private static final UUID SERVICE = uuid(0), WIFI = uuid(1), LIVE = uuid(3), CONTROL = uuid(4);
    private enum Stage { IDLE, AUTHORIZATION, SESSION, STATUS, WIFI, CONNECTED }
    private Stage stage = Stage.IDLE;
    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HashSet<BluetoothDevice> found = new HashSet<>();
    private final HashMap<UUID, YiBleFrames.Reader> replies = new HashMap<>();
    private final ArrayDeque<Write> writes = new ArrayDeque<>();
    private BluetoothLeScanner scanner;
    private ScanCallback scanCallback;
    private BluetoothGatt gatt;
    private BluetoothGattService service;
    private String ssid, password;
    private int token, beat;
    private long lastHeartbeat;
    private boolean writing;
    private final Runnable timeout = () -> fail("Timed out waiting for the camera. Check its screen for a pairing request.");
    private final Runnable writeTimeout = () -> fail("The camera did not acknowledge a Bluetooth write.");
    private final Runnable heartbeat = new Runnable() {
        @Override public void run() {
            if (SystemClock.elapsedRealtime() - lastHeartbeat > 40000) {
                fail("The camera stopped responding over Bluetooth.");
                return;
            }
            send(CONTROL, "id", 2, "heart", ++beat, "token", token);
            if (gatt != null) main.postDelayed(this, 10000);
        }
    };

    CameraWifiProvisioner(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    void scan() {
        cancel();
        try {
            BluetoothManager manager = context.getSystemService(BluetoothManager.class);
            BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
            scanner = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (scanner == null) {
                fail("Enable Bluetooth before searching for the camera.");
                return;
            }
            scanCallback = new ScanCallback() {
                @Override public void onScanResult(int type, ScanResult result) {
                    if (scanCallback != this) return;
                    BluetoothDevice device = result.getDevice();
                    String name = result.getScanRecord() == null ? null : result.getScanRecord().getDeviceName();
                    try {
                        if (name == null) name = device.getName();
                        // The original client also recognizes the vendor prefix on renamed cameras.
                        if ((name != null && name.startsWith("YI360_") || device.getAddress().startsWith("58:70:C6:"))
                                && found.add(device)) {
                            listener.onDevice(device, name != null ? name : "YI 360 VR");
                        }
                    } catch (SecurityException e) {
                        fail("Bluetooth permission was revoked.");
                    }
                }
                @Override public void onScanFailed(int code) {
                    if (scanCallback == this) fail("Bluetooth scan failed (" + code + ").");
                }
            };
            scanner.startScan(scanCallback);
            main.postDelayed(() -> {
                if (found.isEmpty()) fail("No YI 360 VR was found. Check that the camera is on and ready to pair.");
                else stopScan();
            }, 30000);
        } catch (SecurityException | IllegalStateException e) {
            fail("Bluetooth is unavailable or permission was denied.");
        }
    }

    void connect(BluetoothDevice device, String ssid, String password) {
        cancel();
        if (device == null || ssid == null || ssid.isEmpty() || ssid.getBytes(StandardCharsets.UTF_8).length > 32
                || password == null || password.getBytes(StandardCharsets.UTF_8).length > 64) {
            fail("Check the Wi-Fi network name and password.");
            return;
        }
        this.ssid = ssid;
        this.password = password;
        stage = Stage.AUTHORIZATION;
        try {
            gatt = device.connectGatt(context, false, callbacks, BluetoothDevice.TRANSPORT_LE,
                    BluetoothDevice.PHY_LE_1M_MASK, main);
            if (gatt == null) fail("Unable to connect to the camera over Bluetooth.");
            else armTimeout(20000);
        } catch (SecurityException | IllegalStateException e) {
            fail("Bluetooth is unavailable or permission was denied.");
        }
    }

    private void armTimeout(long millis) {
        main.removeCallbacks(timeout);
        main.postDelayed(timeout, millis);
    }

    private void stopScan() {
        ScanCallback callback = scanCallback;
        scanCallback = null;
        if (callback != null && scanner != null) {
            try { scanner.stopScan(callback); } catch (SecurityException | IllegalStateException ignored) {}
        }
        scanner = null;
    }

    void cancel() {
        main.removeCallbacksAndMessages(null);
        stopScan();
        found.clear();
        BluetoothGatt old = gatt;
        gatt = null;
        if (old != null) {
            try { old.disconnect(); } catch (SecurityException ignored) {}
            try { old.close(); } catch (SecurityException ignored) {}
        }
        stage = Stage.IDLE;
        ssid = password = null;
        service = null;
        writing = false;
        token = beat = 0;
        replies.clear();
        writes.clear();
    }

    private void fail(String message) {
        cancel();
        listener.onError(message);
    }

    private final BluetoothGattCallback callbacks = new BluetoothGattCallback() {
        @Override public void onConnectionStateChange(BluetoothGatt current, int status, int state) {
            if (current != gatt) return;
            try {
                if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                    fail("Camera Bluetooth connection lost (" + status + ").");
                } else if (state == BluetoothProfile.STATE_CONNECTED && !current.discoverServices()) {
                    fail("Unable to discover the camera's Bluetooth service.");
                }
            } catch (SecurityException e) { fail("Bluetooth permission was revoked."); }
        }

        @Override public void onServicesDiscovered(BluetoothGatt current, int status) {
            if (current != gatt || service != null) return;
            service = current.getService(SERVICE);
            if (status != BluetoothGatt.GATT_SUCCESS || service == null) {
                fail("The device does not offer the YI 360 camera service.");
                return;
            }
            try {
                // YI registers local notifications on these channels without a CCC descriptor write.
                for (UUID id : new UUID[]{CONTROL, LIVE, WIFI}) {
                    BluetoothGattCharacteristic characteristic = service.getCharacteristic(id);
                    if (characteristic == null || !current.setCharacteristicNotification(characteristic, true)) {
                        fail("The YI 360 camera's Bluetooth channels are unavailable.");
                        return;
                    }
                    replies.put(id, new YiBleFrames.Reader());
                }
                armTimeout(60000);
                send(CONTROL, "mac", clientId(), "id", 3, "token", 0);
            } catch (SecurityException e) { fail("Bluetooth permission was revoked."); }
        }

        @Override public void onCharacteristicWrite(BluetoothGatt current, BluetoothGattCharacteristic characteristic, int status) {
            if (current != gatt || !writing) return;
            Write sent = writes.peek();
            if (status != BluetoothGatt.GATT_SUCCESS || sent == null || !sent.channel.equals(characteristic.getUuid())) {
                fail("The camera refused a Bluetooth write.");
                return;
            }
            main.removeCallbacks(writeTimeout);
            writes.remove();
            writing = false;
            writeNext();
        }

        @Override public void onCharacteristicChanged(BluetoothGatt current, BluetoothGattCharacteristic characteristic) {
            receive(current, characteristic.getUuid(), characteristic.getValue());
        }
        @Override public void onCharacteristicChanged(BluetoothGatt current, BluetoothGattCharacteristic characteristic, byte[] value) {
            receive(current, characteristic.getUuid(), value);
        }
    };

    private String clientId() {
        SharedPreferences prefs = context.getSharedPreferences("yi_ble_pairing", Context.MODE_PRIVATE);
        String id = prefs.getString("client_id", null);
        if (id == null) {
            // Android hides the handset MAC; use a distinct, locally administered ID for camera approval.
            byte[] bytes = new byte[6];
            new SecureRandom().nextBytes(bytes);
            bytes[0] = (byte) ((bytes[0] & 0xfc) | 2);
            id = String.format(Locale.ROOT, "%02X:%02X:%02X:%02X:%02X:%02X",
                    bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5]);
            prefs.edit().putString("client_id", id).apply();
        }
        return id;
    }

    private void receive(BluetoothGatt current, UUID channel, byte[] value) {
        if (current != gatt) return;
        YiBleFrames.Reader reader = replies.get(channel);
        if (reader == null) return;
        try {
            String text = reader.read(value);
            if (text == null) return;
            JSONObject reply = new JSONObject(text);
            handleReply(channel, reply.getInt("type"), reply.getInt("rval"), reply.optString("param"));
        } catch (IllegalArgumentException | JSONException e) {
            fail("The camera returned an invalid Bluetooth message.");
        }
    }

    private void handleReply(UUID channel, int type, int result, String param) {
        if (stage == Stage.AUTHORIZATION && channel.equals(CONTROL) && type == 6 && result < 0) {
            fail("Camera refused the pairing request (" + result + ").");
        } else if (stage == Stage.AUTHORIZATION && channel.equals(LIVE) && type == 1) {
            if (result == 18) {
                stage = Stage.SESSION;
                armTimeout(15000);
                send(CONTROL, "session", 0, "token", 0, "id", 1);
            } else if (result == 19) {
                fail("Pairing was declined on the camera.");
            }
        } else if (stage == Stage.SESSION && channel.equals(CONTROL) && type == 2) {
            if (result != 0) {
                fail("Camera refused the Bluetooth session (" + result + ").");
                return;
            }
            token = Integer.parseInt(param);
            stage = Stage.STATUS;
            lastHeartbeat = SystemClock.elapsedRealtime();
            main.postDelayed(heartbeat, 5000);
            armTimeout(15000);
            send(CONTROL, "get", 0, "id", 0, "token", token);
        } else if (stage == Stage.STATUS && channel.equals(CONTROL) && type == 1) {
            if (result != 1 && result != 2) {
                fail(result == 0 ? "The camera is already broadcasting." : "Camera is unavailable (" + result + ").");
                return;
            }
            stage = Stage.WIFI;
            armTimeout(60000);
            main.postDelayed(() -> {
                send(LIVE, "live", 3, "token", token);
                if (gatt == null) return;
                send(WIFI, "ssid", ssid, "pwd", password, "token", token);
                ssid = password = null;
            }, result == 2 ? 2000 : 0);
        } else if (stage == Stage.WIFI && channel.equals(WIFI) && type == 1) {
            if (result == 0) return;
            if (result != 1) {
                fail(result == 2 ? "Camera rejected the Wi-Fi password." : "Camera could not join the network (" + result + ").");
                return;
            }
            if (!isCameraIpv4(param)) {
                fail("The camera returned an invalid Wi-Fi address.");
                return;
            }
            main.removeCallbacks(timeout);
            stage = Stage.CONNECTED;
            listener.onConnected(param);
        } else if (channel.equals(CONTROL) && type == 3 && stage != Stage.IDLE) {
            if (result == 0) lastHeartbeat = SystemClock.elapsedRealtime();
            else fail("Camera ended its Bluetooth session.");
        }
    }

    static boolean isCameraIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return false;
        for (String part : parts) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) return false;
        }
        int first = Integer.parseInt(parts[0]);
        return first != 0 && first != 127 && first < 224;
    }

    private void send(UUID channel, Object... fields) {
        JSONObject data = new JSONObject();
        try {
            for (int i = 0; i < fields.length; i += 2) data.put((String) fields[i], fields[i + 1]);
        } catch (JSONException e) {
            fail("Unable to encode the camera command.");
            return;
        }
        for (byte[] chunk : YiBleFrames.encode(data.toString())) writes.add(new Write(channel, chunk));
        writeNext();
    }

    private static final class Write {
        final UUID channel;
        final byte[] bytes;
        Write(UUID channel, byte[] bytes) { this.channel = channel; this.bytes = bytes; }
    }

    private void writeNext() {
        if (writing || writes.isEmpty()) return;
        Write next = writes.element();
        BluetoothGattCharacteristic characteristic = service.getCharacteristic(next.channel);
        int mode = characteristic.getWriteType();
        try {
            boolean accepted;
            if (Build.VERSION.SDK_INT >= 33) {
                accepted = gatt.writeCharacteristic(characteristic, next.bytes, mode) == BluetoothStatusCodes.SUCCESS;
            } else {
                characteristic.setValue(next.bytes);
                accepted = gatt.writeCharacteristic(characteristic);
            }
            if (accepted) {
                writing = true;
                main.postDelayed(writeTimeout, 5000);
            } else fail("Unable to send the Bluetooth command.");
        } catch (SecurityException e) { fail("Bluetooth permission was revoked."); }
    }
}

/** YI's fixed 20-byte ATT frames contain a start marker, numbered fragments, and an end marker. */
final class YiBleFrames {
    private static final int PAYLOAD = 18;

    static byte[][] encode(String message) {
        StringBuilder ascii = new StringBuilder(message.length());
        for (int i = 0; i < message.length(); i++) {
            char c = message.charAt(i);
            if (c <= 127) ascii.append(c);
            else ascii.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
        }
        byte[] bytes = ascii.toString().getBytes(StandardCharsets.US_ASCII);
        // The OEM sends a final empty fragment when the payload is a multiple of 18.
        int count = bytes.length / PAYLOAD + 1;
        if (count >= 254) throw new IllegalArgumentException("Message too long");
        byte[][] frames = new byte[count + 2][];
        frames[0] = new byte[]{(byte) 254, (byte) count};
        for (int seq = 1; seq <= count; seq++) {
            int offset = (seq - 1) * PAYLOAD;
            int length = Math.min(PAYLOAD, bytes.length - offset);
            byte[] frame = new byte[length + 2];
            frame[0] = (byte) seq;
            frame[1] = (byte) length;
            System.arraycopy(bytes, offset, frame, 2, length);
            frames[seq] = frame;
        }
        frames[count + 1] = new byte[]{(byte) 255};
        return frames;
    }

    static final class Reader {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int count, received;

        String read(byte[] value) {
            if (value == null || value.length == 0) throw new IllegalArgumentException();
            int seq = value[0] & 255;
            if (seq == 254) {
                if (value.length < 2 || (value[1] & 255) == 0 || (value[1] & 255) >= 254) throw new IllegalArgumentException();
                count = value[1] & 255;
                received = 0;
                out.reset();
            } else if (seq == 255) {
                if (count == 0 || received != count) throw new IllegalArgumentException();
                count = 0;
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } else {
                if (value.length < 2 || seq != received + 1 || seq > count) throw new IllegalArgumentException();
                int length = value[1] & 255;
                if (length > PAYLOAD || length > value.length - 2) throw new IllegalArgumentException();
                out.write(value, 2, length);
                received++;
            }
            return null;
        }
    }
}
