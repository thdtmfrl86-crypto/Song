# 오늘의 주도주 (Android)

`mini-apps/leading-board` 대시보드(네이버 증권 실시간 강세 테마·대장주)를 서버 없이 단독 실행하는 네이티브 Kotlin + WebView 앱입니다.

- 패키지: `com.seulgi.leadingboard` / 앱 이름: `오늘의 주도주`
- `MainActivity.kt`가 `AndroidBridge.requestLive()`로 네이버 증권 API를 백그라운드에서 직접 호출하고(WebView CORS 우회) 결과 JSON을 `window.onNativeData(...)`로 넘깁니다.
- UI는 `app/src/main/assets/index.html` (라이트/다크 자동, 카드 8개, 민트/청록 헤더의 티마 스타일 카드, 가로 SVG 캔들바, 상한가 노란 하이라이트+↑, 종목 상세 바텀시트, NXT 배지).
- v1.1: 주도 테마 8개(후보 50개 조회, 상위 36개 상세 병렬 조회), 상단 실시간 검색창(종목명·테마명), 자동 30초 새로고침 ON/OFF(기본 ON, 화면 비가시 시 일시정지, `localStorage` 저장), `1열 / 2열` 보기 전환(기본 2열, `localStorage` 저장, 넓은 화면은 자동 3~4열).

## 로컬 빌드

JDK 17 + Android SDK(compileSdk 34) + Gradle 8.7:

```
gradle assembleDebug
# 결과: app/build/outputs/apk/debug/app-debug.apk
```

## GitHub Actions

이 저장소의 GitHub 연결에는 `workflows` 권한이 없어 `.github/workflows/`에 파일을 직접 푸시할 수 없습니다. 워크플로 정의는 `ci/build-apk.yml`에 보관돼 있으니, Actions를 쓰려면 GitHub 웹에서 `.github/workflows/build-apk.yml`로 복사해 커밋하거나 `workflows` 권한이 있는 연결/토큰으로 푸시한 뒤 실행하세요.
