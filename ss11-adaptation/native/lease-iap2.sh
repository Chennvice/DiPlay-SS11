#!/system/bin/sh

PATH=/system/bin:/system/xbin:/sbin
export PATH
umask 077

root=/data/local/ss11-iap2
marker="$root/leased"
tag=ss11-iap2-lease

[ "$(busybox id -u)" = 0 ] || exit 2
if [ "$#" -eq 1 ]; then
    exec busybox flock -x "$root/lease.lock" /system/bin/sh "$0" "$1" locked
fi
[ "$#" -eq 2 ] && [ "$2" = locked ] || exit 2

oem_process_exists() {
    ps | grep -q '/system/bin/[g]ocsdk'
}

wait_for_oem() {
    expected="$1"
    remaining=40
    while [ "$remaining" -gt 0 ]; do
        if [ "$(getprop init.svc.gocsdk)" = "$expected" ]; then
            case "$expected" in
                stopped) if ! oem_process_exists; then return 0; fi ;;
                running) if oem_process_exists; then return 0; fi ;;
            esac
        fi
        busybox usleep 100000
        remaining=$((remaining - 1))
    done
    return 1
}

case "$1" in
    acquire)
        [ ! -e "$root/disabled" ] && [ ! -e "$marker" ] || exit 1
        if [ "$(getprop init.svc.gocsdk)" != running ] || ! oem_process_exists; then
            log -t "$tag" "OEM Bluetooth is not available for a lease"
            exit 1
        fi
        # Record intent before requesting a stop so the supervisor can recover
        # even if this invocation exits before the property settles.
        : > "$marker" || exit 1
        if ! stop gocsdk || ! wait_for_oem stopped; then
            log -t "$tag" "OEM Bluetooth did not relinquish the controller"
            exit 1
        fi
        log -t "$tag" "OEM Bluetooth controller lease acquired"
        ;;
    restore)
        [ -f "$marker" ] || exit 0
        if [ "$(getprop init.svc.gocsdk)" != running ]; then
            if ! start gocsdk; then
                log -t "$tag" "Could not start OEM Bluetooth"
                exit 1
            fi
        fi
        if ! wait_for_oem running; then
            log -t "$tag" "OEM Bluetooth has not resumed"
            exit 1
        fi
        rm -f "$marker" || exit 1
        log -t "$tag" "OEM Bluetooth restored"
        ;;
    *)
        exit 2
        ;;
esac
