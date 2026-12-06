# Synapse AI

[쓰윽 1.4 Android 온디바이스 AI 소스와 연동 안내](android/on-device/README.md)

카카오톡 대화에서 일정 후보를 추출하는 AI 시제품입니다. 카카오톡 내보내기 TXT를 PC에서 열어 분석하고, 일정 후보와 판단 근거를 검토할 수 있습니다.

```text
카카오톡 TXT → 메시지 변환·구간 분할 → 로컬 Qwen3-4B
             → 근거·날짜 검증 → 후보 병합·시간 변경 연결 → 검토 화면·결과 JSON
```

## Windows에서 실행

Python 3.10 이상을 준비하세요. [llama.cpp b12631 Windows x64 릴리스](https://github.com/ggml-org/llama.cpp/releases/tag/b12631)에서 Vulkan용 ZIP을 받고, [Qwen3-4B Q4_K_M 모델](https://huggingface.co/Qwen/Qwen3-4B-GGUF/blob/main/Qwen3-4B-Q4_K_M.gguf)을 다운로드합니다. 실행 파일과 같은 폴더에 있는 DLL을 함께 보관합니다.

프로그램 자동 실행용 파일 배치입니다. Windows 탐색기 주소창에서 `%LOCALAPPDATA%`를 열 수 있습니다.

| 파일 | 경로 |
| --- | --- |
| llama.cpp 실행 파일과 DLL | `%LOCALAPPDATA%\ScheduleAiPrototype\llama-b12631\` |
| 모델 | `%LOCALAPPDATA%\ScheduleAiPrototype\qwen3-4b-q4.gguf` |

`run-kakao-test.pyw`를 더블클릭하거나 저장소 루트에서 다음 명령을 실행합니다.

```powershell
python kakao_test_app.py
```

1. **TXT 열기**에서 대화 파일을 선택합니다. 첫 실행은 [가상 대화 예제](example-kakao-export.txt)를 열고 **테스트 사용자**를 본인으로 선택합니다.
2. 날짜 또는 최근 메시지 수를 지정한 뒤 **선택 범위 분석**을 누릅니다. 기본값은 최근 120개입니다.
3. 일정 후보의 날짜·시각·장소·합의 상태·본인 관련성과 근거를 확인합니다. 후보별 검토와 구간 전체의 누락 여부를 기록할 수 있습니다.
4. **결과 JSON 저장**으로 후보와 검토값을 내보냅니다.

Vulkan 가속이 없는 PC에서는 CPU용 릴리스를 받고 먼저 로컬 서버를 직접 실행하면 됩니다. `-m` 뒤에 내려받은 모델 경로를 넣습니다. 프로그램은 같은 포트에서 실행 중인 모델을 사용합니다.

```powershell
.\llama-server.exe -m 'C:\path\to\qwen3-4b-q4.gguf' --host 127.0.0.1 --port 18081 -c 4096 -ngl 0 -np 1
```

대화 분석은 PC 내부의 `127.0.0.1`에서 이루어집니다. 결과 JSON은 근거 줄 번호를 저장합니다. 제목, 장소, 원본 파일명에는 개인정보가 남을 수 있습니다.

## AI 파트 구성

| 파일 | 역할 |
| --- | --- |
| `analyze.py` | 입력 확인, 로컬 LLM 호출, 근거 검증, 날짜·시각 변환 |
| `kakao_export.py` | TXT 파싱, 메시지 구간 구성, 겹친 후보 병합 |
| `schedule_review.py` | 일정 문의와 채택되지 않은 대안 확인, 앞선 일정에 시각 변경 연결 |
| `kakao_test_app.py` | 대화 파일 선택, 후보·근거 표시, 검토 기록 및 내보내기 |
| `evaluate.py` | 가상 대화로 누락·오탐·필드 일치 측정 |

## AI 입출력

[입력 예제](example.json)는 `schemaVersion: 1`과 시간순 `messages` 배열을 전달합니다. 각 메시지는 `id`, `sender`, `isSelf`, `text`, `sentDate`를 포함합니다. 발송 날짜는 한국 시간 기준 `YYYY-MM-DD` 또는 `null`입니다.

성공하면 `status: "ok"`와 `candidates`를 반환합니다. 후보는 일정 제목, 날짜·시각·장소, 합의 상태, 본인 관련성, 근거 메시지 ID를 담습니다. 일정이 없으면 빈 배열을, 모델 연결이나 응답이 실패하면 `status: "error"`를 반환합니다. `AGREED`는 대화 속 합의 상태이며, 일정 등록 승인은 앱에서 별도로 처리합니다.

## 테스트

```powershell
$env:PYTHONIOENCODING = 'utf-8'
python -m unittest discover -v
python analyze.py example.json
python evaluate.py fixtures.json
```

자동 테스트 12개와 RTX 3060 Laptop GPU에서의 로컬 추론을 확인했습니다. 가상 대화 12구간에서 정답 일정 9건 중 9건을 찾았고, 필드 다섯 개가 모두 일치한 후보는 8건입니다. 취소된 약속이 후보로 남은 사례가 1건 있었습니다. 실제 대화 전체의 정확도는 별도 정답 데이터로 평가해야 합니다.

같은 날짜에 확정 일정이 한 건으로 특정되고 상대의 동의가 확인되면 다른 구간의 시각 변경을 연결합니다. 시작 시각을 알 수 없으면 변경 내용과 근거를 표시하고 절대 시각은 비워 둡니다.
