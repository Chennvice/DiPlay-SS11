package com.shilapi.xcertplay.transport;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.provider.Settings;
import android.widget.Toast;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class Ss11BluetoothSettings {
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();

    private Ss11BluetoothSettings() {}

    public static void show(final Activity activity) {
        show(activity, "蓝牙设备", false);
    }

    public static boolean showIfTransportUnavailable(Activity activity, Throwable error) {
        if (!(error instanceof Ss11Bluetooth.TransportUnavailable)) return false;
        show(activity, "无线 CarPlay 暂不可用", true);
        return true;
    }

    public static void notifyTransportUnavailable(Activity activity, String message) {
        if (Ss11Bluetooth.isTransportUnavailableMessage(message)) {
            Toast.makeText(activity, message, Toast.LENGTH_LONG).show();
        }
    }

    private static void show(final Activity activity, String title, final boolean wirelessFailure) {
        final Context application = activity.getApplicationContext();
        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(title)
                .setMessage("正在读取原车配对列表…")
                .setNeutralButton("原车蓝牙设置", new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface ignored, int which) {
                        openFactorySettings(activity);
                    }
                })
                .setPositiveButton("关闭", null)
                .show();

        READER.execute(new Runnable() {
            public void run() {
                final String summary = readSummary(application, wirelessFailure);
                activity.runOnUiThread(new Runnable() {
                    public void run() {
                        if (!activity.isFinishing() && !activity.isDestroyed() && dialog.isShowing()) {
                            dialog.setMessage(summary);
                        }
                    }
                });
            }
        });
    }

    private static String readSummary(Context context, boolean wirelessFailure) {
        String transport;
        try {
            transport = Ss11Bluetooth.wirelessTransportAvailable(context)
                    ? "蓝牙传输接口可用。可在首页尝试 Wi-Fi 连接。"
                    : "车机未开放无线 CarPlay 所需的蓝牙传输接口。即使手机已配对，也可以继续使用 USB 连接。";
        } catch (IOException | RuntimeException error) {
            transport = "暂时无法确认无线 CarPlay 的蓝牙传输接口。";
        }

        StringBuilder summary = new StringBuilder();
        try {
            List<AnwPairedDevice> devices;
            try {
                devices = Ss11Bluetooth.readPairedDevices(context);
            } catch (IOException error) {
                devices = Ss11OpenBluetooth.pairedDevices(context);
            }
            if (devices.isEmpty()) {
                summary.append("车机返回的配对列表为空。");
            } else {
                summary.append("已配对设备");
                for (AnwPairedDevice device : devices) {
                    summary.append('\n').append(device.getName());
                }
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            summary.append("已取消读取配对列表。");
        } catch (IOException error) {
            summary.append(error.getMessage());
        } catch (RuntimeException error) {
            summary.append("暂时无法读取配对列表，可在原车蓝牙设置中查看。");
        }
        if (wirelessFailure) return transport + "\n\n" + summary;
        return summary.append("\n\n").append(transport).toString();
    }

    private static void openFactorySettings(Activity activity) {
        try {
            activity.startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        } catch (ActivityNotFoundException | SecurityException error) {
            Toast.makeText(activity, "请从车机设置打开蓝牙设备页面。", Toast.LENGTH_LONG).show();
        }
    }
}
