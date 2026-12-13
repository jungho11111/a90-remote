#!/usr/bin/env bash
# 연결된 모든 폰(USB 디버깅 켜진 공기계)에 한 번에 설치 + 접근성 켜기 + 배터리 예외
#
# 사용법:
#   ./tools/setup-adb.sh A90Remote-debug.apk
#
# 준비: PC에 adb(platform-tools)가 있고, 폰마다 "USB 디버깅"이 켜져 있어야 합니다.

set -u

APK="${1:-A90Remote-debug.apk}"
PKG="com.jjanggyu.a90remote"
SVC="$PKG/$PKG.host.RemoteAccessibilityService"

if ! command -v adb >/dev/null 2>&1; then
  echo "adb가 없습니다. platform-tools를 설치하세요."
  exit 1
fi

if [ ! -f "$APK" ]; then
  echo "APK 파일이 없습니다: $APK"
  exit 1
fi

COUNT=0
for SERIAL in $(adb devices | awk 'NR>1 && $2=="device" {print $1}'); do
  COUNT=$((COUNT + 1))
  echo "== $SERIAL"

  if ! adb -s "$SERIAL" install -r "$APK"; then
    echo "   설치 실패 (서명이 다르면 먼저 adb uninstall이 필요합니다)"
    continue
  fi

  adb -s "$SERIAL" shell settings put secure enabled_accessibility_services "$SVC"
  adb -s "$SERIAL" shell settings put secure accessibility_enabled 1
  adb -s "$SERIAL" shell cmd deviceidle whitelist "+$PKG" >/dev/null 2>&1

  if adb -s "$SERIAL" shell dumpsys deviceidle whitelist | grep -q "$PKG"; then
    echo "   접근성 + 배터리 예외 설정 완료"
  else
    echo "   접근성은 설정됨, 배터리 예외는 직접 확인 필요"
  fi

  echo "   → 폰에서 앱 실행 후 '화면 공유 시작'만 직접 눌러 주세요 (보안 팝업)"
done

if [ "$COUNT" -eq 0 ]; then
  echo "연결된 기기가 없습니다. adb devices로 확인하세요."
fi
