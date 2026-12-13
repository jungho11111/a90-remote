# A90 리모컨 (A90Remote) 2.0

갤럭시 A90(안드로이드 11/12, 1080×2400) 20대를 **폰→폰으로 직접 원격 조작**하기 위해 만든 앱입니다.
OSLink처럼 중계 서버를 거치지 않고, 같은 와이파이 또는 **Tailscale**로 붙어서 화면을 주고받습니다.

2.0부터는 JPEG 한 장씩 보내던 방식을 **하드웨어 H.264(MediaCodec) 60fps**로 바꿨습니다.
비트맵을 만들지 않고 GPU 표면에 바로 그려서 CPU를 거의 쓰지 않고, 대역폭도 1/5(720p 약 2.2Mbps)로 줄었습니다.

핵심은 **회전 대응**입니다. 세로 홈 화면에서 캡처를 시작한 뒤 가로 게임(일랜시아 모바일 등)을 켜면
보통 화면이 작아지거나 늘어나는데, 이 앱은 **화면 방향이 바뀔 때마다 인코더와 가상 디스플레이를
현재 방향의 실제 비율로 다시 잡습니다.** 그래서 가로 게임도, 세로 홈 화면도 항상 선명합니다.

---

## 1. 무엇이 들어 있나

| 구분 | 내용 |
| --- | --- |
| 송출(공기계) | MediaProjection → `MediaCodec` H.264(입력 Surface) → WebSocket, **60fps**, 720p(긴 변 1280·약 2.2Mbps) / 540p(960·약 1.2Mbps) |
| 방향 대응 | `DisplayManager.DisplayListener` + 250ms 감시 → 인코더·VirtualDisplay를 현재 방향 크기(16의 배수: 576×1280 / 1280×576)로 재생성 |
| 첫 화면 지연 없음 | SPS/PPS 설정 패킷(0x01)을 캐시해 두고, 새 폰이 붙으면 즉시 전송 + 인코더에 키프레임 요청 |
| 원격 터치 | 접근성 서비스(`A90 Remote Control`)가 정규화 좌표(0~1)를 실제 화면 좌표로 바꿔 `dispatchGesture` (touch_down/move/up 실시간, 20ms 간격) |
| 서버 | WebSocket 8765, 선택형 4자리 PIN |
| 보기(내 폰) | 저장 기기 목록(온라인 점), **바둑판 한눈에 보기(썸네일)**, 전체화면 60fps 뷰어, 탭·드래그, 뒤로/홈/최근/화질/끊기 |
| 편의 기능 | **◀ / ▶ 기기 전환**, **동기화(선택한 기기 한 번에 조작)**, **일괄 등록·복사**, 연결 시 공기계 화면 자동 켜기(3초) |

- 패키지: `com.jjanggyu.a90remote`
- minSdk 26 / targetSdk 34 / compileSdk 34
- 라이브러리: AndroidX core-ktx, appcompat, material, recyclerview + `org.java-websocket:Java-WebSocket:1.5.6`

---

## 2. 설치

### 이미 빌드된 APK (가장 빠름)

```
A90Remote.apk      (워크스페이스 downloads/ 안에도 있음)
```

폰으로 옮겨서 설치하세요. (출처를 알 수 없는 앱 설치 허용 필요)

> 이 APK는 **디버그 서명**입니다. 나중에 GitHub Actions가 만든 APK로 바꿔 설치하면 서명이 달라
> `앱이 설치되지 않았습니다`가 뜹니다. 그때는 기존 앱을 지우고 설치하거나,
> 계속 이 APK로만 업데이트하세요. 20대에 같은 파일을 쓰면 서로 서명이 같아 문제 없습니다.

### 20대에 한 번에 설치 (ADB)

```bash
./tools/setup-adb.sh A90Remote.apk
```

USB로 연결된 폰 전부에 설치 + 접근성 켜기 + 배터리 예외까지 자동으로 합니다.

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

> 화면을 끄거나 게임을 백그라운드로 보내면 송출이 멈춥니다.
> 게임 화면을 띄운 채로 두고, `배터리 최적화`에서 이 앱을 **제한 없음**으로 풀어 두세요.
> 그래도 화면이 꺼져 있으면, 보는 폰이 접속하는 순간 **3초만 자동으로 화면을 켭니다.**

### 20대를 한 번에 세팅하는 팁 (ADB)

```bash
# 설치
adb install -r A90Remote.apk

# 접근성 서비스 바로 켜기
adb shell settings put secure enabled_accessibility_services \
  com.jjanggyu.a90remote/com.jjanggyu.a90remote.host.RemoteAccessibilityService
adb shell settings put secure accessibility_enabled 1

# 배터리 최적화 예외
adb shell cmd deviceidle whitelist +com.jjanggyu.a90remote
```

화면 공유 허용 팝업은 보안상 폰마다 한 번씩 직접 눌러야 합니다.

---

## 4. 내 폰(보기)에서 접속

### 기기 등록

- **기기 추가**: 이름 / IP / 포트(8765) / PIN
- **일괄 등록·복사**: `1번 100.64.0.1` 처럼 한 줄에 한 대씩 붙여넣고 **등록** → 20대가 5초에 끝납니다.
  - 이름·포트는 생략 가능(포트 기본 8765), `폰A 100.64.0.5 1234` 처럼 4자리를 붙이면 PIN으로 들어갑니다.
  - **목록 복사**를 누르면 지금 목록이 `이름 IP:포트 PIN` 줄들로 복사되어 다른 폰에 그대로 붙여넣을 수 있습니다.

### 두 가지 보기

| 보기 | 내용 |
| --- | --- |
| 목록 보기 | 이름·주소·**온라인 점**(초록/빨강) · 4초 간격 확인 |
| 바둑판 보기 | 2열 카드 + **실시간 썸네일**(3초마다 갱신). 카드를 누르면 바로 60fps 전체화면 |

> 바둑판 썸네일은 **썸네일 전용 접속**이라 H.264 송출·디코더를 쓰지 않습니다(공기계는 접근성 `takeScreenshot`으로
> 480px JPEG 한 장만 만듭니다). 그래서 20대를 한 화면에 띄워도 휴대폰의 디코더 한도(6~8개)에 걸리지 않습니다.

### 전체화면 조작

| 조작 | 동작 |
| --- | --- |
| 화면 한 번 누르기 | 그 위치 탭 |
| 누른 채 끌기 | 스와이프(드래그) |
| `◀` / `▶` | 저장한 이전/다음 기기로 바로 전환(상태줄에 `2/20` 표시) |
| `뒤로/홈/최근` | 폰의 뒤로/홈/최근 버튼 |
| `720p ↔ 540p` | 송출 화질 전환 |
| `동기화 OFF` | 누르면 **동기화할 기기 선택** 창(체크·전체 선택) |
| `동기화 N대` | 켜진 상태. 보는 화면에서 하는 탭·드래그·뒤로/홈이 **N대에 동시에** 들어갑니다. 다시 누르면 끔 |
| `✕` | 연결 끊고 나가기 |
| 왼쪽 위 상태줄 누르기 | 끊겼을 때 즉시 재연결 |

가로 게임이 나오면 보는 폰도 자동으로 가로로 돌아가 화면을 꽉 채웁니다.

> 동기화는 **제어(터치)만** 보냅니다. 동기화된 기기들은 영상 모드를 끄고 붙어 있어서
> H.264 대역폭·디코더를 전혀 쓰지 않습니다. 그래서 20대를 한 화면에서 동시에 조작할 수 있습니다.

---

## 5. 화질·대역폭 (20대 운영할 때 중요)

- 720p H.264 **60fps ≈ 2.2Mbps**, 540p ≈ 1.2Mbps (한 대당)
- 20대를 **동시에 송출**해도 약 44Mbps → 일반 공유기(1Gbps)·Tailscale로 충분합니다.
- 예전 JPEG 방식은 한 대당 8~16Mbps였으니 **약 1/5**로 줄었습니다.
- 보는 폰이 하나도 없으면 가상 디스플레이 표면을 떼어내 **인코딩 자체를 멈춥니다**(CPU·발열 절약).
- Tailscale은 기기당 1대씩 로그인되어 있어야 하며, 같은 계정에 최대 100대까지 붙습니다.
  같은 공유기 안이면 Tailscale 없이 Wi-Fi IP로도 됩니다(더 빠름).

---

## 6. 프로토콜 (직접 만질 때 참고)

WebSocket `ws://<IP>:8765` — 포트는 **8765 하나**만 씁니다.

**공기계 → 보는 폰**

| 바이너리 | 내용 |
| --- | --- |
| `0x01` | 설정: `width(u16 BE)`, `height(u16 BE)`, SPS/PPS |
| `0x02` | 영상: H.264 NAL |
| `0x03` | 썸네일: JPEG(480px, 품질 50) |

```json
{"type":"hello","port":8765}
{"type":"auth","ok":true}
{"type":"pong"}
```

**보는 폰 → 공기계**

```json
{"type":"auth","pin":"1234"}
{"type":"mode","value":"video"}          // 기본값. 영상을 받는다
{"type":"mode","value":"thumb"}          // 영상 없이 제어/썸네일만
{"type":"snapshot"}                      // 썸네일 한 장 요청 → 0x03 응답
{"type":"tap","x":0.5,"y":0.5}
{"type":"swipe","x1":0.5,"y1":0.8,"x2":0.5,"y2":0.2,"ms":300}
{"type":"touch_down","x":0.5,"y":0.5}
{"type":"touch_move","x":0.5,"y":0.5}
{"type":"touch_up","x":0.5,"y":0.5}
{"type":"action","name":"back"}           // back | home | recents
{"type":"quality","value":"720p"}         // 720p | 540p
{"type":"ping"}
```

좌표는 화면 기준 0~1 정규화 값입니다.

---

## 7. 알려진 한계

- **소리는 전송하지 않습니다** (화면 + 터치만).
- **두 손가락 동시 터치(핀치·멀티터치)는 아직 없습니다.**
- 캡처를 막는 앱(`FLAG_SECURE`, 일부 금융·DRM 앱)은 검은 화면으로 나옵니다.
- 접근성 서비스가 꺼져 있으면 화면은 보이지만 **터치·썸네일이 동작하지 않습니다.**
- 동기화는 지금 보고 있는 화면과 **같은 좌표 비율**로 명령을 보냅니다(해상도가 다른 기기가 섞이면 위치가 조금 어긋날 수 있음).
- 안드로이드 14 이상 공기계는 OS 정책상 한 MediaProjection으로 가상 디스플레이를 한 번만 만들 수 있어
  회전 시 재생성이 실패할 수 있습니다(A90은 11/12라 정상).
- PIN은 4자리 숫자이고, 켜 두면 접속 후 10초 안에 인증하지 않은 연결은 끊깁니다.

---

## 8. 파일 구조

```
a90-remote/
├─ settings.gradle.kts, build.gradle.kts, gradle.properties
├─ gradlew, gradlew.bat, gradle/wrapper/...
├─ tools/setup-adb.sh
└─ app/
   ├─ build.gradle.kts, proguard-rules.pro
   └─ src/main/
      ├─ AndroidManifest.xml
      ├─ java/com/jjanggyu/a90remote/
      │  ├─ MainActivity.kt
      │  ├─ Protocol.kt               (0x01/0x02/0x03 패킷 규칙)
      │  ├─ host/
      │  │  ├─ HostPrefs.kt, HostState.kt, NetUtils.kt, HostScreen.kt
      │  │  ├─ ScreenCapture.kt        (MediaCodec H.264 60fps 인코더 + VirtualDisplay)
      │  │  ├─ RemoteServer.kt         (WebSocket 서버 + PIN + 모드/썸네일)
      │  │  ├─ ScreenShareService.kt   (포그라운드 서비스, 화면 자동 켜기)
      │  │  └─ RemoteAccessibilityService.kt (터치 주입 + takeScreenshot 썸네일)
      │  └─ viewer/
      │     ├─ Device.kt, DeviceAdapter.kt, DeviceGridAdapter.kt
      │     ├─ ViewerScreen.kt         (목록/바둑판·온라인 점·일괄 등록·복사)
      │     ├─ DeviceProbe.kt          (400ms TCP 확인 + 썸네일 요청)
      │     ├─ VideoSurfaceView.kt     (SurfaceView 표시 + 좌표 변환)
      │     ├─ H264Decoder.kt          (MediaCodec 디코더)
      │     ├─ RemoteClient.kt
      │     └─ RemoteViewActivity.kt   (60fps 재생·◀▶ 기기 전환·동기화)
      └─ res/ (레이아웃·문자열·아이콘·접근성 설정)
```
