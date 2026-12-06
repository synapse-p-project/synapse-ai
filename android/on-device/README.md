# 쓰윽 1.4 Android 일정 분석

쓰윽 1.4 APK에 사용한 Android AI 소스와 관련 테스트입니다. 소스의 패키지 구조는 통합 Android 앱과 같습니다. 이 디렉터리는 팀이 AI 로직을 검토하고 통합할 때 쓰는 소스 사본입니다. 테스트와 APK 빌드는 이 소스가 연결된 통합 Android 앱의 Gradle 프로젝트에서 실행합니다.

## 분석 흐름

1. 앱에서 수집한 방별 메시지를 `CaptureWindow`로 정리합니다. `RoomSessionJournal`은 구간을 기기에 저장하고 방 전환, 방·앱 이탈, 화면 꺼짐, 3분 무활동 시 분석에 제출합니다.
2. `CaptureAnalyzer`가 처리 순서와 중복을 관리합니다. `PhoneScheduleModel`이 기기에서 Qwen3-4B를 실행하고 제목·일자 표현·시각 표현·장소·근거 메시지 번호를 받습니다.
3. `AppointmentEvidence`와 `EvidenceTime`이 근거, 본인 참여 여부, 날짜와 시각을 확인합니다. `ScheduleRevision`과 `DiscoveryStore`가 신규 일정·변경 제안을 구분하고 검토할 후보를 저장합니다. 실제 캘린더 반영은 앱의 사용자 승인 단계에서 진행합니다.

통합 시 앱 쪽 카카오톡 접근성/OCR·메시지 정리, 인증과 관리자 권한, 로컬 진단, 서버 집계 전송, 일정 UI 및 알림 구현에 연결합니다. 모델 입력 대화는 표준 입력으로 기기 내 추론 프로세스에 전달합니다. 서버 집계에는 단계, 걸린 시간, 건수 등을 보냅니다.

## 모델과 실행 환경

- Android 9(API 28) 이상, ARM64. [llama.cpp b12631 Android ARM64](https://github.com/ggml-org/llama.cpp/releases/tag/b12631)의 `llama-completion`을 `libsynapse-completion.so` 이름으로 두고 함께 제공되는 의존 라이브러리를 Android 앱에 포함합니다.
- [Qwen3-4B Q4_K_M 고정 모델](https://huggingface.co/Qwen/Qwen3-4B-GGUF/blob/bc640142c66e1fdd12af0bd68f40445458f3869b/Qwen3-4B-Q4_K_M.gguf), 2,497,280,256바이트. `DefaultPhoneModel`과 `VerifiedModelFiles`가 크기와 SHA-256을 검증합니다. 1.4 단독 APK의 최초 다운로드는 비종량제 연결이 필요합니다.
- Android의 `app/src/test`에는 근거 검증, 날짜·시각, 모델 파일 확인, 대화 구간 저장 및 후보 처리 테스트가 있습니다. 통합 프로젝트에서 `./gradlew :app:testDebugUnitTest`로 실행합니다. `PhoneModelSmokeTest`와 `PhoneModelCountsTest`는 모델을 준비한 ARM64 기기용 계측 테스트입니다.

## 1.4 검증에서 확인한 문제

입력을 최대 12개 메시지로 나누며 인접 구간에 3개를 겹칩니다. 구간마다 CPU 추론을 새로 실행하는 방식이라 대기와 전력 소모가 컸습니다. 실기기에서 약속 제안이 모델 입력에 들어가도 후보가 0건인 사례가 확인됐습니다. 처리 속도, 방별 대기 표시, 일정 추출 개선은 다음 수정에서 다룹니다.