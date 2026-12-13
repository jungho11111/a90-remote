# A90 리모컨 (A90Remote)

갤럭시 A90(안드로이드 11/12, 2400×1080) 20대를 **폰→폰으로 직접 원격 조작**하기 위해 만든 앱입니다.
OSLink처럼 중계 서버를 거치지 않고, 같은 와이파이 또는 **Tailscale**로 붙어서 화면을 주고받습니다.

핵심은 **회전 대응**입니다. 세로 홈 화면에서 캡처를 시작한 뒤 가로 게임(일랜시아 모바일 등)을 켜면
보통 화면이 작아지거나 늘어나는데, 이 앱은 **화면 방향이 바뀔 때마다 캡처 크기를 현재 방향의 실제 비율로
다시 잡습니다.** 그래서 가로 게임도, 세로 홈 화면도 항상 선명합니다.

---

## 1. 무엇이 들어 있나

| 구분 | 내용 |
| --- | --- |
| 송출(공기계) | MediaProjection 화면 캡처 → JPEG(75) → WebSocket 전송, 720p(긴 변 1280) / 540p(960) |
| 방향 대응 | `DisplayManager.DisplayListener` + 0.7초 감시로 회전/크기 변화 감지 → ImageReader·VirtualDisplay 재생성 |
| 원격 터치 | 접근성 서비스(`A90 Remote Control`)가 정규화 좌표(0~1)를 실제 화면 좌표로 바꿔 `dispatchGesture` |
| 서버 | WebSocket 8765, 선택형 4자리 PIN |
| 보기(내 폰) | 기기 목록 저장, 전체화면 뷰어, 탭·드래그(스와이프), 뒤로/홈/최근/화질/끊기 툴바 |

- 패키지: `com.jjanggyu.a90remote`
- minSdk 26 / targetSdk 34 / compileSdk 34
- 라이브러리: AndroidX core-ktx, appcompat, material, recyclerview + `org.java-websocket:Java-WebSocket:1.5.6`

---

## 2. 설치

### 이미 빌드된 APK (가장 빠름)

```
A90Remote-debug.apk      (워크스페이스 downloads/ 안에도 있음)
```

폰으로 옮겨서 설치하세요. (출처를 알 수 없는 앱 설치 허용 필요)

> 이 APK는 **디버그 서명**입니다. 나중에 GitHub Actions가 만든 APK로 바꿔 설치하면 서명이 달라
> `앱이 설치되지 않았습니다`가 뜹니다. 그때는 기존 앱을 지우고 설치하거나,
> 계속 이 APK로만 업데이트하세요. 20대에 같은 파일을 쓰면 서로 서명이 같아 문제 없습니다.

### 20대에 한 번에 설치 (ADB)

```bash
./tools/setup-adb.sh A90Remote-debug.apk
```

USB로 연결된 폰 전부에 설치 + 접근성 켜기 + 배터리 예외까지 자동으로 합니다.

### GitHub Actions로 매번 새로 빌드

이 폴더를 그대로 GitHub 저장소에 올리면 `.github/workflows/build-apk.yml`이
푸시할 때마다 APK를 만들어 `latest` 릴리스에 올립니다. 폰에서는 이 주소만 누르면 됩니다.

```
https://github.com/<계정>/<저장소>/releases/latest/download/A90Remote.apk
```

### 로컬 빌드

```bash
# JDK 17 + Android SDK 34 필요
./gradlew assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

---

## 3. 공기계(송출) 세팅 — 폰마다 3단계

1. 앱 실행 → **공기계** 탭 → **접근성 설정 열기** → 목록에서 **A90 Remote Control** 켜기
   (켜지면 앱 화면에 `켜짐`으로 표시됩니다)
2. **화면 공유 시작** → "화면 녹화/캐스팅 허용" 팝업에서 **지금 시작** (또는 허용)
3. 표시된 **Tailscale IP(100.x.x.x)** 또는 **Wi-Fi IP(192.168.x.x)** 를 메모

> 화면을 끄거나 게임을 백그라운드로 보내면 캡처가 멈추거나 흐려집니다.
> 게임 화면을 띄운 채로 두고, `배터리 최적화`에서 이 앱을 **제한 없음**으로 풀어 두세요.

### 20대를 한 번에 세팅하는 팁 (ADB)

USB 디버깅을 켠 상태에서 PC에 꽂고:

```bash
# 설치
adb install -r A90Remote-debug.apk

# 접근성 서비스 바로 켜기 (앱 화면에서 켤 필요 없음)
adb shell settings put secure enabled_accessibility_services \
  com.jjanggyu.a90remote/com.jjanggyu.a90remote.host.RemoteAccessibilityService
adb shell settings put secure accessibility_enabled 1

# 배터리 최적화 예외
adb shell cmd deviceidle whitelist +com.jjanggyu.a90remote
```

여러 대를 동시에 하려면 `adb devices`로 시리얼을 확인한 뒤 `adb -s <시리얼> ...`로 실행하면 됩니다.
(화면 공유 허용 팝업은 보안상 폰마다 한 번씩 직접 눌러야 합니다.)

---

## 4. 내 폰(보기)에서 접속

1. **내 폰** 탭 → **기기 추가**
2. 이름(`1번` 등), IP(`100.x.x.x`), 포트(`8765`), PIN(공기계에서 PIN을 켠 경우만) 입력
3. 기기를 누르면 전체화면으로 연결

| 조작 | 동작 |
| --- | --- |
| 화면 한 번 누르기 | 그 위치 탭 |
| 누른 채 끌기 | 스와이프(드래그) |
| 오른쪽 위 `뒤로/홈/최근` | 폰의 뒤로/홈/최근 버튼 |
| `720p ↔ 540p` | 송출 화질 전환 (모든 연결에 적용) |
| `✕` | 연결 끊고 나가기 |
| 왼쪽 위 상태줄 누르기 | 끊겼을 때 즉시 재연결 |

가로 게임이 나오면 보는 폰도 자동으로 가로로 돌아가 화면을 꽉 채웁니다.

---

## 5. 화질·대역폭 계산 (20대 운영할 때 중요)

- 720p(1280×576) JPEG 75 ≈ **프레임당 60~150KB**, 초당 15프레임 → **약 1~2MB/s (8~16Mbps) / 1대**
- 540p는 그 절반 정도
- 공유기 1대에 20대를 모두 **송출**하면 20~40MB/s가 필요해 일반 공유기(100Mbps~1Gbps)로는 버팁니다.
  → **작업 중인 몇 대만** 송출하거나, 화질을 540p로 낮추세요.
- 보는 폰이 하나도 연결되어 있지 않으면 인코딩을 자동으로 멈춰 CPU·배터리를 아낍니다.
- Tailscale은 기기당 1대씩 로그인되어 있어야 하며, 같은 계정에 최대 100대까지 붙습니다.
  같은 공유기 안이면 Tailscale 없이 Wi-Fi IP로도 됩니다(더 빠름).

---

## 6. 프로토콜 (직접 만질 때 참고)

WebSocket `ws://<IP>:8765`

**공기계 → 보는 폰**

- 바이너리: JPEG 한 장
- `{"type":"hello","port":8765}`
- `{"type":"auth","ok":true|false}`
- `{"type":"pong"}`

**보는 폰 → 공기계**

```json
{"type":"auth","pin":"1234"}
{"type":"tap","x":0.5,"y":0.5}
{"type":"swipe","x1":0.5,"y1":0.8,"x2":0.5,"y2":0.2,"ms":300}
{"type":"action","name":"back"}
{"type":"quality","value":"720p"}
{"type":"ping"}
```

좌표는 화면 기준 0~1 정규화 값입니다.

---

## 7. 알려진 한계

- **소리는 전송하지 않습니다** (화면 + 터치만).
- **두 손가락 동시 터치(핀치·멀티터치)는 아직 없습니다.** 한 손가락 탭·드래그만 됩니다.
  (일랜시아처럼 클릭 이동 위주 게임에는 충분합니다)
- 캡처를 막는 앱(`FLAG_SECURE`, 일부 금융·DRM 앱)은 검은 화면으로 나옵니다.
- 접근성 서비스가 꺼져 있으면 화면은 보이지만 **터치가 전달되지 않습니다.** 상태줄에 ⚠ 안내가 뜹니다.
- 안드로이드 14 이상 공기계에서는 OS 정책상 가상 디스플레이 재생성 대신 `resize + setSurface` 경로를 씁니다.
  (A90은 11/12라 재생성 경로를 씁니다)
- PIN은 4자리 숫자이고, 켜 두면 접속 후 10초 안에 인증하지 않은 연결은 끊깁니다.

---

## 8. 파일 구조

```
a90-remote/
├─ settings.gradle.kts, build.gradle.kts, gradle.properties
├─ gradlew, gradlew.bat, gradle/wrapper/...
├─ .github/workflows/build-apk.yml
└─ app/
   ├─ build.gradle.kts, proguard-rules.pro
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ java/com/jjanggyu/a90remote/
      │  ├─ MainActivity.kt
      │  ├─ host/
      │  │  ├─ HostPrefs.kt, HostState.kt, NetUtils.kt, HostScreen.kt
      │  │  ├─ ScreenCapture.kt        (회전 대응 캡처)
      │  │  ├─ RemoteServer.kt         (WebSocket 서버 + PIN)
      │  │  ├─ ScreenShareService.kt   (포그라운드 서비스)
      │  │  └─ RemoteAccessibilityService.kt
      │  └─ viewer/
      │     ├─ Device.kt, DeviceAdapter.kt, ViewerScreen.kt
      │     ├─ FrameView.kt            (비율 유지 표시 + 좌표 변환)
      │     ├─ RemoteClient.kt
      │     └─ RemoteViewActivity.kt
      └─ res/ (레이아웃·문자열·아이콘·접근성 설정)
```
