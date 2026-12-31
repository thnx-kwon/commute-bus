#!/bin/bash
PKG=com.kth.commutebus
say(){ echo "=== $*"; }
prefs(){ adb shell run-as $PKG cat shared_prefs/bus.xml | sed 's/&quot;/"/g'; }
shot(){ adb exec-out screencap -p > $1.png; python3 - "$1" <<'P'
import sys,base64,io
from PIL import Image
n=sys.argv[1]; im=Image.open(n+'.png').convert('RGB'); im=im.resize((400,int(im.height*400/im.width))); b=io.BytesIO(); im.save(b,'JPEG',quality=55)
s=base64.b64encode(b.getvalue()).decode()
for i in range(0,len(s),3000): print(f'@@{n}@@{s[i:i+3000]}')
P
}
curl -sL -o b6.apk https://github.com/thnx-kwon/commute-bus/releases/download/build-10/app-debug.apk; ls -l b6.apk
say install build-10; adb install b6.apk
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION ACTIVITY_RECOGNITION POST_NOTIFICATIONS; do adb shell pm grant $PKG android.permission.$p; done
adb shell dumpsys deviceidle whitelist +$PKG
adb shell settings put secure location_mode 3
adb shell svc wifi enable
NOW=$(adb shell date +%s | tr -d '\r')
hm(){ adb shell date -d @$1 +%H:%M | tr -d '\r'; }
START=$((NOW+240)); W1=$(hm $START); echo "now $(hm $NOW) window from $W1"
# 가짜 정류장(37.2,127.0)과 build-6 시절 설정 키(집 반경 등)를 그대로 둔 데이터
python3 - "$W1" "$NOW" <<'P'
import sys,json,html
w1,now=sys.argv[1],int(sys.argv[2])
st={"slots":["07:00","07:10","07:41","07:52","08:14","08:22","08:35","08:43","09:08"],"walk":5,"safe":0.1,"lag":0,"w1":w1,"w2":"23:59","weekdaysOnly":False,"requireVehicle":True,"radius":100,"homeRadius":70,"doorLag":2,"alarmOn":True,"alertBefore":3,"trackingOn":True,"ghToken":"","stopLat":37.2+45/111195,"stopLng":127.0,"homeLat":37.1,"homeLng":127.1}
day=now-now%86400
rides=[{"ts":(day-86400*d+8*3600+14*60)*1000,"slot":"08:14","src":"auto"} for d in range(1,6)]
for r in rides[:2]: r.update(lat=37.2,lng=127.0)
T=(day-86400+8*3600)  # 어제 08:00에 와이파이 끊김, 가짜 옛 기록
rides[0]={"ts":(T+603)*1000,"slot":"08:14","src":"auto","left":(T-120)*1000,"walk":8.15,"lat":37.2,"lng":127.0}
open('morning.jsonl','w').write(json.dumps({"wifiOff":T*1000,"arrive":369,"depart":603,"baro":[],"steps":[-100,-100,-99,-99,-25,-24,-24,-23,-23,-22,-21,4,5,111]+list(range(112,239)),"rssi":[]}))
q=lambda o: html.escape(json.dumps(o,separators=(',',':')))
open('bus.xml','w').write(f"<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n<string name=\"settings\">{q(st)}</string>\n<string name=\"rides\">{q(rides)}</string>\n</map>\n")
P
adb push bus.xml /data/local/tmp/bus.xml; adb shell chmod 644 /data/local/tmp/bus.xml
adb push morning.jsonl /data/local/tmp/; adb shell chmod 644 /data/local/tmp/morning.jsonl; adb shell run-as $PKG mkdir -p files; adb shell run-as $PKG cp /data/local/tmp/morning.jsonl files/morning.jsonl
adb shell run-as $PKG mkdir -p shared_prefs; adb shell run-as $PKG cp /data/local/tmp/bus.xml shared_prefs/bus.xml
adb shell am start -W -n $PKG/.MainActivity; sleep 4
say upgrade over build-10; adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell dumpsys package $PKG | grep versionCode
adb logcat -c
adb emu sensor set pressure 1000.0; adb shell am start -W -n $PKG/.MainActivity; sleep 8; shot top
say "old walk fixed? expect 6.57"; prefs | grep -o '"walk":[0-9.]*' | tail -2; prefs | grep walkFixed
adb shell cmd wifi status | head -5
say alarms; adb shell dumpsys alarm | grep -A3 "$PKG" | grep -E "RTC_WAKEUP|origWhen|MorningReceiver" | head -6
say background + screen off; adb shell input keyevent HOME; sleep 1; adb shell input keyevent SLEEP
while [ $(adb shell date +%s | tr -d '\r') -lt $((START-START%60+15)) ]; do sleep 3; done
say service started by alarm?; adb shell dumpsys activity services $PKG | grep -E "ServiceRecord|isForeground|types=|startForegroundCount" 
adb shell input keyevent WAKEUP; adb shell wm dismiss-keyguard; adb shell cmd statusbar expand-notifications; sleep 3; shot notif1; adb shell cmd statusbar collapse
prefs | grep -E "homeWifis|AndroidWifi|svcErr|t_"
fix(){ adb emu geo fix 127.0 $1 50 10 $2 >/dev/null; }
lat(){ python3 -c "print(37.2-($1)/111195)"; }
fix $(lat 200) 0; sleep 60
say elevator; T_LIFT=$(adb shell date +%s | tr -d '\r'); for i in $(seq 1 15); do adb emu sensor set pressure $(python3 -c "print(1000+0.45*$i)") >/dev/null; sleep 1.6; done
say wifi off; T_OFF=$(adb shell date +%s | tr -d '\r'); adb shell svc wifi disable; sleep 6; prefs | grep -E "wifiOff"
adb shell cmd statusbar expand-notifications; sleep 2; shot notif2; adb shell cmd statusbar collapse
say walk 200m; x=200; s0=$SECONDS
while [ $((SECONDS-s0)) -lt 125 ]; do d=$(python3 -c "print(max(0,200-1.6*$((SECONDS-s0))))"); fix $(lat $d) 3; sleep 2; done
T_ARR=$((T_OFF+0)); echo "expected arrive (<=25m) about $((109+8))s after wifi off + notif time"
say wait 60s; s0=$SECONDS; while [ $((SECONDS-s0)) -lt 60 ]; do fix $(lat 0) 0; sleep 2; done
T_DEP=$(adb shell date +%s | tr -d '\r'); echo "bus departs $T_DEP"
s0=$SECONDS; while [ $((SECONDS-s0)) -lt 50 ]; do d=$(python3 -c "print(-10*$((SECONDS-s0)))"); fix $(lat $d) 20; sleep 2; done
sleep 5
say result; echo "lift=$T_LIFT wifi_off=$T_OFF bus_depart=$T_DEP"; prefs
say morning log; adb shell run-as $PKG cat files/morning.jsonl | tail -1 | cut -c1-900
say service stopped?; adb shell dumpsys activity services $PKG | grep -E "ServiceRecord" || echo "stopped"
adb shell am start -W -n $PKG/.MainActivity; sleep 4; shot top2
for i in 1 2 3 4 5 6; do adb shell input swipe 500 1900 500 500 250; sleep 1; shot s$i; done
say crashes; adb logcat -d -b crash | tail -40; adb logcat -d | grep -E "AndroidRuntime|ForegroundServiceStart|SecurityException" | grep -i commute | head

