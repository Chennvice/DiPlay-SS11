package com.shilapi.xcertplay.transport;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function1;
import kotlin.jvm.functions.Function3;

/**
 * Talks to the GKUI Bluetooth stack directly.
 *
 * The firmware's public adapt API (com.ecarx.xui.adaptapi) returns null from getSpp() and gates
 * Bt.create() behind a native signature check. The real stack lives in com.goc.bt, whose services
 * are exported without any permission and implement SPP with Apple iAP2 authentication - exactly
 * the channel wireless CarPlay needs.
 */
public final class Ss11GocBt {
    private static final String TAG = "DiPlay-SS11";
    private static final String PKG = "com.goc.bt";
    private static final String APK = "/system/app/GocBtAPI/GocBtAPI.apk";
    private static final String ACTION_BT = "com.goc.bt.service.GocServiceBluetooth";
    private static final String ACTION_SPP = "com.goc.bt.service.GocServiceSpp";
    private static final String IFACE_BT = "com.goc.bt.aidl.IGocCommandBluetooth";
    private static final String IFACE_SPP = "com.goc.bt.aidl.IGocCommandSpp";
    private static final String CB_BT = "com.goc.bt.aidl.IGocCallbackBluetooth";
    private static final String CB_SPP = "com.goc.bt.aidl.IGocCallbackSpp";
    private static final int BIND_TIMEOUT_MS = 1500;
    private static final int SPEAK_TIMEOUT_MS = 12000;

    private static ClassLoader loader;
    private static Object bluetooth;
    private static Object spp;

    private Ss11GocBt() {}

    public static boolean available(Context context) {
        try {
            Object service = service(context, ACTION_BT, IFACE_BT);
            return service != null && Boolean.TRUE.equals(invoke(service, "isBluetoothServiceReady"));
        } catch (IOException error) {
            Log.i(TAG, "Goc Bluetooth service unavailable: " + error.getMessage());
            return false;
        }
    }

    public static boolean sppReady(Context context) {
        try {
            Object service = service(context, ACTION_SPP, IFACE_SPP);
            return service != null && Boolean.TRUE.equals(invoke(service, "isSppServiceReady"));
        } catch (IOException error) {
            Log.i(TAG, "Goc SPP service unavailable: " + error.getMessage());
            return false;
        }
    }

    public static String localAddress(Context context) throws IOException {
        Object service = service(context, ACTION_BT, IFACE_BT);
        if (service == null) throw new IOException("车机蓝牙服务未响应。");
        String address = Ss11Bluetooth.normalizeAddress((String) invoke(service, "getBtLocalAddress"));
        if (address == null) throw new IOException("车机蓝牙服务未返回本机地址。");
        return address;
    }

    public static List<AnwPairedDevice> pairedDevices(Context context) throws IOException {
        Object service = service(context, ACTION_BT, IFACE_BT);
        if (service == null) throw new IOException("车机蓝牙服务未响应。");
        final CountDownLatch answer = new CountDownLatch(1);
        final AtomicReference<List<AnwPairedDevice>> result = new AtomicReference<List<AnwPairedDevice>>();
        BluetoothCallback callback = new BluetoothCallback() {
            void onPairedDevices(String[] addresses, String[] names) {
                Map<String, AnwPairedDevice> devices = new LinkedHashMap<String, AnwPairedDevice>();
                if (addresses != null) {
                    for (int i = 0; i < addresses.length; i++) {
                        String name = names != null && i < names.length ? names[i] : null;
                        Ss11Bluetooth.add(devices, addresses[i], name);
                    }
                }
                result.set(new ArrayList<AnwPairedDevice>(devices.values()));
                answer.countDown();
            }
        };
        Object proxy = callback.proxy(loader(context), CB_BT);
        if (!Boolean.TRUE.equals(invoke(service, "registerBtCallback", new Object[]{proxy}))) {
            throw new IOException("车机蓝牙服务拒绝读取配对列表。");
        }
        try {
            if (!Boolean.TRUE.equals(invoke(service, "reqBtPairedDevices"))) {
                throw new IOException("车机蓝牙服务拒绝了配对列表请求。");
            }
            if (!answer.await(SPEAK_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new IOException("车机蓝牙服务未返回配对列表。");
            }
            List<AnwPairedDevice> devices = result.get();
            return devices == null ? new ArrayList<AnwPairedDevice>() : devices;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("已取消读取配对列表。", interrupted);
        } finally {
            try { invoke(service, "unregisterBtCallback", new Object[]{proxy}); } catch (IOException ignored) {}
        }
    }

    public static BlockingDuplexByteStream connect(Context context, String address,
            Function1 progress, Function0 cancel) throws Exception {
        Object service = service(context, ACTION_SPP, IFACE_SPP);
        if (service == null) throw new IOException("车机蓝牙 SPP 服务未响应。");
        SppCallback callback = new SppCallback(service, address);
        Object proxy = callback.proxy(loader(context), CB_SPP);
        if (progress != null) progress.invoke("正在通过车机蓝牙连接手机");
        if (!Boolean.TRUE.equals(invoke(service, "registerSppCallback", new Object[]{proxy}))) {
            throw new IOException("车机蓝牙服务拒绝注册 SPP 回调。");
        }
        boolean connected = false;
        try {
            if (Boolean.TRUE.equals(invoke(service, "isSppConnected", new Object[]{address}))) {
                throw new IOException("此手机已有车机蓝牙数据连接，请先断开该连接。");
            }
            if (!Boolean.TRUE.equals(invoke(service, "reqSppConnect", new Object[]{address}))) {
                throw new IOException("车机蓝牙服务拒绝了 SPP 连接请求。");
            }
            long deadline = SystemClock.elapsedRealtime() + SPEAK_TIMEOUT_MS;
            while (!Boolean.TRUE.equals(invoke(service, "isSppConnected", new Object[]{address}))) {
                if (cancel != null && Boolean.TRUE.equals(cancel.invoke())) {
                    throw new IOException("蓝牙连接已取消。");
                }
                if (SystemClock.elapsedRealtime() >= deadline) throw new IOException("车机蓝牙连接超时。");
                Thread.sleep(150);
            }
            connected = true;
            Log.i(TAG, "Goc SPP connected " + address);
            return callback.stream;
        } finally {
            if (!connected) {
                try { invoke(service, "unregisterSppCallback", new Object[]{proxy}); } catch (IOException ignored) {}
            }
        }
    }

    private static Object service(Context context, String action, String iface) throws IOException {
        synchronized (Ss11GocBt.class) {
            Object cached = ACTION_BT.equals(action) ? bluetooth : spp;
            if (cached != null) return cached;
            Object connected = bind(context, action, iface);
            if (ACTION_BT.equals(action)) bluetooth = connected; else spp = connected;
            return connected;
        }
    }

    private static Object bind(Context context, String action, final String iface) throws IOException {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<IBinder> binder = new AtomicReference<IBinder>();
        ServiceConnection connection = new ServiceConnection() {
            public void onServiceConnected(ComponentName name, IBinder service) {
                binder.set(service);
                latch.countDown();
            }

            public void onServiceDisconnected(ComponentName name) {}
        };
        Intent intent = new Intent(action);
        intent.setPackage(PKG);
        Context application = context.getApplicationContext();
        Context target = application == null ? context : application;
        if (!target.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            throw new IOException("无法连接车机蓝牙服务 " + action);
        }
        try {
            if (!latch.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw new IOException("连接车机蓝牙服务超时 " + action);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("连接车机蓝牙服务被中断。", interrupted);
        }
        IBinder service = binder.get();
        if (service == null) throw new IOException("车机蓝牙服务未返回接口 " + action);
        try {
            Class<?> stub = loader(target).loadClass(iface + "$Stub");
            return stub.getMethod("asInterface", IBinder.class).invoke(null, service);
        } catch (ClassNotFoundException error) {
            throw new IOException("车机蓝牙接口缺失：" + iface, error);
        } catch (ReflectiveOperationException error) {
            throw new IOException("车机蓝牙接口无法转换：" + iface, error);
        }
    }

    private static ClassLoader loader(Context context) throws IOException {
        synchronized (Ss11GocBt.class) {
            if (loader != null) return loader;
            try {
                loader = Class.forName(IFACE_SPP).getClassLoader();
                return loader;
            } catch (ClassNotFoundException ignored) {}
            Context application = context.getApplicationContext();
            String cache = (application == null ? context : application)
                    .getDir("goc-dex", Context.MODE_PRIVATE).getAbsolutePath();
            try {
                ClassLoader created = new dalvik.system.DexClassLoader(
                        APK, cache, null, Ss11GocBt.class.getClassLoader());
                Class.forName(IFACE_SPP, false, created);
                loader = created;
                return loader;
            } catch (Exception error) {
                throw new IOException("车机蓝牙接口库不可用。", error);
            }
        }
    }

    static Object invoke(Object target, String name, Object... args) throws IOException {
        Method[] methods = target.getClass().getMethods();
        for (Method method : methods) {
            if (!method.getName().equals(name) || method.getParameterTypes().length != args.length) continue;
            try {
                return method.invoke(target, args);
            } catch (IllegalAccessException error) {
                throw new IOException("车机蓝牙接口不可访问：" + name, error);
            } catch (java.lang.reflect.InvocationTargetException error) {
                throw new IOException("车机蓝牙接口调用失败：" + name, error.getCause());
            }
        }
        throw new IOException("车机蓝牙接口不存在：" + name);
    }

    /** Base class for the stack's callbacks; decodes the AIDL transactions itself. */
    private abstract static class GocCallback extends Binder {
        final Object proxy(ClassLoader loader, String iface) throws IOException {
            final Class<?> type;
            try {
                type = loader.loadClass(iface);
            } catch (ClassNotFoundException error) {
                throw new IOException("车机蓝牙回调接口缺失：" + iface, error);
            }
            return Proxy.newProxyInstance(loader, new Class<?>[]{type}, new InvocationHandler() {
                public Object invoke(Object instance, Method method, Object[] args) {
                    String name = method.getName();
                    if ("asBinder".equals(name)) return GocCallback.this;
                    if ("equals".equals(name)) return instance == args[0];
                    if ("hashCode".equals(name)) return System.identityHashCode(instance);
                    if ("toString".equals(name)) return "DiPlay Goc callback";
                    return null;
                }
            });
        }

        abstract String descriptor();

        abstract boolean dispatch(int code, Parcel data);

        @Override public boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            try {
                data.enforceInterface(descriptor());
            } catch (SecurityException error) {
                return false;
            }
            boolean handled;
            try {
                handled = dispatch(code, data);
            } catch (RuntimeException error) {
                Log.w(TAG, "Callback dispatch failed for " + descriptor() + "#" + code, error);
                handled = false;
            }
            try { reply.writeNoException(); } catch (RuntimeException ignored) {}
            return handled;
        }
    }

    private static class BluetoothCallback extends GocCallback {
        String descriptor() { return CB_BT; }

        void onPairedDevices(String[] addresses, String[] names) {}

        boolean dispatch(int code, Parcel data) {
            if (code == 6) {
                data.readInt();
                String[] addresses = data.createStringArray();
                String[] names = data.createStringArray();
                data.createIntArray();
                data.createByteArray();
                onPairedDevices(addresses, names);
                return true;
            }
            return code == 1;
        }
    }

    private static class SppCallback extends GocCallback {
        private final Object service;
        private final String address;
        final CallbackDuplexByteStream stream;

        SppCallback(final Object service, final String address) {
            this.service = service;
            this.address = address;
            this.stream = new CallbackDuplexByteStream(new Function3<byte[], Integer, Integer, Integer>() {
                public Integer invoke(byte[] bytes, Integer offset, Integer length) {
                    try {
                        int count = Math.min(length, 1024);
                        byte[] packet = new byte[count];
                        System.arraycopy(bytes, offset, packet, 0, count);
                        Ss11GocBt.invoke(service, "reqSppSendData", new Object[]{address, packet});
                        return count;
                    } catch (IOException error) {
                        throw new IllegalStateException(error);
                    }
                }
            }, new Function0<Object>() {
                public Object invoke() {
                    try { Ss11GocBt.invoke(service, "reqSppDisconnect", new Object[]{address}); }
                    catch (IOException error) { Log.w(TAG, "Closing Goc SPP session", error); }
                    return null;
                }
            }, 1024, 262144);
        }

        String descriptor() { return CB_SPP; }

        boolean dispatch(int code, Parcel data) {
            if (code == 5) {
                String source = data.readString();
                byte[] payload = data.createByteArray();
                if (matches(source) && payload != null) stream.onBytes(payload);
                return true;
            }
            if (code == 3) {
                String source = data.readString();
                int error = data.readInt();
                if (matches(source)) stream.onFailure(new IOException("车机蓝牙连接报错：" + error));
                return true;
            }
            return code == 1 || code == 2;
        }

        private boolean matches(String source) {
            return source == null || address.equalsIgnoreCase(source);
        }
    }
}
