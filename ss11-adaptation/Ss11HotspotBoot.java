import android.os.IBinder;
import android.os.SystemClock;
import android.net.wifi.WifiConfiguration;
import java.lang.reflect.Method;

public final class Ss11HotspotBoot {
    private static final int AP_ENABLING = 12;
    private static final int AP_ENABLED = 13;
    private static final int AP_FAILED = 14;

    public static void main(String[] args) throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "wifi");
        if (binder == null) throw new IllegalStateException("Wi-Fi service unavailable");
        Class<?> api = Class.forName("android.net.wifi.IWifiManager");
        Object wifi = Class.forName("android.net.wifi.IWifiManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Method getState = api.getMethod("getWifiApEnabledState");
        int state = (Integer) getState.invoke(wifi);
        if (args.length == 1 && "--status".equals(args[0])) {
            System.out.println("SoftAP state=" + state);
            return;
        }
        if (state == AP_ENABLED) {
            System.out.println("Factory hotspot already enabled");
            return;
        }
        if (state != AP_ENABLING) {
            Method setEnabled = api.getMethod("setWifiApEnabled", WifiConfiguration.class, Boolean.TYPE);
            Object accepted = setEnabled.invoke(wifi, null, true);
            if (Boolean.FALSE.equals(accepted)) throw new IllegalStateException("Wi-Fi service rejected hotspot request");
        }
        long deadline = SystemClock.elapsedRealtime() + 20000;
        do {
            SystemClock.sleep(500);
            state = (Integer) getState.invoke(wifi);
            if (state == AP_ENABLED) {
                System.out.println("Factory hotspot enabled using its saved configuration");
                return;
            }
            if (state == AP_FAILED) throw new IllegalStateException("Wi-Fi service reported hotspot failure");
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new IllegalStateException("Timed out waiting for hotspot, state=" + state);
    }
}
