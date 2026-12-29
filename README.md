# 오늘의 주도주 (Android)

`mini-apps/leading-board` 대시보드(네이버 증권 실시간 강세 테마·대장주)를 서버 없이 단독 실행하는 네이티브 Kotlin + WebView 앱입니다.

- 패키지: `com.seulgi.leadingboard` / 앱 이름: `오늘의 주도주`
- `MainActivity.kt`가 `AndroidBridge.requestLive()`로 네이버 증권 API를 백그라운드에서 직접 호출하고(WebView CORS 우회) 결과 JSON을 `window.onNativeData(...)`로 넘깁니다.
- UI는 `app/src/main/assets/index.html` (라이트/다크 자동, 카드 9개, 민트/청록 헤더의 티마 스타일 카드, 가로 SVG 캔들바, 상한가 노란 하이라이트+↑, 종목 상세 바텀시트, NXT 배지).
- v1.1: 주도 테마 8개(후보 50개 조회, 상위 36개 상세 병렬 조회), 상단 실시간 검색창(종목명·테마명), 자동 30초 새로고침 ON/OFF(기본 ON, 화면 비가시 시 일시정지, `localStorage` 저장), `1열 / 2열` 보기 전환(기본 2열, `localStorage` 저장, 넓은 화면은 자동 3~4열).
- v1.2: `개별이슈` 카드(9번째 카드, 3번째 자리) — 코스피·코스닥 상승률 상위 25종목에서 거래정지·ETF/ETN/스팩/우선주·테마 중복·동전주·얇은 종목을 제외하고 `등락률×0.55 + 거래대금` 점수 상위 4종목을 앰버 틴트 헤더 카드로 표시(같은 배치 시세 호출로 OHLC·NXT 반영).
- v1.3: 상단 **`주도주` | `조건검색`** 탭 추가 — 기존 주도주 화면(테마 8개 + 개별이슈 9장)은 그대로 두고, `조건검색` 탭의 **`🔍 전체 스캔 시작`** 버튼으로 `scheduled-actions/🔎-장중-통합-조건검색기-5분-체크/check.sh`의 후보 풀(KOSPI·KOSDAQ page 1..11, 등락률 ≥1.0%, 우·스팩·리츠·ETF류 제외)과 3개 조건식(**세력_돌파 · 초강세업글_돌파 · 정배열_이격**)을 앱 안에서 그대로 병렬 스캔(12스레드, `AndroidBridge.runConditionScan()`)한다. 16종목마다 진행률·경과 시간을 `window.onScanProgress(...)`로 실시간 표시하고, 완료 시 소요 시간(N.N초)·기준 거래일·후보 수와 3개 섹션 결과를 `window.onScanData(...)`로 받는다. 기준일은 오늘이 아니라 **삼성전자(005930) 마지막 일봉 날짜(최근 거래일)** 라서 저녁·주말에도 정상 동작. `세력_돌파`/`초강세업글_돌파` 포착 이력은 `SharedPreferences`(`scan_prefs.breakout_history`)에 저장하고, 이력에 있는 `정배열_이격` 종목은 전체 결과 중 **`재포착`** 뱃지로 강조. 마지막 스캔에서 포착된 종목은 `주도주` 탭 카드에도 **`돌파`/`초강세`/`정배열`** 뱃지로 표시.
- v1.4: **탭 제거 → 한 화면 통합 그리드** — `주도주`|`조건검색` 탭을 없애고 같은 2열/1열 그리드에 **1~3칸 `세력_돌파` · `초강세업글_돌파` · `정배열_이격` 카드**(테마 카드와 같은 헤더/평균등락률·건수/종목행/가로 캔들바/상한가 노란 배경/바텀시트, indigo 틴트 헤더, 0건이면 `포착 종목 없음` 한 줄) → **4~12칸 주도 테마 8개 + 개별이슈 1개** 순서로 이어서 배치한다. 카드 위에는 **자동검색 바** — `자동검색 ON/OFF`(기본 ON, `localStorage`), `↻ 스캔` 수동 버튼, 조건검색 주기 **`1분`/`3분`/`5분`**(기본 5분), 마지막 스캔 시각 `HH:MM:SS`·소요 시간 `N.N초`·다음 스캔까지 남은 초 카운트다운·기준 거래일 표시. 자동 스캔은 앱을 열면 1회 바로 시작(`MainActivity.onPageFinished`)하고, **완료 시점 기준**으로 다음 주기를 잡아 요청 중첩을 막는다(1/3/5분, 5초 주기는 사용하지 않음). 자동 스캔은 **평일 09:00~20:00 KST**에만 돌고(수동 `↻ 스캔`은 언제나 실행), `onResume()`·15초 핸들러 루프가 백그라운드에서도 경과 시간을 확인해 이어 간다. `주도주` 시세 새로고침 주기는 **`5초`/`15초`/`30초`**(기본 30초, `localStorage` 저장) 선택 가능. Android 13+ `POST_NOTIFICATIONS` 런타임 권한 요청 + `condition_alerts` 채널(`IMPORTANCE_HIGH`, 진동) — auto 스캔에서 **오늘 처음 포착된 `formula:code`**가 있으면 상단 알림(`조건검색 포착 (N건)`), 같은 종목은 `SharedPreferences`(`scan_prefs.alerted_today_{yyyy-MM-dd}`)로 중복 방지. 오늘 각 `formula:code`가 처음 잡힌 시각은 `first_seen_{yyyy-MM-dd}` JSON 맵(`"formula:code" -> "HH:mm"`, 먼저 기록된 값 유지)에 저장해 각 포착 종목 JSON의 **`firstSeen`** 필드로 내려보내고, 조건검색 카드 종목 행의 현재가 오른쪽과 OHLC 바텀시트(`최초 포착: HH:mm`)에 표시한다.

- v1.5: 거래대금 상향 필터(`scheduled-actions/🔎-장중-통합-조건검색기-5분-체크/check.sh`와 100% 동일) — **`세력_돌파`** 거래대금 `5,000억 이하` → **`100억~2,000억`**, 전일 거래대금 `30억 이하` → **`50억 이하`**, **`초강세업글_돌파`** 거래대금 `5억 이상` → **`100억 이상`**. 조건검색 카드 설명 문구도 새 기준 반영(`대금 100~2,000억 · 전일 50억↓`, `대금 100억↑`). `정배열_이격` 변경 없음.
- v1.6: 자동검색 바에 **`🔔 소리 ON`/`🔕 소리 OFF` 토글**(`localStorage` `leadingboard.soundOn` + `scan_prefs.sound_enabled`)과 **`테스트`** 알림 버튼(`AndroidBridge.testNotification()`) 추가 — Android 8+는 채널 생성 후 소리를 바꿀 수 없어 알림 채널을 **`condition_alerts`(소리 ON, 기본 알림음+진동)** / **`condition_alerts_silent`(소리 OFF, 무음+진동)** 두 개로 분리했고, 실제 포착 알림도 소리 설정에 맞는 채널로 발송한다. `테스트`는 API 33+ `POST_NOTIFICATIONS` 권한이 없으면 즉시 권한을 요청하고 "알림 권한을 허용한 뒤 다시 눌러 주세요" 안내를 띄운 다음, 권한이 있으면 `조건검색 알림 테스트` / `세력_돌파: 테스트 종목 (+7.5%) — 소리/진동 정상!` 알림을 바로 보낸다. **테마 거래대금 합계 순 정렬** — 주도 테마 8개를 각 테마 종목 4개의 거래대금 합계(`totalTv`) 내림차순으로 최종 배치하고(개별이슈 카드는 기존대로 3번째 자리, 테마 내부 종목 4개는 등락률 순 유지), 테마 카드 설명 앞에 `합 9,600억 · `처럼 합계를 함께 표시한다. 바텀시트에 일봉·분봉·주봉 차트 바로 보기(네이버 차트 이미지 `ssl.pstatic.net/imgfinance/chart/item/...`, 열면 기본 일봉, 탭으로 0.2초 전환, 실패 시 숨김) · **한국투자증권 앱 바로 열기(종목코드 자동 복사)** — 바텀시트 메인 버튼 `한국투자증권 열기` → 종목코드 6자리를 클립보드에 복사(토스트 `종목코드 {code} 복사됨`) 후 `com.truefriend.neosmartareana` → `com.truefriend.smart` → `market://details?id=com.truefriend.neosmartareana` 순서로 실행(`AndroidManifest.xml` `<queries>` 추가). 후보 8개 선정은 기존 점수(`changeRate*1.4 + max_tv/350 + total_tv/1600`) 그대로다.

## 로컬 빌드

JDK 17 + Android SDK(compileSdk 34) + Gradle 8.7:

```
gradle assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

## GitHub Actions

이 저장소의 GitHub 연결에는 `workflows` 권한이 없어 `.github/workflows/`에 파일을 직접 푸시할 수 없습니다. 워크플로 정의는 `ci/build-apk.yml`에 보관돼 있으니, Actions를 쓰려면 GitHub 웹에서 `.github/workflows/build-apk.yml`로 복사해 커밋하거나 `workflows` 권한이 있는 연결/토큰으로 푸시한 뒤 실행하세요.
