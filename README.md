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

- v1.7: **풀세트 업그레이드**
  - **탭 분리**: 12칸 통합 그리드를 **`주도주` | `조건검색`** 2개 탭으로 분리. `주도주` 탭 = 상위 8개 테마(거래대금 합계 순, 1열/2열 유지) + `개별이슈` 카드(검색기 겹침 뱃지 유지), `조건검색` 탭 = `세력_돌파`·`초강세업글_돌파`·`정배열_이격` 결과 카드 3장 + **오늘 포착 개수 숫자 뱃지**(탭 버튼). 자동검색·알림·소리는 어느 탭에 있어도 백그라운드 타이머로 계속 동작.
  - **전용 알림음 `2번 상승 3음 차임`**: `res/raw/scan_alert.wav` 번들, 새 채널 `condition_alerts_chime_v2`(USAGE_NOTIFICATION, `android.resource://com.seulgi.leadingboard/raw/scan_alert`) / 무음 `condition_alerts_muted_v2` 분리(기존 `condition_alerts*` 채널 삭제). `테스트` 버튼은 무음 채널 알림 + `MediaPlayer`(실패 시 `Ringtone`) 1회 재생으로 차임을 확실히·중복 없이 들려준다.
  - **맨 위 초슬림 1줄 시장 바**: `코스피 +1.93%(외 -4184/기 -898) · 코스닥 +3.27%(외 +1671/기 +459) · 환율 1,332` — 네이버 `/api/index/{KOSPI,KOSDAQ}/basic`·`/trend`, `api.stock.naver.com/marketindex/exchange/FX_USDKRW`(m.stock 경로는 404) 사용, 좁은 화면은 가로 스크롤.
  - **방금 뜬 포착 1줄 띠**: `주도주` 탭 맨 위 `NEW 세력_돌파: 종목명 (HH:MM) · 🟢` — 터치하면 `조건검색` 탭으로 이동.
  - **체크 신호등**: 포착 카드마다 `🟢 주목` / `🟡 관망` / `🔴 추격금지` — 당일 등락률 ≥15% 또는 윗꼬리 비율 ≥0.45면 과열 `🔴`, 아니면 0~4점(5일선 이격 ≤107% +1 · 당일 대금 ≥100억 또는 전일 2배↑ +1 · 상위 8테마 겹침 +1 · 최근 확정 외인+기관 순매수 합계 >0 +1)으로 3~4점 `🟢`, 0~2점 `🟡`.
  - **일별 포착 기록**: `SharedPreferences`(`scan_prefs.records_{yyyy-MM-dd}`, 최근 30일) JSON — 최초 포착 시각·검색기·포착가(최초 값 보존)·마지막 조회가 대비 ±% 수익률·신호등. 같은 날짜+검색기+종목 중복은 최초 시각/포착가 보존. `조건검색` 탭 안에 **날짜 선택 칩(`오늘` · 이전 날짜)** + 기록 목록(터치 시 차트·한투 열기 시트).
  - **위험 공시·뉴스 뱃지**: 포착 종목만(최대 20종목, 15분 캐시) `m.stock.naver.com/api/stock/{code}/disclosure` + `api.stock.naver.com/news/stock/{code}` 비동기 조회. 위험 키워드(유상증자·전환사채·CB·BW·투자경고·투자위험·단기과열·매매거래정지·감자·상장폐지·불성실공시·최대주주 변경)면 빨간 `⚠️ 공시`, 일반 뉴스면 `📰 뉴스`. 종목 팝업에 최근 공시/뉴스 제목 최대 3건.
  - **자동검색 주기 확장**: `10초(휴식)` · `30초` · `1분`(기본) · `3분` · `5분` — 모두 스캔 완료 시점 기준 예약(중첩 차단). `10초(휴식)`은 완료 후 10초 대기(실제 ≈ 스캔시간+10초), `30초`는 완료 후 최소 15초 대기(목표 30초).
  - 버전 `versionCode 9` / `versionName "1.7"`.

- v1.7.1: **뉴스·공시 확대 + 탭별 설정 분리**
  - **종목 클릭 바텀시트 뉴스 8건 · 공시 5건**: 기존 `공시+뉴스 최대 3건` 제한을 해제하고 `📰 뉴스`(최대 8건)와 `📋 공시`(최대 5건) 섹션을 따로 표시. `전체 | 📰 뉴스 | 📋 공시` 필터 칩(기본 전체), 스크롤 영역(`max-height 220px`). 각 제목에 날짜(`HH:MM` 오늘이면 시각, 아니면 `MM.DD`) 병기, 위험 공시 키워드(유상증자·전환사채·CB·BW·투자경고·투자위험·단기과열·매매거래정지·감자·상장폐지·불성실공시·최대주주 변경) 포함 시 빨간 `⚠️` 표시, 항목 터치 시 외부 브라우저로 원문 열기(`AndroidBridge.openExternal`).
  - **모든 종목 실시간 채우기**: 테마·개별이슈·주도주·조건검색·기록 등 어느 종목을 눌러도 캐시(60초)가 없거나 오래되면 `AndroidBridge.fetchStockInfo(code)`로 `m.stock.naver.com/api/stock/{code}/disclosure`와 `m.stock.naver.com/api/news/stock/{code}?page=1&pageSize=12`를 비동기 조회해 `window.onStockInfo(json)`로 팝업에 바로 채운다(조회 중 "불러오는 중…" 표시, 이전 스캔 결과 3건이 있으면 먼저 표시). 공시 원문 링크는 `https://m.stock.naver.com/domestic/stock/{code}/notice/{disclosureId}`(실제 200 확인), 뉴스는 `mobileNewsUrl`. 링크가 없으면 각각 `.../notice`·`.../news`로 fallback.
  - **탭별 설정 분리**: `주도주` 탭에서는 시세 새로고침 설정(`↻ 새로고침` · `자동 30초 ON/OFF` · `5/15/30초` + `1열/2열`)만 보이고 조건검색 자동검색 바(`자동검색 ON/OFF` · `스캔` · `10초(휴식)/30초/1/3/5분` · `소리 ON/OFF` · `테스트` · 스캔 메타)는 숨김. `조건검색` 탭에서는 자동검색 바만 보이고 주도주 시세 새로고침 버튼은 숨김. 자동검색 타이머·알림·소리는 탭 전환과 무관하게 JS 타이머 + Kotlin 루프로 백그라운드에서 계속 동작.
  - 버전 `versionCode 10` / `versionName "1.7.1"`.

- v1.7.2: **탭 테두리 강화(UI만 변경)** — 상단 `주도주` | `조건검색` 탭 버튼을 버튼처럼 한눈에 보이게 강화. 비선택 탭은 `2px solid #64748b` 또렷한 외곽선 + 어두운 배경(`#1e293b`) + 밝은 글자(`#e2e8f0`), 선택된 `주도주` 탭은 `2px solid #38bdf8` 시안 테두리 + 어두운 파란 그라데이션 배경 + 굵은 흰 글자 + 시안 `box-shadow` 발광, 선택된 `조건검색` 탭은 `2px solid #f87171` 코랄 테두리 + 어두운 빨간 그라데이션 배경 + 굵은 흰 글자 + 코랄 `box-shadow` 발광. 탭 간격 `gap: 8px`, `padding: 9px 12px`, `min-height: 44px`, 글자 `15px`로 터치 영역 확대. `#scanTabCount` 숫자 뱃지는 테두리·여백을 다듬어 어두운 탭 배경 위에서도 또렷하게(`0`이면 회색 `#475569`). 기능·코드는 v1.7.1과 동일.
  - 버전 `versionCode 11` / `versionName "1.7.2"`.
- v1.8: **자체 인터랙티브 캔들 차트 + '매매 존' 오버레이 (티마 F존·골드존 스타일 자체 구현)**
  - **바텀시트 차트 4모드**: `존차트(일봉)`(기본) | `주봉` | `분봉` | `네이버원본`. `네이버원본`은 기존 v1.6 네이버 차트 이미지(일봉/분봉/주봉 하위 버튼)를 그대로 유지.
  - **원시 캔들 브리지(`MainActivity.kt`)**: `AndroidBridge.fetchCandles(code, tf)` — 일봉·주봉은 네이버 공식 `fchart.stock.naver.com/sise.nhn?symbol={code}&timeframe={day|week}&count=200&requestType=0` XML(`<item data="YYYYMMDD|O|H|L|C|V" />`), 분봉은 `api.stock.naver.com/chart/domestic/item/{code}/minute` JSON(당일 1분봉, 최신 120봉). 메모리 캐시 일·주 5분 / 분 30초, 백그라운드 스레드 조회 후 `window.onCandles(json)` 콜백. 일·주봉 200봉 조회는 MA120(120봉) 계산용이며 화면에는 최근 80봉만 표시.
  - **Canvas 차트**: `devicePixelRatio` 고해상도, 다크 고대비 캔들(양봉 빨강 `#ef4444` / 음봉 파랑 `#3b82f6`), 거래량 막대, 이동평균선(MA5 노랑 · MA10 하늘 · MA20 분홍 · MA60 초록 · MA120 회색), 가격 눈금·날짜 축.
  - **매매 존 오버레이(토글 칩 `존 ON/OFF`, 기본 ON, `localStorage` 저장)**: 눌림목 존(연한 초록 박스, 최근 MA5~MA10 지지 밴드) · 38.2%·50% 되돌림 존(연한 앰버 박스, 최근 20거래일 저점~고점 피보나치, 오른쪽에 `38.2% 가격`·`50% 가격` 라벨) · 전고점(최근 20일 고가) 빨간 점선 · 손절 참고선(직전 5봉 스윙 저점 또는 당일 시가 중 낮은 쪽) 파란 점선 · 돌파 신호 화살표 ▲(일봉: `종가 > 직전 10일 고가` & `거래량 ≥ 직전 20일 평균×1.8` & `양봉`).
  - **레이더 상태 뱃지(차트 바로 위 1줄)**: 현재가(마지막 종가) 기준으로 두 존과의 위치를 자동 판정 — 존 안 `🟢 존 진입`(예: `눌림목 존 진입`), 존 상단 +2% 이내 `🟡 존 임박`, 존 하단 아래 `🔴 존 이탈`, 그 위 돌파 상태 `🔵 상단 강세`. 옆에 `MA5 이격 XX.X% (이격도)`, `38.2% 가격 · 50% 가격`, `전고점 저항`, `손절 참고` 숫자를 한 줄로 병기(가로 스크롤).
  - **터치/드래그 크로스헤어**: 차트를 누르거나 문지르면 그 봉의 `날짜 · 시/고/저/종 · 거래량 · 5일선 이격도`를 차트 상단 1줄 HUD에 실시간 표시(세로·가로 점선 + 가격 태그).
  - 기존 v1.7.2 기능(탭 테두리, 뉴스 8건+공시 5건, 탭별 설정 분리, 2번 차임벨, 시장 바, 방금 포착 띠, 신호등, 일별 기록, 주기 5단계, 한투 4패키지, totalTv 정렬, 조건식 3종)은 그대로 유지.
  - 버전 `versionCode 12` / `versionName "1.8"`.

- v1.8.1: **종목 상세 차트 아래 `핵심 매매 타점 요약` 2×2 박스 추가(UI만 변경)**
  - 자체 Canvas 차트 바로 밑(기존 `현재가 / 거래대금` 그리드 바로 위)에 헤더 `핵심 매매 타점 요약 (일봉|주봉|분봉 기준)` · 오른쪽 `현재가 {price}원 기준`(작은 회색) + 2×2 컬러 카드 4칸.
  - 4칸 모두 현재 보고 있는 차트 탭(`존차트(일봉)` / `주봉` / `분봉`)의 존 계산값으로 갱신: 🟢 `1차 매수존 (눌림목)` = MA5~MA10 지지 구간 `{pullLo} ~ {pullHi}원`(연초록 `#f0fdf4`/`#22c55e`, 부제 `5~10선 지지 구간`) · 🟡 `2차 눌림존 (38~50%)` = `{fib50} ~ {fib382}원`(연노랑 `#fefce8`/`#f59e0b`, `피보나치 되돌림`) · 🔴 `저항대 (전고점 · 익절)` = 20일 고가 `{hi20}원`(연빨강 `#fef2f2`/`#ef4444`, `현재가 대비 {±X.X}%`) · 🔵 `손절 참고선` = `{stopRef}원`(연파랑 `#f0f9ff`/`#0ea5e9`, `현재가 대비 {±X.X}% 이탈`).
  - 기준 현재가는 종목 상세의 `cp`(KRX/실시간) 우선, 없으면 해당 차트 마지막 종가. `네이버원본` 탭·로딩·에러 상태에서는 박스를 숨긴다.
  - 폰 폭에서도 가격이 줄 바꿈·겹침 없이 들어가도록 `tabular-nums` + `clamp()` + 카드 안쪽 폭에 맞춘 글자 크기 자동 조정(예: 7자리 가격의 `1,085,000 ~ 1,119,000원`).
  - 기존 v1.8 기능(Canvas 존 차트·크로스헤어·레이더 뱃지·탭 테두리·뉴스 8건/공시 5건·탭별 설정 분리·2번 차임벨·시장 바·포착 띠·신호등·일별 기록·주기 5단계·한투 4패키지·조건식 3종)은 코드 무변경.
  - 버전 `versionCode 13` / `versionName "1.8.1"`.

- v1.8.2: **분봉 차트에 당일 전체 누적 VWAP 추가**
  - `MainActivity.kt` `loadMinuteCandles`: 당일 전체 분봉(09:00~최신)을 순회하며 `tp = (h+l+c)/3`, `cumPV += tp·dv`, `cumV += dv`로 당일 누적 VWAP을 계산해 최신 120봉 각각에 `vw`(소수 1자리)로 담고, 응답 루트에 마지막 `vwap`을 함께 내려준다. 이 API의 `accumulatedTradingVolume`은 실제로 **그 분 1분간 거래량**이라 `dv = vol_i`를 그대로 사용한다(당일 합 == 일봉 거래량, 09:00 → 09:01 감소). 같은 날짜 안에서 한 번도 줄지 않는 단조 증가 응답일 때만 누적 거래량으로 보고 `dv = max(0, vol_i − vol_{i−1})` 차분(날짜 변경 시 초기화)을 쓴다.
  - `index.html` `분봉` 모드: 캔들 위에 굵고 선명한 주황·금색 VWAP 선(`#fb923c`, `lineWidth 2.0`) + 오른쪽 가격 축에 작은 `VWAP {가격}` 라벨, 상단 범례에 `● VWAP`(분봉일 때만). 레이더 뱃지 줄과 `핵심 매매 타점 요약` 헤더 아래 1줄 배지에 현재가가 VWAP 위면 `VWAP {가격} (위 +X.X% · 강세)`(초록), 아래면 `VWAP {가격} (아래 -X.X% · 약세)`(파랑).
  - `존차트(일봉)` / `주봉` / `네이버원본` 모드와 v1.8.1 기능(타점 요약 4칸·Canvas 존 차트·크로스헤어·레이더·뉴스 8건/공시 5건·탭별 설정 분리·2번 차임벨·시장 바·포착 띠·신호등·일별 기록·주기 5단계·한투 4패키지·조건식 3종)은 그대로 유지.
  - 버전 `versionCode 14` / `versionName "1.8.2"`.

- v1.9: **4탭 풀업그레이드 + VWAP 축 라벨 겹침 수정**
  - **상단 4탭 바**: `주도주` | `조건검색` | `보유·관심` | `뉴스·일정` — v1.7.2의 2px 테두리 스타일 유지, 360px 폰 폭에서도 줄 바꿈·겹침 없이 4개 탭이 들어가게 `gap: 5px` · `min-height: 40px` · 글자 `12.5px`(좁은 폭)/`13.5px`(420px↑) 최적화. 활성 테두리 색: 주도주 시안 `#38bdf8` · 조건검색 코랄 `#f87171` · 보유·관심 에메랄드 `#34d399` · 뉴스·일정 인디고 `#a78bfa`. 탭별 툴바 분리 — `주도주`=시세 새로고침(5/15/30초)+1열/2열만, `조건검색`=자동검색 주기·소리·테스트만, `보유·관심`=`↻ 시세갱신`·`+ 종목추가`만, `뉴스·일정`=`↻ 새로고침`·필터 칩만 표시(자동검색 타이머·알림·소리는 탭과 무관하게 백그라운드 계속 동작).
  - **3번째 탭 `보유·관심`(개인 전용 로컬 관리 + 실시간 손익)**: 데이터는 폰 내부 `localStorage`(`leadingboard.holdings`)에만 저장되며 **기본 목록은 빈 배열 `[]`**(개인 보유 종목·평단·수량을 코드/APK에 하드코딩하지 않음 — 가족이 그대로 공유해도 안전).
    - `+ 종목추가`/`✏️` 모달: 종목코드 6자리 또는 종목명 검색(`searchStock` — 코드는 `m.stock.naver.com/api/stock/{code}/basic`, 이름은 `ac.stock.naver.com/ac?q=...&target=stock` 자동완성), `평단(원)`·`수량`·`목표가(선택)`·`손절가(선택)`·`합계에 포함` 체크박스, 수정모달에서 `삭제`.
    - 상단 요약 카드: 합계 포함 종목의 **총 매수원금 · 평가금액 · 평가손익(±원, ±%)**. 개별 행의 `합계 포함/합계 제외` 토글로 장기 종목을 합계에서 뺄 수 있음.
    - 각 행: 종목명(코드) · 현재가(등락%) · 보유수량·평단 · 평가손익(±원, ±%) · 상태 뱃지 **`🎯 목표 도달`**(현재가 ≥ 목표가) / **`⚠️ 손절 이탈`**(현재가 ≤ 손절가) / **`관심`** · `합계 포함/제외` 토글 · `✏️` 수정. 행 터치 시 기존 바텀시트(존차트·핵심 매매 타점 요약·뉴스 8건/공시 5건·한투 열기)가 그대로 열리고 평단·수량·평가손익·목표/손절 정보가 추가 표시됨.
    - 시세는 기존 네이버 실시간 배치 API(`polling.finance.naver.com/api/realtime/domestic/stock/{codes}`, `fetchHoldingsPrices`) 재사용. 보유 탭이 열려 있으면 약 15초마다 자동 갱신, `↻ 시세갱신` 즉시 갱신.
    - **텍스트 일괄 가져오기/내보내기**: 한 줄에 `005930 180000 10`(코드 평단 수량), 또는 `005930 삼성전자 180000 10 200000 150000 0`(코드 이름 평단 수량 목표가 손절가 합계제외 0/1). 코드만 있는 줄은 `resolveStockNames`로 종목명을 채우고, 내보내기 텍스트는 `copyText`로 클립보드 복사.
  - **4번째 탭 `뉴스·일정`**: 필터 칩 **`속보/주요뉴스` | `특징주` | `내 종목`**. `MainActivity.kt`에 `@JavascriptInterface fun fetchMarketNews(category, page, codesCsv)` 추가.
    - `속보/주요뉴스` = `m.stock.naver.com/api/news/list?category=flashnews|mainnews&page=N&pageSize=20`를 병합·중복 제거해 최신순 정렬. `특징주` = `stock.naver.com/api/domestic/news/search?query=특징주&page=N&pageSize=20`. `내 종목` = 보유·관심 종목들의 `m.stock.naver.com/api/news/stock/{code}?page=N&pageSize=10` 뉴스 + `m.stock.naver.com/api/stock/{code}/disclosure` 공시를 합쳐 시간순 정렬. 기사 링크는 `n.news.naver.com/mnews/article/{oid}/{aid}` (200 OK 확인), 공시는 `m.stock.naver.com/domestic/stock/{code}/notice/{id}`.
    - 각 행: 제목 · 언론사/종목명(구분·공시) · 날짜/시각(오늘이면 `HH:MM`, 지나간 날은 `MM.DD`) · 위험 공시 키워드(유상증자·전환사채·CB·BW 등) 시 빨간 `⚠️` → 터치 시 `openExternal(url)`로 원문 브라우저 열기.
    - **실시간 자동 갱신**: 뉴스·일정 탭이 열려 있으면 **60초마다** 최신 1페이지를 자동 조회해 새 뉴스를 맨 위에 병합(중복 ID/제목 제거)하고 `방금 갱신 HH:MM` 표시. `↻ 새로고침`은 즉시 페이지 1부터 다시 불러옴.
    - **지나간 뉴스 더 보기**: 하단 `이전 뉴스 더 보기` 버튼으로 `page=2,3,4…`를 이어 붙임(중복 제거), 더 없으면 `마지막 페이지`(비활성).
    - **날짜 구분 헤더**: 목록 중간에 `오늘` · `12.28` · `12.27` … 구분선.
    - 하단 **`📅 증시 일정` 카드**: `fetchMarketCalendar`로 `stock.naver.com/api/marketCalendars/v1/events/today`(오늘의 배당·공모주·경제지표 일정)를 표시 + 바로가기 링크 `네이버 증권 홈`(`https://m.stock.naver.com/`) · `공모주 일정`(`https://m.stock.naver.com/ipo`) · `배당 일정`(`https://m.stock.naver.com/domestic/home/dividend/revenue`) · `네이버 주요뉴스`(`https://m.stock.naver.com/investment/news/mainnews`) — 모두 200 OK 확인.
  - **VWAP 축 라벨 겹침 수정**: 분봉 차트의 가격 축 눈금(일반 회색 숫자)을 그릴 때 오른쪽 주황 `VWAP` 라벨(및 흰 현재가 크로스헤어 태그)과 y좌표가 **±18px 이내**로 겹치는 눈금 숫자는 생략.
  - 기존 v1.8.2 기능(존차트 일/주/분(VWAP)·네이버원본, 핵심 매매 타점 요약 4칸, 2번 차임벨, 시장 바, 포착 띠, 신호등, 일별 기록, 주기 5단계, 한투 4패키지, 조건식 3종, 뉴스 8건/공시 5건) 전부 유지.
  - 버전 `versionCode 15` / `versionName "1.9"`.

- v2.0: **한국투자증권 공식 OpenAPI(KIS Developers) 실전 잔고 조회 전용(Read-Only) 연동 — 슬기님 전용**
  - **보안 원칙**: App Key·App Secret·계좌번호·access_token은 코드/리소스/GitHub에 하드코딩하지 않는다. 사용자가 앱 안 `⚙️ 한투연동` 모달에서 직접 입력한 값만 폰 내부 **Android Keystore AES-256-GCM** 암호문으로 비공개 `SharedPreferences`(`kis_prefs`)에 저장한다(Keystore를 못 쓰는 기기에서만 `MODE_PRIVATE` fallback). JS·로그·에러 메시지에는 App Key/Secret/전체 계좌번호/토큰 평문을 절대 내보내지 않으며, 상태 응답에는 마스킹된 계좌번호(`1234****-01`)만 돌려준다. **주문 관련 API·메서드는 구현하지 않는다 — 100% 조회 전용(`TTTC8434R`).**
  - **Kotlin (`MainActivity.kt`)**: 실전 도메인 `https://openapi.koreainvestment.com:9443`.
    - 접근토큰: `POST /oauth2/tokenP` (`grant_type=client_credentials`, `appkey`, `appsecret`) → `access_token`을 암호화 캐시. 유효기간 약 24시간, **만료 5분 전 자동 재발급**, 1분당 1회 발급 제한(`EGW00133`) 회피 가드(65초 내 재시도 시 기존 유효 토큰 재사용, 실패 시에도 유효 캐시가 있으면 그 토큰 사용).
    - 주식잔고조회: `GET /uapi/domestic-stock/v1/trading/inquire-balance` — Query `CANO`(앞8자리)·`ACNT_PRDT_CD`(뒤2자리)·`AFHR_FLPR_YN=N`·`OFL_YN=`·`INQR_DVSN=02`·`UNPR_DVSN=01`·`FUND_STTL_ICLD_YN=N`·`FNCG_AMT_AUTO_RDPT_YN=N`·`PRCS_DVSN=00`·`CTX_AREA_FK100`·`CTX_AREA_NK100`, Headers `authorization: Bearer {token}`·`appkey`·`appsecret`·`tr_id: TTTC8434R`·`custtype: P`(+ 이어보기 `tr_cont: N`). 응답 헤더 `tr_cont`가 `F`/`M`이면 본문 `ctx_area_fk100`/`ctx_area_nk100`으로 **최대 5페이지 연속조회**(요약 `output2`는 마지막 페이지 값으로 덮어씀). 토큰 만료 응답(`EGW00123`)은 1회 재발급 후 같은 페이지 재시도.
    - `output1`에서 `pdno`·`prdt_name`·`hldg_qty`(>0만)·`pchs_avg_pric`·`prpr`·`evlu_amt`·`evlu_pfls_amt`·`evlu_pfls_rt`를 읽고, **같은 종목코드가 현금+융자 등으로 2줄 이상이면 수량 합산 + 가중평균 평단(원 단위) + 매입금액 가중 평가손익율**로 묶는다. `output2[0]`에서 `dnca_tot_amt`(예수금총금액)·`tot_evlu_amt`·`pchs_amt_smtl_amt`·`evlu_amt_smtl_amt`·`evlu_pfls_smtl_amt`를 읽는다.
    - `@JavascriptInterface`: `getKisConfigStatus()` → `{configured, canoMasked, hasToken, tokenExp}` / `saveKisConfig(appKey, appSecret, account)` → 하이픈·공백 제거 후 숫자 10자리(8+2) 검증, 암호화 저장, 기존 토큰 폐기(설정된 상태에서는 비워 둔 Key/Secret/계좌는 기존 값 유지) / `clearKisConfig()` → 자격증명·토큰·Keystore 키 삭제 / `syncKisBalance()` → 백그라운드 스레드에서 토큰 확인·발급 → 잔고조회 → `window.onKisBalance(json)` 콜백(오류 메시지에서 비밀값 마스킹, `Log.*` 없음).
  - **UI (`index.html` — `보유·관심` 탭)**: 툴바에 `⚙️ 한투연동`·`🔄 잔고동기화` 버튼 추가.
    - `⚙️ 한투 연동 설정` 모달: 상태 배지(`미연동` / `연동됨 (1234****-01)`), `App Key`, `App Secret`(`type=password`), `계좌번호 (10자리, 하이픈 자동 제거)`, `저장` / `연동 해제` / `닫기`, 안내문 `100% 조회 전용(주문 불가) · 키는 이 폰 내부에만 암호화 저장되며 외부로 전송되지 않습니다.`
    - `🔄 잔고동기화`: 한투 실잔고로 보유 목록 업데이트 — **기존 사용자의 `목표가 / 손절가 / 합계 제외` 체크는 종목코드 기준으로 보존**, 새 종목은 추가, 이전 한투 동기화 종목(`kis:true`) 중 잔고에서 사라진 종목(전량 매도 등)은 제거, 사용자가 직접 추가한 관심 종목은 유지. 상단 요약 카드에 **`예수금 {금액}원 · HH:MM 동기화`** 보조 줄 표시(`localStorage.leadingboard.kisSummary`에 캐시, 오류 시 ⚠️ 줄). 동기화 중에는 버튼 `🔄 동기화 중…` 비활성. 미연동 상태에서 누르면 설정 모달을 열어 안내.
  - 기존 v1.9 기능(4탭·보유·관심 CRUD·일괄 가져오기/내보내기·뉴스·일정 60초 자동갱신/페이지네이션/일정 카드·존차트·VWAP 겹침 수정·타점 요약 4칸·2번 차임벨·신호등·일별 기록·주기 5단계·한투 열기·조건식 3종)은 그대로 유지.
  - 버전 `versionCode 16` / `versionName "2.0"`.

## 로컬 빌드

JDK 17 + Android SDK(compileSdk 34) + Gradle 8.7:

```
gradle assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

## GitHub Actions

이 저장소의 GitHub 연결에는 `workflows` 권한이 없어 `.github/workflows/`에 파일을 직접 푸시할 수 없습니다. 워크플로 정의는 `ci/build-apk.yml`에 보관돼 있으니, Actions를 쓰려면 GitHub 웹에서 `.github/workflows/build-apk.yml`로 복사해 커밋하거나 `workflows` 권한이 있는 연결/토큰으로 푸시한 뒤 실행하세요.
