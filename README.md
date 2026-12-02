# 일영 한글자막 (Ja/En → Ko Live Subtitle)

휴대폰에서 재생되는 **일본어·영어 소리**를 **한국어 자막**으로 바꿔 화면 위에 띄우는 안드로이드 앱입니다.
v1.2.0 부터는 **API 키가 전혀 필요 없습니다** — 폰 안에서 고성능 일본어 인식과 번역이 모두 돌아갑니다.
v1.3.2 부터는 **설정 화면에서 엔진을 고르고**, **앱 안에서 바로 업데이트**할 수 있습니다.
v1.3.3 은 Gemini Live 연결이 계속 **'연결 시간 초과'** 로 끝나던 문제를 고친 버전입니다 — Live API 서버는
`setupComplete`·자막·오류를 모두 **바이너리 WebSocket 프레임**으로 보내는데, 앱이 텍스트 프레임만 받고 있어서
서버 응답을 하나도 받지 못했습니다.
v1.4.0 은 **화면 자막 OCR** 을 더한 버전입니다 — 소리 대신 화면에 이미 떠 있는 일본어·영어 자막을 읽어
한글로 바꿉니다(아래 '화면 자막 OCR').

- **하나로 합친 플로팅 패널** — 반투명 자막 상자 바로 위에 **▶ 시작 / ⏸ 일시정지 / OCR / ✕ 종료** 아이콘(28dp)이 작게 붙어 있습니다.
- **위아래 폭이 같은 패널** — 컨트롤 바와 자막 상자가 **정확히 같은 폭**(화면의 88%, 최대 360dp)으로 나란히 정렬됩니다.
- **항상 3줄 자막** — 자막 글자가 비어 있거나 짧아도 상자가 1줄로 줄어들지 않고 3줄 높이를 유지합니다(15sp).
- **끌어서 이동** — 패널 어디를 잡아도 손가락으로 끌어 원하는 위치에 둘 수 있습니다. 위치는 저장되어 다음에 켜도 그 자리에 뜹니다. (버튼은 그냥 누르면 그대로 동작하고, 움직여야만 이동으로 처리됩니다.)

## 화면 자막 OCR (v1.4.0)

유튜브·웹 동영상처럼 **화면에 일본어/영어 자막이 이미 떠 있는** 경우, 소리 대신 그 글자를 읽어 한글로 바꿉니다.
별도의 인식 박스는 없습니다 — **플로팅 자막 창이 곧 인식 영역**입니다.

1. 평소처럼 **자막 시작** 을 눌러 화면 캡처를 허용하고 플로팅 창을 띄웁니다.
2. 플로팅 창을 영상의 외국어 자막 **바로 위에** 끌어다 놓습니다(폭은 화면의 88%, 최대 360dp, 3줄 높이).
3. 컨트롤 바의 **`OCR`** 을 누릅니다. 버튼이 파랗게 켜지고, 창 자리 그대로가 읽히기 시작합니다.
4. 다시 누르면 OCR 이 꺼지고, **▶** 를 누르면 음성 자막으로 돌아갑니다.

동작 방식:

- 약 0.7초마다 **자막 상자만 아주 잠깐(한 프레임) 숨기고** 그 자리의 화면을 캡처합니다. 뒤에 있던 외국어
  자막만 찍히도록 하기 위해서이며, 캡처가 끝나면 즉시 다시 보여 줍니다.
- 캡처한 영역을 **온디바이스 ML Kit**(일본어 모델 — 라틴 문자도 함께 인식)으로 읽고, 직전에 읽은 문장과
  실질적으로 달라졌을 때만 **온디바이스 ML Kit 번역**(ja→ko, en→ko)으로 한 줄을 만듭니다.
- 우리 앱이 띄운 한글 자막은 캡처 순간에 숨겨지고, 혹시 한글이 섞여 읽히면 **한글 문장은 원문 후보에서
  버립니다**. 자기 번역을 다시 번역하는 무한 반복을 막기 위해서입니다.
- OCR 은 API 키가 필요 없습니다. 화면 캡처는 앱이 이미 쓰는 `MediaProjection` 세션을 그대로 같이 씁니다
  (Android 14 는 동의 한 번에 `createVirtualDisplay` 한 번만 허용하므로, 한 번 만든 가상 디스플레이를
  계속 재사용합니다).
- 넷플릭스·디즈니+ 등 **DRM 이 걸린 앱은 캡처가 검게 나와 읽을 수 없습니다**. 유튜브·일반 웹 동영상은 됩니다.

## 번역 엔진

| 엔진 | 네트워크 | 키 | 특징 |
| --- | --- | --- | --- |
| **온디바이스** (기본) | 첫 준비만 | **없음** | Android `SpeechRecognizer` 로 재생 소리를 바로 받아쓰고 ML Kit 로 번역합니다. 폰이 재생 소리를 받지 못하면 내장 **SenseVoiceSmall int8** + Silero VAD 로 자동 전환합니다 |
| **Google Gemini Live** (고품질) | 필요 | 내장 키 (내 키로 바꿀 수 있음) | **WebSocket 을 먼저 연결**(보통 1초 안)하고 ML Kit 번역 모델은 백그라운드에서 준비합니다. 말소리 구간만 올려 토큰을 아낍니다 |
| **OpenAI** (선택) | 필요 | 본인 API 키 | Whisper 로 받아쓴 뒤 `gpt-4o-mini` 가 자막으로 다듬습니다 |

엔진 선택은 설정 화면에 그대로 보이고, **개인 AI 키** 입력칸만 '고급 설정'에 접혀 있습니다.
Gemini 는 **키를 비워 두면 APK 에 심어진 내장 키**로 바로 동작하고, 내 키를 붙여 넣으면 그 키가 우선합니다.
입력한 키는 폰의 앱 저장소(SharedPreferences)에만 저장되고 서버로 따로 보내지 않습니다.

### 지니 앱끼리 Gemma 모델 공유

지니브라우저·지니장기·일영 한글자막·지니포토는 같은 릴리스 서명 키로 서명되고, 각자
`content://<패키지>.modelshare`(`com.ryujini.permission.JINI_MODEL_SHARE`, `protectionLevel="signature"`)를 열어
온디바이스 Gemma 4 모델을 나눠 씁니다. 별도의 '지니 AI 허브' 앱은 두지 않습니다.

- 한 앱이 모델을 한 번만 내려받아(`gemma-4-E2B-it.litertlm`, 약 2.6GB, LiteRT‑LM) `filesDir/models` 에 두면,
  다른 지니 앱은 `/status` 로 확인한 뒤 `/model` 에서 한 번만 복사해 갑니다(복사한 앱도 다시 나눠 줍니다).
- 이 앱 설정의 **공유 모델** 줄은 모델이 이 앱에 있는지·다른 지니 앱에 있는지 보여 주고, 누르면 복사합니다.
  **모델 내려받기**(진행률 표시)와 **기기에서 파일 가져오기** 버튼도 있습니다.
- provider 는 `filesDir/models` 의 모델 파일만 내보내며, 서명 키가 다른 앱은 안드로이드가 막습니다.
- 자막 자체는 이 모델 없이도 동작합니다(SpeechRecognizer + ML Kit). 모델은 네 앱이 함께 쓸 온디바이스 Gemma용입니다.

## 어떻게 동작하나

```
다른 앱의 재생 소리
   │  AudioPlaybackCapture (MediaProjection, 16kHz mono PCM)
   ▼
   ├─ 온디바이스        : SpeechRecognizer(EXTRA_AUDIO_SOURCE 파이프) → ML Kit 번역
   │                      └ 실패하면 Silero VAD → SenseVoiceSmall int8 → ML Kit 번역
   ├─ Gemini Live       : 100Hz 하이패스 + Silero VAD 게이트 → 말소리 구간만 WebSocket
   │                      → 실시간 전사 → ML Kit 번역 (모델은 백그라운드에서 준비)
   └─ OpenAI            : 에너지 VAD 로 2~4초 청크 → WAV → whisper-1 → gpt-4o-mini
   ▼
플로팅 패널(3줄 고정)
```

### Gemini 실시간 모드가 토큰을 아끼는 방법

- 폰 안에서 **100Hz 하이패스 필터 + Silero VAD + RMS 게이트**로 말소리 프레임만 골라냅니다.
  배경음악·효과음·정적은 네트워크로 나가지 않습니다.
- 말이 시작되면 **0.15초 프리롤**을 함께 보내 첫 음절이 잘리지 않게 하고, 말이 멈춘 뒤
  **0.24초**가 지나면 `activityEnd` 로 턴을 닫아 자막이 바로 확정됩니다. 계속 말하면 **4.8초**마다 끊어
  자막을 내보냅니다(긴 대사도 계속 갱신).
- 되감는 중인 문장(interim transcript)도 **약 0.38초마다** 번역해 자막의 마지막 줄에 바로 보여 주고,
  문장이 끝나면 그 줄을 확정합니다. 음성은 **50ms** 단위로 보내 서버가 더 빨리 듣습니다.
- Live 세션은 `realtimeInputConfig.automaticActivityDetection.disabled = true` 로 열어
  서버 VAD 가 따로 턴을 자르지 않게 합니다(중복·지연 방지).

- `minSdk 29` (Android 10) — 재생 오디오 캡처(AudioPlaybackCapture) 최소 버전
- `targetSdk 34`, `versionName 1.4.0` (`versionCode 10`)
- 포그라운드 서비스 `foregroundServiceType="mediaProjection"`
- 온디바이스 SenseVoice 엔진은 sherpa-onnx 공식 Android AAR(`app/libs/sherpa-onnx-1.13.8.aar`, arm64-v8a / armeabi-v7a)을 사용합니다.

## 앱 안에서 업데이트

설정 화면의 **업데이트 확인** 버튼이
`https://api.github.com/repos/ryujini/ja-ko-live-subtitle/releases/latest` 를 확인해
현재 버전(`versionName`)보다 새 릴리스가 있으면 APK 를 내려받아 설치 화면으로 넘깁니다.
(`FileProvider` + `REQUEST_INSTALL_PACKAGES` — 처음 한 번 '출처를 알 수 없는 앱' 허용이 필요합니다.)

## 다운로드

[Releases](https://github.com/ryujini/ja-ko-live-subtitle/releases) 에서 최신 APK 를 받아 설치하세요.
(스토어를 거치지 않는 APK라 "출처를 알 수 없는 앱 설치 허용"이 필요할 수 있습니다.)

## 첫 실행 준비

1. 앱을 열고 **다른 앱 위에 표시**(플로팅) 권한을 허용합니다. — 목록의 항목을 누르면 설정 화면이 열립니다.
2. **자막 시작** 을 누르면 마이크·알림 권한과 **화면 캡처 허용** 을 차례로 묻습니다.
3. 기본 **안드로이드 음성인식** 은 모델을 받지 않습니다(일본어 인식 모델이 없는 폰이면 내장 엔진으로 넘어가며,
   그때 고성능 일본어 인식 모델(**SenseVoiceSmall int8, 약 239MB**)과 번역 모델을 한 번 내려받습니다).
4. 일본어 영상·음악을 재생하면 자막 패널이 뜹니다. 필요하면 끌어서 위치를 옮기세요.

## 빌드

GitHub Actions 가 `main` 에 push 될 때마다 debug APK 를 만들어 릴리스에 첨부합니다:
[`.github/workflows/build.yml`](.github/workflows/build.yml)

로컬 빌드:

```bash
# Gemini 실시간 자막의 내장 키를 함께 빌드할 때 (없으면 사용자가 앱에서 직접 키를 넣어야 합니다)
GEMINI_API_KEY=... gradle assembleDebug
```

릴리스 APK 는 **고정 서명 키**로 서명합니다. CI 는 secret 에 담긴 keystore 를 풀어 아래 환경변수로 넘기고,
같은 키로 계속 서명하므로 새 버전을 지우지 않고 덮어 설치할 수 있습니다.
(`clean-shield-browser`, `jini-janggi` 와 같은 이름입니다.)

| 환경변수 | 뜻 |
| --- | --- |
| `SIGNING_KEY_FILE` | 풀어 둔 keystore 파일 경로 (`.jks` 면 JKS, 그 외 PKCS12) |
| `SIGNING_STORE_PASS` | keystore 비밀번호 |
| `SIGNING_ALIAS` | 키 별칭 (`SIGNING_KEY_ALIAS` 도 받습니다) |
| `SIGNING_KEY_PASS` | 키 비밀번호 |

키가 없는 로컬 빌드에서는 예전처럼 debug 키로 서명합니다.

```bash
SIGNING_KEY_FILE=$RUNNER_TEMP/signing/release.p12 \
SIGNING_STORE_PASS=... SIGNING_ALIAS=... SIGNING_KEY_PASS=... \
GEMINI_API_KEY=... gradle assembleRelease
```

테스트:

```bash
gradle :app:testDebugUnitTest
```
