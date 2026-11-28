# 일한 실시간 자막 (Ja-Ko Live Subtitle)

휴대폰에서 재생되는 **일본어 소리**를 폰 안에서 인식하고, **한국어로 번역해 화면 하단에 3줄 플로팅 자막**으로 보여 주는 안드로이드 앱입니다.

- API 키 없음, 서버 없음 — 음성 인식(Vosk 오프라인 모델)과 번역(ML Kit 온디바이스) 모두 기기 안에서 처리합니다.
- 상단의 작은 조작 바: **▶ 시작 / ⏸ 일시정지 / ✕ 종료** (바를 잡고 위아래로 움직일 수 있습니다)
- 하단의 반투명 자막 박스: 한국어 자막 **최대 3줄** + 상태 표시

## 다운로드

[Releases](https://github.com/ryujini/ja-ko-live-subtitle/releases/latest) 에서 `ja-ko-live-subtitle-v1.0.0.apk` 를 받아 설치하세요.
(스토어를 거치지 않는 APK라 "출처를 알 수 없는 앱 설치 허용"이 필요할 수 있습니다.)

## 첫 실행 준비

1. 앱을 열고 **다른 앱 위에 표시**(플로팅) 권한을 허용합니다. — 목록의 항목을 누르면 설정 화면이 열립니다.
2. **자막 시작** 을 누르면 마이크·알림 권한과 **화면 캡처 허용** 을 차례로 묻습니다.
3. 처음 한 번 일본어 인식 모델(약 48MB)과 번역 모델을 내려받습니다. (인터넷 필요, 이후 오프라인 사용 가능)
4. 일본어 영상·음악을 재생하면 상단 바가 뜨고, 하단에 한국어 자막이 흐릅니다.

## 어떻게 동작하나

```
다른 앱의 재생 소리
   │  AudioPlaybackCapture (MediaProjection, 16kHz mono)
   ▼
Vosk 오프라인 일본어 인식  ──►  ML Kit 일본어→한국어 번역  ──►  플로팅 자막(3줄)
```

- `minSdk 29` (Android 10) — 재생 오디오 캡처(AudioPlaybackCapture)를 쓰기 위한 최소 버전
- `targetSdk 34`
- 포그라운드 서비스 `foregroundServiceType="mediaProjection"`

## 빌드

GitHub Actions 가 push 때마다 debug APK 를 만들어 `v1.0.0` 릴리스에 첨부합니다: [`.github/workflows/build.yml`](.github/workflows/build.yml)

로컬 빌드:

```bash
gradle assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

## 알려진 제한

- 넷플릭스, 유튜브 등 일부 앱은 `allowAudioPlaybackCapture` 를 꺼 두어 소리가 캡처되지 않을 수 있습니다. 이 경우 자막이 비어 있습니다.
- 화면 캡처 권한은 앱을 완전히 종료하면 다시 허용해야 합니다(안드로이드 정책).
- 일본어 인식 정확도는 Vosk small 모델 수준이며, 음악보다는 말소리(드라마·강의·회의)에 적합합니다.

## 라이선스

- Vosk: Apache-2.0
- ML Kit: Google ML Kit 약관
