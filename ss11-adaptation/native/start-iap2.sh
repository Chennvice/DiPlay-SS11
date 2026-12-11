#!/system/bin/sh

PATH=/system/bin:/system/xbin:/sbin
export PATH
umask 077

root=/data/local/ss11-iap2
app=/data/data/com.shihab.diplay.repair1
worker=
tag=ss11-iap2-start

[ "$(busybox id -u)" = 0 ] || exit 1
[ "$(getprop ro.product.device)" = g0009h ] || exit 1
[ "$(getprop ro.hardware)" = mt6735 ] || exit 1

if [ "$#" -eq 0 ]; then
    exec busybox flock -n -x "$root/supervisor.lock" /system/bin/sh "$0" supervise
fi
[ "$#" -eq 1 ] && [ "$1" = supervise ] || exit 2

cleanup() {
    trap '' HUP INT TERM
    if [ -n "$worker" ]; then
        kill -TERM "$worker" 2>/dev/null
        remaining=20
        while [ "$remaining" -gt 0 ] && kill -0 "$worker" 2>/dev/null; do
            busybox usleep 100000
            remaining=$((remaining - 1))
        done
        if kill -0 "$worker" 2>/dev/null; then
            kill -KILL "$worker" 2>/dev/null
        fi
        wait "$worker" 2>/dev/null
        worker=
    fi
    /system/bin/sh "$root/lease.sh" restore
    rm -f "$root/supervisor.pid"
}
trap 'cleanup' EXIT
trap 'exit 0' HUP INT TERM

busybox printf '%s\n' "$$" > "$root/supervisor.pid" || exit 1
remaining=90
while [ "$(getprop sys.boot_completed)" != 1 ]; do
    [ "$remaining" -gt 0 ] && [ ! -e "$root/disabled" ] || exit 0
    sleep 2
    remaining=$((remaining - 1))
done

valid_address() {
    [ "${#1}" -eq 17 ] &&
        busybox printf '%s\n' "$1" | busybox grep -Eiq '^([0-9a-f]{2}:){5}[0-9a-f]{2}$'
}

while [ ! -e "$root/disabled" ]; do
    # Only the launcher holding the lock can reconcile a stale lease. Wait
    # for native exit before restoring so the Bluetooth descriptor is closed.
    if ! /system/bin/sh "$root/lease.sh" restore; then
        sleep 2
        continue
    fi
    phone=$(cat "$root/phone-address") || exit 1
    local_address=$(cat "$root/local-address") || exit 1
    if ! valid_address "$phone" || ! valid_address "$local_address"; then
        log -t "$tag" "Invalid Bluetooth address configuration"
        exit 1
    fi
    app_uid=$(busybox stat -c %u "$app") || exit 1
    case "$app_uid" in
        ''|*[!0-9]*) exit 1 ;;
    esac
    [ "$app_uid" -ge 10000 ] && [ "$app_uid" -le 65535 ] || exit 1
    [ -x "$root/iap2-relay" ] || exit 1

    "$root/iap2-relay" "$phone" "$local_address" relay "$app_uid" \
        </dev/null >"$root/relay.log" 2>&1 &
    worker=$!
    wait "$worker"
    status=$?
    worker=
    /system/bin/sh "$root/lease.sh" restore
    busybox mv -f "$root/relay.log" "$root/last-relay.log"
    log -t "$tag" "Native relay exited with status $status"
    sleep 1
done
