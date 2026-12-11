#!/system/bin/sh

[ "$(getprop ro.product.device)" = "g0009h" ] || exit 0
[ "$(getprop ro.hardware)" = "mt6735" ] || exit 0

remaining=90
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    [ "$remaining" -gt 0 ] || exit 1
    sleep 2
    remaining=$((remaining - 1))
done

export CLASSPATH=/data/local/ss11-hotspot/ss11-hotspot.jar
result=$(/system/bin/app_process /system/bin Ss11HotspotBoot "$@" 2>&1)
status=$?
if [ "$#" -eq 0 ]; then
    umask 027
    {
        printf 'boot_id=%s\n' "$(cat /proc/sys/kernel/random/boot_id)"
        printf 'time=%s\nstatus=%s\n' "$(date)" "$status"
        printf '%s\n' "$result"
    } > /data/local/ss11-hotspot/last-boot.log
fi
log -t ss11-hotspot-boot "$result"
echo "$result"
exit "$status"
