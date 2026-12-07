#!/usr/bin/env bash
# Run on a disposable, root-capable Android emulator. Fixtures belong to the inspector itself.
set -euo pipefail
apk=${1:?Pass the debug APK path}
pkg=dev.nirlvy.mipush
adb root
adb wait-for-device
adb install -r "$apk"
adb shell am start -W -n "$pkg/.MainActivity" | grep -F 'Status: ok'
uid=$(adb shell run-as "$pkg" id -u | tr -d '\r')
installed=$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package://p' | head -1)
[[ $uid =~ ^[0-9]+$ && $installed == /data/app/*/base.apk ]]
prefs=shared_prefs/mipush.xml
app_shell() { adb shell "run-as $pkg sh -c '$1'"; }
check() {
    local actual expected
    actual=$(printf '%s\t%s\tCE\n' "$pkg" "$uid" |
        adb shell -T "CLASSPATH='$installed' exec app_process /system/bin dev.nirlvy.mipush.RootProbe" |
        tr -d '\r')
    expected=$(printf 'READY\n%s\t%s' "$pkg" "$1")
    if [[ $actual != "$expected" ]]; then
        echo "Unexpected helper response for $1" >&2
        exit 1
    fi
}
app_shell 'mkdir -p shared_prefs'
check MISSING
printf '%s' '<map><string name="regId">fixture</string><string name="appToken">private-fixture</string><boolean name="valid" value="false"/></map>' |
    adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check INVALID
app_shell "mv $prefs $prefs.bak"
check BACKUP
app_shell "mv $prefs.bak $prefs"
check INVALID
app_shell "mv $prefs shared_prefs/original && ln -s original $prefs"
check ACCESS
app_shell "rm $prefs"
printf '%s' '<map>' | adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check FORMAT
app_shell "rm $prefs shared_prefs/original"
check MISSING
