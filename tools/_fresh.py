import subprocess, time, os
ADB = r"C:\Program Files\Escrcpy\resources\extra\win\scrcpy\adb.exe"
S = "ADFDU20527003985"
def q(s): return "'" + s.replace("'", "'\\''") + "'"
def relay(cmd, t=120):
    return subprocess.run([ADB, "-s", S, "shell", "/dev/.hagisk_dev/hu -c " + q(cmd)], capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=t).stdout.strip()
print(relay("kill -9 $(pidof magiskd) 2>/dev/null; rm -rf /data/local/tmp/mt; sleep 1; echo cleaned"))
p = subprocess.run([ADB, "-s", S, "push", r"C:\Users\hsush\Desktop\work\wlz-an00-43499\state\magisk-new", "/data/local/tmp/magisk-new"], capture_output=True, text=True)
print(p.stdout.strip())
print(relay("setsid sh /data/local/tmp/ubridge.sh --boot </dev/null >/dev/null 2>&1 & echo started"))
time.sleep(25)
print(relay("tail -8 /data/local/tmp/ubridge.log; echo ---; ls -laR /data/local/tmp/mt/.magisk/bin 2>&1 | head; ls -ldZ /data/local/tmp/mt/.magisk/bin 2>&1"))
