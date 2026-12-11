package com.shilapi.xcertplay.transport;

import android.content.Context;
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

/** Only queries the OEM's public OpenAPI pairing list. OpenAPI does not expose SPP. */
final class Ss11OpenBluetooth {
    private static final String API = "com.ecarx.sdk.bt.BtAPI";
    private static final String SETTINGS = "com.ecarx.sdk.bt.settings.IBtSettings";
    private static final String DEVICE = "com.ecarx.sdk.bt.common.IBtDevice";
    private static final String READY_CALLBACK = "com.ecarx.sdk.openapi.ECarXApiClient$Callback";
    private static final String SETTINGS_CALLBACK = "com.ecarx.sdk.bt.settings.IBtSettingsCallback";
    private static final long TIMEOUT_SECONDS = 3;
    private static final CountDownLatch FIRST_RESULT = new CountDownLatch(1);
    private static Object client;
    private static volatile boolean authorized;

    private Ss11OpenBluetooth() {}

    static List<AnwPairedDevice> pairedDevices(Context context) throws IOException, InterruptedException {
        Object api = client(context);
        if (!FIRST_RESULT.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw new IOException("等待原车蓝牙服务超时。");
        }
        if (!authorized) throw new IOException("原车蓝牙服务未向 GKUI Play 开放配对列表。");

        Object settings = Ss11Bluetooth.invoke(API, api, "getBtSettings");
        if (settings == null) throw new IOException("原车配对列表接口暂不可用。");
        Class<?> callbackType = loadClass(SETTINGS_CALLBACK);
        Class<?>[] parameter = {callbackType};
        final CountDownLatch answer = new CountDownLatch(1);
        final AtomicReference<List<?>> result = new AtomicReference<List<?>>();
        Object callback = proxy(callbackType, new InvocationHandler() {
            public Object invoke(Object proxy, Method method, Object[] args) {
                if ("onPairedDevicesChanged".equals(method.getName()) && args[0] instanceof List) {
                    if (result.compareAndSet(null, new ArrayList<Object>((List<?>) args[0]))) answer.countDown();
                }
                return null;
            }
        });
        if (!Boolean.TRUE.equals(Ss11Bluetooth.invoke(SETTINGS, settings, "registerBtCallback", parameter, callback))) {
            throw new IOException("原车蓝牙服务拒绝了配对列表回调。");
        }
        try {
            if (!Boolean.TRUE.equals(Ss11Bluetooth.invoke(SETTINGS, settings, "reqBtPairedDevicesAsync"))) {
                throw new IOException("原车蓝牙服务拒绝了配对列表请求。");
            }
            if (!answer.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw new IOException("原车蓝牙服务未返回配对列表。");
            }
            Map<String, AnwPairedDevice> devices = new LinkedHashMap<String, AnwPairedDevice>();
            for (Object device : result.get()) {
                if (device != null) {
                    Ss11Bluetooth.add(devices,
                            (String) Ss11Bluetooth.invoke(DEVICE, device, "getAddress"),
                            (String) Ss11Bluetooth.invoke(DEVICE, device, "getName"));
                }
            }
            return new ArrayList<AnwPairedDevice>(devices.values());
        } finally {
            try {
                Ss11Bluetooth.invoke(SETTINGS, settings, "unregisterBtCallback", parameter, callback);
            } catch (IOException error) {
                android.util.Log.w("DiPlay-SS11", "Unable to remove OpenAPI Bluetooth callback", error);
            }
        }
    }

    private static synchronized Object client(Context context) throws IOException {
        if (client != null) return client;
        Context application = context.getApplicationContext();
        if (application == null) throw new IOException("原车蓝牙服务需要应用上下文。");
        Class<?> callbackType = loadClass(READY_CALLBACK);
        Object api = Ss11Bluetooth.invoke(API, null, "get", new Class<?>[]{Context.class}, application);
        if (api == null) throw new IOException("当前固件未提供蓝牙 OpenAPI。");
        Object callback = proxy(callbackType, new InvocationHandler() {
            public Object invoke(Object proxy, Method method, Object[] args) {
                if ("onAPIReady".equals(method.getName())) {
                    authorized = Boolean.TRUE.equals(args[0]);
                    FIRST_RESULT.countDown();
                }
                return null;
            }
        });
        Ss11Bluetooth.invoke(API, api, "init", new Class<?>[]{Context.class, callbackType}, application, callback);
        client = api;
        return client;
    }

    private static Class<?> loadClass(String type) throws IOException {
        try {
            return Class.forName(type);
        } catch (ClassNotFoundException | LinkageError error) {
            throw new IOException("当前固件未提供蓝牙 OpenAPI。", error);
        }
    }

    private static Object proxy(Class<?> type, final InvocationHandler delegate) {
        return Proxy.newProxyInstance(Ss11OpenBluetooth.class.getClassLoader(), new Class<?>[]{type},
                new InvocationHandler() {
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        if (method.getDeclaringClass() == Object.class) {
                            if ("equals".equals(method.getName())) return proxy == args[0];
                            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                            return "GKUI Play Bluetooth callback";
                        }
                        return delegate.invoke(proxy, method, args);
                    }
                });
    }
}
