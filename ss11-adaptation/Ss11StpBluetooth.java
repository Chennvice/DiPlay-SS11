package com.shilapi.xcertplay.transport;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import kotlin.jvm.functions.Function0;

final class Ss11StpBluetooth implements BlockingDuplexByteStream {
    private static final LocalSocketAddress ENDPOINT = new LocalSocketAddress(
            "com.shihab.diplay.repair1.ss11-iap2", LocalSocketAddress.Namespace.ABSTRACT);
    private static final int ADDRESS_LENGTH = 17;
    private static final int CONNECT_TIMEOUT_MS = 20000;

    private final LocalSocket socket;
    private final InputStream input;
    private final OutputStream output;

    private Ss11StpBluetooth(LocalSocket socket) throws IOException {
        this.socket = socket;
        input = socket.getInputStream();
        output = socket.getOutputStream();
    }

    private static LocalSocket open() throws IOException {
        LocalSocket socket = new LocalSocket();
        try {
            socket.connect(ENDPOINT);
            if (socket.getPeerCredentials().getUid() != 0) {
                throw new IOException("车机蓝牙桥的进程身份无效。");
            }
            return socket;
        } catch (IOException error) {
            socket.close();
            throw error;
        }
    }

    static String localAddress() {
        try (LocalSocket socket = open()) {
            socket.setSoTimeout(750);
            socket.getOutputStream().write('I');
            byte[] address = new byte[ADDRESS_LENGTH];
            new DataInputStream(socket.getInputStream()).readFully(address);
            return Ss11Bluetooth.normalizeAddress(new String(address, StandardCharsets.US_ASCII));
        } catch (IOException error) {
            return null;
        }
    }

    static int hotspotChannel() {
        try (LocalSocket socket = open()) {
            socket.setSoTimeout(1200);
            socket.getOutputStream().write('W');
            int channel = socket.getInputStream().read();
            return channel > 0 && channel <= 196 ? channel : 0;
        } catch (IOException error) {
            return 0;
        }
    }

    static BlockingDuplexByteStream connect(String address, Function0 cancel) throws IOException {
        LocalSocket socket = open();
        boolean connected = false;
        try {
            Ss11StpBluetooth stream = new Ss11StpBluetooth(socket);
            stream.output.write('C');
            stream.output.write(address.getBytes(StandardCharsets.US_ASCII));
            long deadline = SystemClock.elapsedRealtime() + CONNECT_TIMEOUT_MS;
            while (SystemClock.elapsedRealtime() < deadline) {
                if (Thread.currentThread().isInterrupted()
                        || (cancel != null && Boolean.TRUE.equals(cancel.invoke()))) {
                    throw new IOException("蓝牙连接已取消。");
                }
                if (!stream.readable(200)) continue;
                if (stream.input.read() != 'A') {
                    throw new IOException("车机蓝牙桥未能打开 iPhone 的 iAP2 通道。");
                }
                connected = true;
                return stream;
            }
            throw new IOException("等待车机蓝牙桥建立 iAP2 通道超时。");
        } finally {
            if (!connected) socket.close();
        }
    }

    public void send(byte[] data) throws IOException {
        output.write(data);
    }

    private boolean readable(int timeoutMillis) throws IOException {
        StructPollfd poll = new StructPollfd();
        poll.fd = socket.getFileDescriptor();
        poll.events = (short) OsConstants.POLLIN;
        try {
            return Os.poll(new StructPollfd[]{poll}, timeoutMillis) > 0;
        } catch (ErrnoException error) {
            if (error.errno == OsConstants.EINTR) return false;
            throw new IOException("无法读取车机蓝牙通道。", error);
        }
    }

    public byte[] recv(int maxBytes, long timeoutMillis) throws IOException {
        if (!readable((int) Math.max(0L, Math.min(timeoutMillis, Integer.MAX_VALUE)))) return null;
        byte[] bytes = new byte[maxBytes];
        int count = input.read(bytes);
        if (count < 0) return new byte[0];
        return count == bytes.length ? bytes : Arrays.copyOf(bytes, count);
    }

    public void close() throws IOException {
        socket.close();
    }
}
