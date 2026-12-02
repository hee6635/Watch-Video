# [요청] 안드로이드 앱에 "HA 열기" 버튼 추가

상태: **구현됨** — HA 전용 버튼 대신 일반 "바로가기" 목록으로 구현 (여러 개, 이름·주소·먼저 열 앱 수정 가능, 열기 버튼은 초록색).
같이 반영: 기기 목록에 IP 대신 별명 표시(이름을 눌러 언제든 수정), PC 여러 대 추가 가능.

## 배경
- 집 미니 PC(Proxmox)에 Home Assistant(HA)를 가상머신으로 운영
  - HA 집 주소: `http://192.168.50.243` (포트 80, 8123 아님)
- 밖에서는 Tailscale로 접속
  - HA에 Tailscale 애드온 설치, 또는 윈도우 VM이 집 네트워크 `192.168.50.0/24`를 Tailscale로 공유(서브넷 라우터)하는 방식 예정
  - HA Tailscale 주소는 설치 후 정해짐 (예: `http://homeassistant` 또는 `100.x.x.x`)
- Watch-Video PC 호스트는 윈도우 VM (`192.168.50.69` / Tailscale `100.101.40.32`)

## 원하는 기능
Watch-Video 앱 안에서 버튼 하나로 HA를 바로 열기.

1. 메인 화면(기기 목록)에 바로가기 버튼 추가 (기본 이름 **"HA 열기"**)
   - **버튼 이름은 설정에서 바꿀 수 있게** (예: "우리집", "스마트홈")
2. 누르면 순서대로 시도
   1. 폰에 HA 공식 앱(패키지 `io.homeassistant.companion.android`)이 있으면 그 앱 실행
   2. 없으면 HA 주소를 앱 안 WebView 또는 기본 브라우저로 열기
3. 설정에서 바꿀 수 있게 저장
   - 버튼 이름 (기본값 `HA 열기`)
   - 아래 HA 주소 2개
   - 집 주소 (기본값 `http://192.168.50.243`)
   - 밖 주소 (Tailscale 주소, 비워둘 수 있음)
   - 집 와이파이면 집 주소, 아니면 밖 주소를 자동 선택 (판단이 안 되면 둘 다 순서대로 접속 시도)
4. WebView로 열 경우
   - HA는 실시간 연결(WebSocket)을 쓰므로 JavaScript, DOM storage 켜기
   - http 주소라서 cleartext 허용 필요 (집 주소/Tailscale 주소만 허용하도록 network security config)
   - 뒤로가기 버튼으로 앱 메인으로 돌아오기

## 추가로 고려 (선택)
- 같은 방식의 바로가기 버튼을 **여러 개** 만들 수 있게 일반화하는 것도 가능
  (버튼마다 이름 / 먼저 열 앱 패키지(선택) / 집 주소 / 밖 주소). 예: HA, Proxmox 관리 화면, 공유기 관리 화면 등.
  처음에는 버튼 1개(이름만 커스텀)로 만들고, 필요하면 여러 개로 확장.

## 하지 말 것
- WatchVideoHost(PC)에서 HA를 중계(프록시)하는 방식은 쓰지 않음. 접속은 Tailscale로 해결.
- HA 비밀번호나 토큰을 앱에 저장하지 않음 (로그인은 HA 화면에서 직접)

## 완료 기준
- 집 와이파이에서 버튼을 누르면 HA 화면이 열림
- 밖(LTE + Tailscale 켬)에서도 열림
- 빌드해서 `android-latest` 릴리스에 올라가면 폰에 덮어 설치

## 구현 메모
- 집/밖 판단: 위치 권한 없이, 집 주소에 1.5초 동안 접속해 보고 응답이 없으면 밖 주소로 열기
- cleartext: 같은 와이파이의 PC/폰(임의 IP) 연결 때문에 앱 전체 http 허용은 그대로 둠 (아래 메모 참고)
- HA 공식 앱 확인: 매니페스트 `<queries>` 추가

## 구현할 때 확인할 점 (메모)
- **cleartext 범위**: 앱은 지금 같은 와이파이의 PC/폰(임의 IP)에 http로 접속하려고
  `usesCleartextTraffic="true"`를 쓰고 있음. network security config로 HA 주소만 허용하면 기존 PC/폰 연결이 막히므로,
  기존 연결이 쓰는 대역(사설망 IP, `100.64.0.0/10` Tailscale)을 같이 허용하는 식으로 정해야 함.
  network security config는 도메인 단위라 IP 대역 지정이 안 되는 점도 고려.
- **집 와이파이 판단**: 와이파이 이름(SSID)을 읽으려면 위치 권한이 필요함. 권한 없이 하려면
  "집 주소에 짧게 먼저 접속해 보고, 안 되면 밖 주소"로 판단하는 방식이 단순함.
- **HA 공식 앱 확인**: Android 11+ 에서 다른 앱 설치 여부를 확인하려면 매니페스트에
  `<queries><package android:name="io.homeassistant.companion.android"/></queries>` 필요.
