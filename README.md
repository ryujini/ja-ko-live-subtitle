# 일한 실시간 자막 (Ja-Ko Live Subtitle)

휴대폰에서 재생되는 **일본어 소리**를 **한국어 자막**으로 바꿔 화면 위에 띄우는 안드로이드 앱입니다.
v1.1.0 부터는 클라우드 AI 번역(Gemini / OpenAI)과 무료 오프라인 모드를 골라 쓸 수 있습니다.

- **하나로 합친 플로팅 패널** — 반투명 자막 상자 바로 위에 **▶ 시작 / ⏸ 일시정지 / ✕ 종료** 아이콘이 작게 붙어 있고, 옆에 짧은 상태 표시가 있습니다.
- **끌어서 이동** — 패널 어디를 잡아도 손가락으로 끌어 원하는 위치에 둘 수 있습니다. 위치는 저장되어 다음에 켜도 그 자리에 뜹니다. (버튼은 그냥 누르면 그대로 동작하고, 움직여야만 이동으로 처리됩니다.)
- **한국어 자막 최대 3줄** — 반투명 검정 박스에 표시됩니다.

## 번역 엔진 (앱 안에서 선택)

| 엔진 | 네트워크 | 키 | 특징 |
| --- | --- | --- | --- |
| **Gemini AI** (추천) | 필요 | Google AI Studio 무료 키 | 대화체 드라마 번역 품질이 가장 좋습니다 (`gemini-2.5-flash`, 오디오 직접 입력) |
| **OpenAI** | 필요 | OpenAI 유료 키 | Whisper 로 받아쓴 뒤 `gpt-4o-mini` 가 자막으로 다듬습니다 |
| **무료 오프라인** | 첫 준비만 | 없음 | Vosk 일본어 인식 + ML Kit 번역, 전부 폰 안에서 처리 |

키는 폰의 앱 저장소(SharedPreferences)에만 저장되고 서버로 따로 보내지 않습니다. 키를 쓰는 요청은
Google / OpenAI 로만 갑니다.

## 어떻게 동작하나

```
다른 앱의 재생 소리
   │  AudioPlaybackCapture (MediaProjection, 16kHz mono PCM)
   ▼
에너지 기반 VAD (말소리 2.5~3.5초 묶음, 0.5초 정적 또는 최대 4초에서 전송, 무음은 건너뜀)
   ├─ Gemini AI  : WAV(Riff 16kHz) → gemini-2.5-flash  → 한국어 자막
   ├─ OpenAI     : WAV → whisper-1(language=ja) → gpt-4o-mini → 한국어 자막
   └─ 오프라인    : Vosk 인식 → ML Kit 일본어→한국어 번역
   ▼
플로팅 패널(3줄)
```

- `minSdk 29` (Android 10) — 재생 오디오 캡처(AudioPlaybackCapture) 최소 버전
- `targetSdk 34`, `versionName 1.1.0` (`versionCode 2`)
- 포그라운드 서비스 `foregroundServiceType="mediaProjection"`

## 다운로드

[Releases](https://github.com/ryujini/ja-ko-live-subtitle/releases) 에서 최신 APK 를 받아 설치하세요.
(스토어를 거치지 않는 APK라 "출처를 알 수 없는 앱 설치 허용"이 필요할 수 있습니다.)

## 첫 실행 준비

1. 앱을 열고 **다른 앱 위에 표시**(플로팅) 권한을 허용합니다. — 목록의 항목을 누르면 설정 화면이 열립니다.
2. **번역 엔진**을 고릅니다. Gemini / OpenAI 는 API 키를 붙여넣습니다. (Gemini 키는 [Google AI Studio](https://aistudio.google.com/app/apikey) 에서 무료 발급)
3. **자막 시작** 을 누르면 마이크·알림 권한과 **화면 캡처 허용** 을 차례로 묻습니다.
4. 오프라인 모드만 첫 한 번 일본어 인식 모델(약 48MB)과 번역 모델을 내려받습니다.
5. 일본어 영상·음악을 재생하면 자막 패널이 뜹니다. 필요하면 끌어서 위치를 옮기세요.

## 빌드

GitHub Actions 가 `main` 에 push 될 때마다 debug APK 를 만들어 릴리스에 첨부합니다:
[`.github/workflows/build.yml`](.github/workflows/build.yml)

로컬 빌드:

```bash
gradle assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

## 알려진 제한

- 넷플릭스·유튜브 등 일부 앱은 `allowAudioPlaybackCapture` 를 꺼 두어 소리가 캡처되지 않을 수 있습니다.
- 화면 캡처 권한은 앱을 완전히 종료하면 다시 허용해야 합니다(안드로이드 정책).
- AI 모드는 인터넷과 API 키가 필요하고, 소리를 2~4초 묶음으로 보내므로 자막이 대화보다 조금 늦게 뜹니다(약 1~2초).
- 무음·배경음만 있는 구간은 요청을 보내지 않도록 걸러 냅니다.

## 라이선스

- Vosk: Apache-2.0
- ML Kit: Google ML Kit 약관
