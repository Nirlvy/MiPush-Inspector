#!/usr/bin/env bash
# Run on a disposable, root-capable Android emulator. Fixtures belong to the inspector itself.
set -euo pipefail
apk=${1:?Pass the debug APK path}
pkg=dev.nirlvy.mipush
adb root
adb wait-for-device
adb install -r "$apk"
adb logcat -c
adb shell am start -W -n "$pkg/.MainActivity" | grep -F 'Status: ok'
# Wait for auto-scan inventory to render rows (which initializes ProbeProtocol on Android ICU).
sleep 3
pid=$(adb shell pidof "$pkg" | tr -d '\r')
[[ $pid =~ ^[0-9]+$ ]]
crash_log=$(adb logcat -d -s AndroidRuntime:E | tr -d '\r')
[[ $crash_log != *"$pkg"* ]]
uid=$(adb shell run-as "$pkg" id -u | tr -d '\r')
installed=$(adb shell pm path "$pkg" | tr -d '\r' | sed -n 's/^package://p' | head -1)
[[ $uid =~ ^[0-9]+$ && $installed == /data/app/*/base.apk ]]
prefs=shared_prefs/mipush.xml
app_shell() { adb shell "run-as $pkg sh -c '$1'"; }
check() {
    local actual expected mtime
    local target_pkg=${2:-$pkg} target_uid=${3:-$uid}
    actual=$(printf '%s\t%s\tCE\n' "$target_pkg" "$target_uid" |
        adb shell -T "CLASSPATH='$installed' exec app_process /system/bin dev.nirlvy.mipush.RootProbe" |
        tr -d '\r')
    expected=$(printf 'READY\n%s\t%s' "$target_pkg" "$1")
    if [[ $1 == VALID || $1 == INVALID || $1 == UNSPECIFIED ]]; then
        mtime=$(app_shell "stat -c %Y $prefs" | tr -d '\r')
        [[ $mtime =~ ^[0-9]+$ && $mtime -gt 0 ]]
        expected+=$(printf '\t%s' "$((mtime * 1000))")
    fi
    if [[ $actual != "$expected" ]]; then
        echo "Unexpected helper response for $1" >&2
        exit 1
    fi
}
check_clear() {
    local actual expected
    local target_pkg=${3:-$pkg} target_uid=${4:-$uid}
    actual=$(printf '%s\t%s\tCE\n' "$target_pkg" "$target_uid" |
        adb shell -T "CLASSPATH='$installed' exec app_process /system/bin dev.nirlvy.mipush.RootProbe clear" |
        tr -d '\r')
    expected=$(printf 'READY\n%s\t%s\t%s' "$target_pkg" "$1" "$2")
    if [[ $actual != "$expected" ]]; then
        echo "Unexpected clear helper response for $1" >&2
        exit 1
    fi
}
check DIRECTORY_MISSING dev.nirlvy.mipush.uninstalled "$uid"
check OWNER_MISMATCH "$pkg" "$((uid + 1))"
# Verify a second installed UID on plain AOSP without creating any private data for it.
other=com.android.settings
other_uid=$(adb shell pm list packages -U "$other" | tr -d '\r' | sed -n 's/^package:com\.android\.settings uid:\([0-9]*\)$/\1/p')
[[ $other_uid =~ ^[0-9]+$ && $other_uid != "$uid" ]]
check MISSING "$other" "$other_uid"
app_shell 'mkdir -p shared_prefs'
check MISSING
app_shell ": > $prefs"
check EMPTY_FILE
printf '%s' '<map><string name="regId">fixture</string><boolean name="valid" value="true"/><string name="hybrid_app_info">{&quot;app&quot;:&quot;demo&quot;}&#10;</string><string name="a&amp;b">ok</string></map>' |
    adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check VALID
printf '%s' '<map><string name="regId">fixture</string><string name="&custom;"/></map>' |
    adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check FORMAT
printf '%s' '<map><string name="regId">fixture</string><string name="&#0;"/></map>' |
    adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check FORMAT
printf '%s' '<map><string name="regId">fixture</string><string name="appToken">private-fixture</string><boolean name="valid" value="false"/></map>' |
    adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check INVALID
app_shell "mv $prefs $prefs.bak"
check BACKUP
app_shell "mv $prefs.bak $prefs"
check INVALID
app_shell "mv $prefs shared_prefs/original && ln -s original $prefs"
check UNSAFE_TYPE
app_shell "rm $prefs"
printf '%s' '<map>' | adb shell -T "run-as $pkg sh -c 'cat > $prefs'"
check FORMAT
app_shell "rm $prefs shared_prefs/original"
check MISSING

# Clear mode stays inside this synthetic fixture.
sentinel=shared_prefs/mipush_extra.xml
app_shell "printf fixture > $prefs && cp $prefs $prefs.bak && printf keep-me > $sentinel"
check_clear OWNER_MISMATCH 0 "$pkg" "$((uid + 1))"
check_clear CLEARED 2
app_shell "test ! -e $prefs && test ! -e $prefs.bak"
[[ $(app_shell "cat $sentinel" | tr -d '\r') == keep-me ]]
check_clear ALREADY_ABSENT 0

# A bad second candidate must leave the first file intact.
app_shell "printf fixture > $prefs && ln -s mipush_extra.xml $prefs.bak"
check_clear UNSAFE_TYPE 0
[[ $(app_shell "cat $prefs" | tr -d '\r') == fixture ]]
app_shell "test -L $prefs.bak"
check_clear FORBIDDEN 0 com.xiaomi.xmsf
app_shell "rm $prefs $prefs.bak $sentinel"

# An empty directory at a candidate path must be rejected and left intact.
app_shell "mkdir $prefs"
check_clear UNSAFE_TYPE 0
app_shell "test -d $prefs && rmdir $prefs"
