package com.shilapi.xcertplay.transport;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.util.Log;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Callable;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function3;

/** Uses the firmware's public Bluetooth entry point, including its signature check. */
public final class Ss11Bluetooth {
    private static final String TAG = "DiPlay-SS11";
    private static final String BT = "com.ecarx.xui.adaptapi.bt.";
    private static final String SETTINGS = BT + "settings.IBtSettings";
    private static final String SPP = BT + "spp.ISpp";
    private static final String UNAVAILABLE =
            "车机缺少无线 CarPlay 所需的蓝牙数据通道，请使用 USB 连接。";
    private static final int CONNECT_TIMEOUT_MS = 12000;

    private Ss11Bluetooth() {}

    static final class TransportUnavailable extends IOException {
        TransportUnavailable() { super(UNAVAILABLE); }
    }

    public static boolean isTransportUnavailableMessage(String message) {
        return message != null && message.contains(UNAVAILABLE);
    }

    public static List<AnwPairedDevice> pairedDevices(Context context) throws IOException {
        List<AnwPairedDevice> remembered = rememberedDevices(context);
        if (!remembered.isEmpty()) return remembered;
        if (!wirelessTransportAvailable(context)) throw new TransportUnavailable();
        try {
            return readPairedDevices(context);
        } catch (IOException error) {
            try {
                return Ss11OpenBluetooth.pairedDevices(context);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("已取消读取配对列表。", interrupted);
            }
        }
    }

    /**
     * The SS-11 firmware never exposes its pairing list to third-party apps: the adapt API rejects
     * the signing check, the Goc callback never answers and the OpenAPI init returns unauthorized.
     * The user has already picked the iPhone in the app UI, so that choice is authoritative.
     */
    private static List<AnwPairedDevice> rememberedDevices(Context context) {
        List<AnwPairedDevice> devices = new ArrayList<AnwPairedDevice>();
        try {
            SharedPreferences prefs = context.getSharedPreferences("diplay", Context.MODE_PRIVATE);
            String address = normalizeAddress(prefs.getString("phone_address", null));
            if (address == null) return devices;
            String name = prefs.getString("phone_name", null);
            devices.add(new AnwPairedDevice(address,
                    name == null || name.trim().isEmpty() ? "iPhone" : name.trim()));
        } catch (RuntimeException error) {
            Log.w(TAG, "Unable to read the remembered iPhone", error);
        }
        return devices;
    }

    static boolean wirelessTransportAvailable(Context context) throws IOException {
        return Ss11StpBluetooth.localAddress() != null || Ss11GocBt.sppReady(context)
                || readyVendorSpp(context) != null
                || enabledAdapter() != null;
    }

    static List<AnwPairedDevice> readPairedDevices(Context context) throws IOException {
        try {
            List<AnwPairedDevice> devices = Ss11GocBt.pairedDevices(context);
            Log.i(TAG, "Goc paired device count: " + devices.size());
            return devices;
        } catch (IOException error) {
            Log.w(TAG, "Goc paired list unavailable, trying adapt API", error);
        }
        Map<String, AnwPairedDevice> devices = new LinkedHashMap<String, AnwPairedDevice>();
        Object settings = vendorProfile(context, "getBtSettings");
        if (settings != null && Boolean.TRUE.equals(invoke(SETTINGS, settings, "isBluetoothServiceReady"))) {
            List<?> paired = (List<?>) invoke(SETTINGS, settings, "reqBtPairedDevices");
            if (paired != null) {
                for (Object device : paired) {
                    if (device != null) {
                        String type = BT + "common.BtDevice";
                        add(devices, (String) invoke(type, device, "getAddress"),
                                (String) invoke(type, device, "getName"));
                    }
                }
            }
        } else {
            BluetoothAdapter adapter = enabledAdapter();
            if (adapter == null) throw new IOException(UNAVAILABLE);
            for (BluetoothDevice device : adapter.getBondedDevices()) {
                add(devices, device.getAddress(), device.getName());
            }
        }
        Log.i(TAG, "Paired device count: " + devices.size());
        return new ArrayList<AnwPairedDevice>(devices.values());
    }

    static void add(Map<String, AnwPairedDevice> devices, String address, String name) {
        String normalized = normalizeAddress(address);
        if (normalized == null) return;
        String label = name == null || name.trim().isEmpty() ? "未命名设备" : name.trim();
        devices.put(normalized, new AnwPairedDevice(normalized, label));
    }

    static String normalizeAddress(String address) {
        if (address == null) return null;
        String normalized = address.trim().toUpperCase(Locale.ROOT);
        return BluetoothAdapter.checkBluetoothAddress(normalized)
                && !"00:00:00:00:00:00".equals(normalized) && !"02:00:00:00:00:00".equals(normalized)
                ? normalized : null;
    }

    public static int hotspotChannel(int observedChannel) {
        int liveChannel = Ss11StpBluetooth.hotspotChannel();
        return liveChannel > 0 ? liveChannel : observedChannel;
    }

    public static String localAddress(Context context) throws IOException {
        String bridgeAddress = Ss11StpBluetooth.localAddress();
        if (bridgeAddress != null) return bridgeAddress;
        try {
            return Ss11GocBt.localAddress(context);
        } catch (IOException error) {
            Log.w(TAG, "Goc local address unavailable, trying adapt API", error);
        }
        Object settings = vendorProfile(context, "getBtSettings");
        String address = settings == null ? null :
                normalizeAddress((String) invoke(SETTINGS, settings, "getBtLocalAddress"));
        BluetoothAdapter adapter = enabledAdapter();
        if (address == null && adapter != null) address = normalizeAddress(adapter.getAddress());
        if (address == null) throw new IOException("无法读取无线 CarPlay 所需的车机蓝牙地址。");
        return address;
    }

    public static BlockingDuplexByteStream connect(Context context, String address, UUID uuid,
            Function1 progress, Function0 cancel) throws Exception {
        address = normalizeAddress(address);
        if (address == null) throw new IOException("蓝牙地址无效。");
        if (Ss11StpBluetooth.localAddress() != null) {
            if (progress != null) progress.invoke("正在通过车机蓝牙桥连接 iPhone");
            return Ss11StpBluetooth.connect(address, cancel);
        }
        if (Ss11GocBt.sppReady(context)) {
            return Ss11GocBt.connect(context, address, progress, cancel);
        }
        Object spp = readyVendorSpp(context);
        if (spp != null) {
            if (progress != null) progress.invoke("正在通过车机原生蓝牙连接");
            Session session = new Session(spp, address);
            try {
                session.connect(cancel);
                return session.stream;
            } catch (Exception error) {
                session.close();
                throw error;
            }
        }
        BluetoothAdapter adapter = enabledAdapter();
        if (adapter == null) {
            Log.i(TAG, "Wireless iAP2 unavailable: no OEM SPP or Android RFCOMM transport");
            throw new TransportUnavailable();
        }
        return connectAndroid(adapter, address, uuid, cancel);
    }

    private static Object readyVendorSpp(Context context) throws IOException {
        Object spp = vendorProfile(context, "getSpp");
        return spp != null && Boolean.TRUE.equals(invoke(SPP, spp, "isSppServiceReady")) ? spp : null;
    }

    private static BlockingDuplexByteStream connectAndroid(BluetoothAdapter adapter, String address,
            UUID uuid, Function0 cancel) throws Exception {
        final BluetoothSocket socket = adapter.getRemoteDevice(address).createRfcommSocketToServiceRecord(uuid);
        FutureTask<Void> task = new FutureTask<Void>(new Callable<Void>() {
            public Void call() throws IOException { socket.connect(); return null; }
        });
        Thread worker = new Thread(task, "DiPlay-SS11-RFCOMM");
        worker.setDaemon(true);
        worker.start();
        boolean connected = false;
        try {
            long deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS;
            while (!task.isDone()) {
                checkConnect(cancel, deadline);
                Thread.sleep(75);
            }
            task.get();
            BluetoothRfcommDuplexStream stream = new BluetoothRfcommDuplexStream(socket);
            connected = true;
            return stream;
        } catch (ExecutionException error) {
            throw new IOException("Android 蓝牙连接失败。", error.getCause());
        } finally {
            if (!connected) {
                task.cancel(true);
                try { socket.close(); } catch (IOException ignored) {}
            }
        }
    }

    private static BluetoothAdapter enabledAdapter() {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        return adapter != null && adapter.isEnabled() ? adapter : null;
    }

    private static Object vendorProfile(Context context, String getter) {
        try {
            Object api = invoke(BT + "Bt", null, "create", new Class<?>[]{Context.class}, context);
            if (api == null) {
                Log.i(TAG, "Vehicle Bluetooth API rejected this app");
                return null;
            }
            return invoke(BT + "Bt", api, getter);
        } catch (IOException error) {
            Log.w(TAG, "Vehicle Bluetooth API unavailable", error);
            return null;
        }
    }

    static Object invoke(String type, Object target, String name) throws IOException {
        return invoke(type, target, name, new Class<?>[0]);
    }

    static Object invoke(String type, Object target, String name, Class<?>[] params,
            Object... args) throws IOException {
        try {
            return Class.forName(type).getMethod(name, params).invoke(target, args);
        } catch (ReflectiveOperationException error) {
            throw new IOException("车机蓝牙接口调用失败：" + name, error);
        } catch (LinkageError error) {
            throw new IOException("车机蓝牙接口无法加载：" + name, error);
        }
    }

    private static void checkConnect(Function0 cancel, long deadline) throws IOException {
        if (cancel != null && Boolean.TRUE.equals(cancel.invoke())) throw new IOException("蓝牙连接已取消。");
        if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("车机蓝牙连接超时。");
    }

    private static final class Session implements InvocationHandler {
        private static final Class<?>[] ADDRESS = {String.class};
        private final Object spp;
        private final String address;
        private final Class<?>[] callbackType;
        private final Object callback;
        final CallbackDuplexByteStream stream;
        private boolean registered;
        private boolean requested;
        private volatile boolean connected;

        Session(Object spp, String address) throws ClassNotFoundException {
            this.spp = spp;
            this.address = address;
            callbackType = new Class<?>[]{Class.forName(BT + "spp.ISppCallback")};
            callback = Proxy.newProxyInstance(callbackType[0].getClassLoader(), callbackType, this);
            stream = new CallbackDuplexByteStream(new Function3<byte[], Integer, Integer, Integer>() {
                public Integer invoke(byte[] bytes, Integer offset, Integer length) {
                    try {
                        int count = Math.min(length, 1024);
                        byte[] packet = new byte[count];
                        System.arraycopy(bytes, offset, packet, 0, count);
                        Ss11Bluetooth.invoke(SPP, Session.this.spp, "reqSppSendData",
                                new Class<?>[]{String.class, byte[].class}, Session.this.address, packet);
                        return count;
                    } catch (IOException error) {
                        throw new IllegalStateException(error);
                    }
                }
            }, new Function0<Object>() {
                public Object invoke() { close(); return null; }
            }, 1024, 262144);
        }

        void connect(Function0 cancel) throws IOException, InterruptedException {
            long deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS;
            checkConnect(cancel, deadline);
            if (isConnected()) throw new IOException("此手机已有车机蓝牙数据连接，请先断开该连接。");
            registered = Boolean.TRUE.equals(Ss11Bluetooth.invoke(SPP, spp, "registerSppCallback", callbackType, callback));
            if (!registered) throw new IOException("车机蓝牙服务未接受连接回调。");
            requested = Boolean.TRUE.equals(Ss11Bluetooth.invoke(SPP, spp, "reqSppConnect", ADDRESS, address));
            if (!requested) throw new IOException("车机蓝牙服务拒绝了连接请求。");
            while (!isConnected()) {
                checkConnect(cancel, deadline);
                Thread.sleep(150);
            }
            connected = true;
            Log.i(TAG, "Vehicle SPP connected");
        }

        private boolean isConnected() throws IOException {
            return Boolean.TRUE.equals(Ss11Bluetooth.invoke(SPP, spp, "isSppConnected", ADDRESS, address));
        }

        synchronized void close() {
            connected = false;
            if (registered) {
                registered = false;
                try { Ss11Bluetooth.invoke(SPP, spp, "unregisterSppCallback", callbackType, callback); }
                catch (IOException error) { Log.w(TAG, "Unregistering vehicle SPP callback", error); }
            }
            if (requested) {
                requested = false;
                try { Ss11Bluetooth.invoke(SPP, spp, "reqSppDisconnect", ADDRESS, address); }
                catch (IOException error) { Log.w(TAG, "Closing vehicle SPP session", error); }
            }
        }

        public Object invoke(Object proxy, Method method, Object[] args) {
            String name = method.getName();
            if ("equals".equals(name)) return proxy == args[0];
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "DiPlay SS-11 SPP callback";
            if ("onSppDataReceived".equals(name) && address.equalsIgnoreCase((String) args[0])) {
                stream.onBytes((byte[]) args[1]);
            } else if ("onSppErrorResponse".equals(name) && connected
                    && address.equalsIgnoreCase((String) args[0])) {
                stream.onFailure(new IOException("车机蓝牙连接报错：" + args[1]));
            }
            return null;
        }
    }
}
