# 일영 한글자막 (Ja/En → Ko Live Subtitle)

휴대폰에서 재생되는 **일본어·영어 소리**를 **한국어 자막**으로 바꿔 화면 위에 띄우는 안드로이드 앱입니다.
v1.2.0 부터는 **API 키가 전혀 필요 없습니다** — 폰 안에서 고성능 일본어 인식(Sherpa-ONNX SenseVoiceSmall)과
번역(ML Kit)이 모두 돌아갑니다.

- **하나로 합친 플로팅 패널** — 반투명 자막 상자 바로 위에 **▶ 시작 / ⏸ 일시정지 / ✕ 종료** 아이콘(28dp)이 작게 붙어 있습니다.
- **위아래 폭이 같은 패널** — 컨트롤 바와 자막 상자가 **정확히 같은 폭**(화면의 88%, 최대 360dp)으로 나란히 정렬됩니다.
- **항상 3줄 자막** — 자막 글자가 비어 있거나 짧아도 상자가 1줄로 줄어들지 않고 3줄 높이를 유지합니다(15sp).
- **끌어서 이동** — 패널 어디를 잡아도 손가락으로 끌어 원하는 위치에 둘 수 있습니다. 위치는 저장되어 다음에 켜도 그 자리에 뜹니다. (버튼은 그냥 누르면 그대로 동작하고, 움직여야만 이동으로 처리됩니다.)

## 번역 엔진

| 엔진 | 네트워크 | 키 | 특징 |
| --- | --- | --- | --- |
| **무료 오프라인** (기본) | 첫 준비만 | **없음** | Sherpa-ONNX **SenseVoiceSmall int8** 인식 + Silero VAD + ML Kit 번역. 드라마 대사·BGM·구어에 강하고 전부 폰 안에서 처리 |
| **Gemini AI 실시간** (선택) | 필요 | 내장 키 (내 키로 바꿀 수 있음) | **Gemini Live API WebSocket** 으로 영어/일본어 소리를 실시간 전사하고, 폰 안 ML Kit 번역으로 한국어 자막을 만듭니다. 말소리 구간만 올려 토큰을 아낍니다 |
| **OpenAI** (선택) | 필요 | 본인 API 키 | Whisper 로 받아쓴 뒤 `gpt-4o-mini` 가 자막으로 다듬습니다 |

Gemini / OpenAI 는 앱의 **고급 설정 (선택: 개인 AI 키)** 을 펼쳤을 때만 나옵니다. 기본값은 오프라인이므로
앱이 키를 요구하지 않습니다. Gemini 는 **키를 비워 두면 APK 에 심어진 내장 키**로 바로 동작하고,
내 키를 붙여 넣으면 그 키가 우선합니다. 입력한 키는 폰의 앱 저장소(SharedPreferences)에만 저장되고
서버로 따로 보내지 않습니다(내장 키는 BuildConfig 에서 읽기만 합니다).

## 어떻게 동작하나

```
다른 앱의 재생 소리
   │  AudioPlaybackCapture (MediaProjection, 16kHz mono PCM)
   ▼
Silero VAD (sherpa-onnx) — 배경음악 속에서도 말소리 구간만 잘라냄
   ├─ 오프라인(기본) : SenseVoiceSmall int8 인식 → ML Kit 일본어→한국어 번역
   ├─ Gemini AI 실시간 : 100Hz 하이패스 + Silero VAD 게이트 → 말소리 구간만 WebSocket 전송
   │                     → gemini-3.5-transcribe-live 전사 → ML Kit 번역 → 한국어 자막
   └─ OpenAI         : 에너지 VAD 로 2~4초 청크 → WAV → whisper-1 → gpt-4o-mini → 한국어 자막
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
- `targetSdk 34`, `versionName 1.3.1` (`versionCode 5`)
- 포그라운드 서비스 `foregroundServiceType="mediaProjection"`
- 오프라인 엔진은 sherpa-onnx 공식 Android AAR(`app/libs/sherpa-onnx-1.13.8.aar`, arm64-v8a / armeabi-v7a)을 사용합니다.

## 다운로드

[Releases](https://github.com/ryujini/ja-ko-live-subtitle/releases) 에서 최신 APK 를 받아 설치하세요.
(스토어를 거치지 않는 APK라 "출처를 알 수 없는 앱 설치 허용"이 필요할 수 있습니다.)

## 첫 실행 준비

1. 앱을 열고 **다른 앱 위에 표시**(플로팅) 권한을 허용합니다. — 목록의 항목을 누르면 설정 화면이 열립니다.
2. **자막 시작** 을 누르면 마이크·알림 권한과 **화면 캡처 허용** 을 차례로 묻습니다.
3. 처음 한 번 일본어 인식 모델(**SenseVoiceSmall int8, 약 239MB**)과 번역 모델을 내려받습니다.
   (Hugging Face 의 sherpa-onnx 공식 모델 저장소에서 받고, 앱 내부 저장소에만 둡니다. 이어받기를 지원합니다.)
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
