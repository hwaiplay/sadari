# Mac mini GitHub Actions 운영 배포

이 문서는 2026-11-07 기준 Mac mini 단일 서버 배포 절차를 설명합니다. MySQL과 Redis,
Spring Boot, 영구 파일 저장소는 같은 Mac mini에서 실행하고 외부 접근은 Tailnet으로 제한합니다.
`master` 브랜치에 애플리케이션 또는 운영 배포 파일을 push하면 다음 순서로 배포됩니다. 문서만 바뀌거나
개발 데이터베이스 수동 워크플로만 바뀐 push는 운영 CI/CD에서 제외합니다.

1. Java 17과 Node.js 24 환경에서 프론트엔드를 포함한 WAR를 한 번 빌드합니다. 게시 대상 실행에서는 비어 있지 않은 WAR가 정확히 한 개인지 확인하고 Actions 아티팩트로 전달합니다.
2. 검증 작업이 반환한 아티팩트 ID로 같은 실행의 WAR를 내려받고 전송 무결성을 검증합니다. `Dockerfile`의 `ci-runtime` 대상으로 AMD64와 ARM64 이미지를 생성해 `ghcr.io/<owner>/<repository>`에 커밋 SHA와 `latest` 태그로 올립니다.
3. Mac mini 자체 실행기가 공개 운영 변수와 `mac-production` 비밀값으로 배포 파일을 설치합니다.
4. Mac mini가 새 이미지를 pull하고 기존 MySQL·Redis Docker 네트워크에 애플리케이션을 연결합니다.
5. `http://127.0.0.1:<APP_PORT>/` 응답을 최대 2분 동안 확인하고 실패하면 직전 이미지로 복구합니다.

공개 운영 값과 애플리케이션 비밀값은 GitHub 저장소의 `mac-production` Environment에서 관리합니다.
MySQL과 Redis 비밀번호는 Mac mini의 권한이 제한된 파일에만 저장합니다.

## 검증 산출물 재사용

CI는 `verify` 작업에서 만든 WAR를 `publish` 작업에 전달합니다. 내려받은 `sadari.war`만 빌드 컨텍스트에 넣고 `ci-runtime` 대상을 선택하므로 이미지 생성 중에는 npm과 Gradle을 실행하지 않습니다. 이미지에 복사하는 WAR는 두 아키텍처에서 같고 실행용 JRE 베이스 이미지만 각 아키텍처에 맞게 선택합니다.

- Pull Request는 기존 통합 빌드 검증만 수행하며 WAR 업로드, 이미지 게시와 자체 실행기 배포를 수행하지 않습니다.
- 아티팩트 이름에는 실행 ID와 시도 번호를 포함하고, 후속 작업은 이름 대신 검증 작업이 반환한 ID를 사용합니다. 실패 작업만 재실행해도 현재 시도 번호로 아티팩트 이름을 새로 추측하지 않습니다.
- WAR 누락·빈 파일·복수 파일, 잘못된 아티팩트 ID, 다운로드 실패 또는 다이제스트 불일치는 이미지 게시 전에 실행을 중단합니다. 보존 기간이 지나 아티팩트를 내려받을 수 없으면 전체 워크플로를 다시 실행해 WAR부터 생성합니다.
- 압축된 WAR의 중복 압축 비용을 줄이기 위해 아티팩트 압축 수준은 `0`, 보존 기간은 `7`일로 고정합니다. 새 Secret 또는 Variable 등록은 필요하지 않습니다.
- 이미지 생성 경로에 대상 아키텍처의 실행 명령이 없어 CI의 QEMU 설치 단계를 제거했습니다. 별도 네이티브 라이브러리나 `RUN` 명령을 추가하면 아키텍처별 실행 검증과 에뮬레이션 필요 여부를 다시 확인합니다.
- 직접 소스로 이미지를 만들 때는 기존처럼 저장소 루트에서 `docker build -t sadari-app:local .`을 실행합니다. 기본 마지막 대상인 `runtime`은 프론트엔드와 백엔드를 빌드하며 `ci-runtime`의 WAR 입력을 요구하지 않습니다.
- 최초 적용 시 두 이미지 안의 `/app/sadari.war` 해시를 검증 산출물과 대조하고, 각 플랫폼의 Java 17 실행 및 기존 HTTP 헬스 체크를 확인합니다. 이미지 태그, 환경 주입, 업로드 볼륨과 헬스 체크 실패 시 이전 이미지 복구 절차는 동일합니다.

변경 근거와 적용 전 측정값, 미검증 범위는 [Docker 배포 빌드 중복 제거](performance/docker-deployment-build-optimization.md)에 정리했습니다. 이번 리팩토링의 원격 워크플로 실행과 운영 배포는 아직 수행하지 않았습니다.

## Actions Secrets

`GITHUB_TOKEN`은 Actions 실행 시 GitHub가 자동 발급하므로 직접 등록하지 않습니다. 이 토큰은
워크플로의 GHCR 이미지 push와 Mac mini의 동일 저장소 이미지 pull에 사용됩니다.

## mac-production Environment Secrets

다음 값은 `Settings > Environments > mac-production > Environment secrets`에서 관리합니다. 배포할 때
자체 실행기가 Mac mini의 `secrets/app.env`와 Firebase 서비스 계정 파일을 소유자 전용 권한으로 갱신합니다.

| 이름 | 용도 |
| --- | --- |
| `JWT_SECRET` | JWT 서명 비밀키 |
| `KAKAO_REST_API_KEY` | Kakao 로그인과 도서 검색 서버 키 |
| `KAKAO_JAVASCRIPT_KEY` | Kakao 브라우저 SDK 키 |
| `KAKAO_NATIVE_APP_KEY` | Kakao 네이티브 앱 키 |
| `GOOGLE_TRANSLATION_API_KEY` | Cloud Translation API 서버 키 |
| `GOOGLE_BOOKS_API_KEY` | Google Books API 서버 키 |
| `FIREBASE_WEB_API_KEY` | Firebase Web App API 키 |
| `FIREBASE_WEB_AUTH_DOMAIN` | Firebase Web App 인증 도메인 |
| `FIREBASE_WEB_PROJECT_ID` | Firebase 프로젝트 식별자 |
| `FIREBASE_WEB_STORAGE_BUCKET` | Firebase Storage 버킷 식별자 |
| `FIREBASE_WEB_MESSAGING_SENDER_ID` | Firebase Messaging 발신자 식별자 |
| `FIREBASE_WEB_APP_ID` | Firebase Web App 식별자 |
| `FIREBASE_VAPID_PUBLIC_KEY` | Firebase Web Push 공개키 |
| `FIREBASE_SERVICE_ACCOUNT_JSON` | Firebase Admin 서비스 계정 JSON 원문 |

`FIREBASE_CREDENTIALS_PATH`는 워크플로가 컨테이너 내부 경로로 고정합니다. 로컬 파일 저장소를 사용하므로
S3 접근키는 배포 환경에 전달하지 않습니다.

## Mac mini 인프라 환경변수

다음 값은 Actions Secret이 아니라 Mac mini 배포 폴더의 `secrets/infra.env`에 저장합니다. 파일 권한은
소유자 읽기·쓰기만 허용하고 실제 값은 저장소와 배포 로그에 기록하지 않습니다.

| 이름 | 기본값 | 용도 |
| --- | --- | --- |
| `DB_URL` | Docker 내부 MySQL 주소 | 애플리케이션의 MySQL JDBC 연결 주소 |
| `DB_USERNAME` | `sadari_app` | 운영 스키마 전용 MySQL 계정 |
| `DB_PASSWORD` | 필수 | 운영 스키마 전용 MySQL 비밀번호 |
| `REDIS_HOST` | `sadari-redis` | Docker 내부 Redis 서비스 이름 |
| `REDIS_PORT` | `6379` | Docker 내부 Redis 포트 |
| `REDIS_PASSWORD` | 필수 | Redis 기본 사용자 인증 비밀번호 |

## Actions Variables

아래 값은 비밀정보가 아니며 등록하지 않으면 표의 기본값이 사용됩니다.

| 이름 | 기본값 | 용도 |
| --- | --- | --- |
| `FRONT_DOMAIN` | 필수 | Tailnet 또는 Cloudflare에서 접속하는 프론트 HTTPS Origin |
| `BACK_DOMAIN` | 필수 | Tailnet 또는 Cloudflare에서 접속하는 백엔드 HTTPS Origin |
| `DEPLOY_ROOT` | `/Users/<username>/sadari` | 자체 실행기가 배포 파일과 영구 업로드를 관리하는 폴더 |
| `INFRA_NETWORK` | `sadari-mac-infra_default` | MySQL과 Redis가 연결된 외부 Docker 네트워크 |
| `APP_PORT` | `8080` | Tailscale Serve가 전달할 Mac mini 로컬 애플리케이션 포트 |
| `DB_CONNECTION_TIMEOUT` | `5000` | DB 포화 시 요청 스레드가 대기할 최대시간(ms) |
| `DB_MINIMUM_IDLE` | `2` | Hikari 최소 유휴 커넥션 수 |
| `DB_MAXIMUM_POOL_SIZE` | `10` | Hikari 최대 커넥션 수 |
| `USER_MENU_CACHE_SECONDS` | `60` | 언어별 사용자 메뉴 트리의 서버 메모리 캐시 시간(초) |
| `SPA_DOCUMENT_CACHE_SECONDS` | `10` | 공개 SPA 문서의 CDN 공유 캐시 시간(초) |
| `HTTP_CONNECT_TIMEOUT_MILLIS` | `3000` | 외부 HTTP 서버 연결 제한시간(ms) |
| `HTTP_READ_TIMEOUT_MILLIS` | `5000` | 외부 HTTP 서버 응답 제한시간(ms) |
| `GOOGLE_TRANSLATION_LOCK_SECONDS` | `30` | 번역 Redis 잠금 만료 및 최대 대기시간(초) |
| `BOOK_COVER_COLOR_CACHE_SECONDS` | `900` | 표지 대표 RGB 캐시 유효시간(초), 0 이하는 캐시 저장 생략 |
| `BOOK_COVER_COLOR_CACHE_MAX_ENTRIES` | `256` | 프로세스별 표지 RGB 캐시 최대 항목 수, 0 이하는 캐시 저장 생략 |
| `ASYNC_CORE_POOL_SIZE` | `4` | 푸시·좋아요 후처리 실행기의 기본 스레드 수 |
| `ASYNC_MAX_POOL_SIZE` | `8` | 비동기 후처리 실행기의 최대 스레드 수 |
| `ASYNC_QUEUE_CAPACITY` | `100` | 비동기 후처리 실행기의 최대 대기 작업 수 |
| `JWT_ACCESS_TOKEN_SECONDS` | `1800` | Access Token 유효시간(초) |
| `JWT_REFRESH_TOKEN_SECONDS` | `2592000` | Refresh Token 유효시간(초), 재발급 시점부터 30일 |
| `JWT_REFRESH_ROTATION_GRACE_SECONDS` | `10` | 다중 탭 동시 재발급을 동일 회전 결과로 처리하는 유예시간(초) |
| `WITHDRAWAL_HARD_DELETE_WAIT_DAYS` | `30` | 영구 탈퇴 신청 후 회원 데이터를 물리 삭제하기까지의 유예기간(일) |
| `TIMER_ATTENDANCE_MIN_SECONDS` | `600` | 하루 독서 출석 인정에 필요한 최소 누적 시간(초) |
| `TIMER_MAX_SESSION_SECONDS` | `28800` | 단일 독서 타이머 세션과 목표시간 알림에 적용하는 최대 시간(초) |
| `TIMER_ZONE_ID` | `Asia/Seoul` | 일별 독서 시간과 주간 출석 경계를 계산하는 시간대 |
| `TIMER_DETAIL_RETENTION_DAYS` | `365` | 완료된 독서 타이머 세션 상세 보존기간(일) |
| `BOOK_SEARCH_CACHE_HIT_RATE_LIMIT_PER_MINUTE` | `300` | 회원별 60초 캐시 적중 도서 검색 요청 한도 |
| `BOOK_SEARCH_CACHE_MISS_RATE_LIMIT_PER_MINUTE` | `60` | 회원별 60초 캐시 미적중 도서 검색 요청 한도 |
| `BOOK_SEARCH_RATE_LIMIT_PER_DAY` | `200` | 캐시 미적중 시 차감하는 회원별 24시간 외부 도서 검색 실제 호출 한도 |
| `BOOK_SEARCH_PROVIDER_CALL_LIMIT_PER_DAY` | `27000` | 공급자별 앱 전체 24시간 외부 도서 검색 실제 호출 보호 한도 |
| `BOOK_SEARCH_CACHE_TTL_SECONDS` | `600` | 사용자와 연결하지 않은 도서 검색 결과 Redis 캐시 유효시간(초) |
| `BOOK_SEARCH_POPULAR_KEYWORD_WINDOW_DAYS` | `7` | 인기 검색어 점수 합산과 회원별 동일 검색어 중복 제한 기간(일) |
| `BOOK_SEARCH_POPULAR_KEYWORD_MIN_USER_COUNT` | `3` | 인기 검색어 공용 화면 노출에 필요한 최소 고유 회원 수 |
| `BOOK_SEARCH_POPULAR_KEYWORD_MAX_SIZE` | `10` | 검색 화면에 전달할 인기 검색어 최대 건수 |
| `MULTIPART_MAX_FILE_SIZE` | `10MB` | 단일 업로드 파일 제한 |
| `MULTIPART_MAX_REQUEST_SIZE` | `21MB` | 전체 multipart 요청 제한 |
| `UPLOAD_MAX_IMAGE_BYTES` | `10485760` | 디코딩 전 이미지 최대 바이트 수 |
| `UPLOAD_MAX_IMAGE_PIXELS` | `20000000` | 이미지 최대 전체 픽셀 수 |
| `UPLOAD_MAX_IMAGE_DIMENSION` | `8192` | 이미지 한 변의 최대 픽셀 수 |
| `COOKIE_SECURE` | `true` | HTTPS 쿠키 전용 여부 |
| `COOKIE_SAME_SITE` | `None` | 인증 쿠키 SameSite 정책 |
| `FIREBASE_CREDENTIALS_PATH` | 필수 | Firebase 서비스 계정 자격증명 파일 경로 |
| `SCHEDULER_ENABLED` | `true` | 운영 스케줄러 실행 여부 |
| `SCHEDULER_MAX_SIZE` | `100` | 한 번의 스케줄 실행 최대 처리 건수 |
| `ALIM_DELETE_RETENTION_DAYS` | `30` | 사용자가 삭제한 알림을 물리 삭제하기 전 보존기간(일) |
| `SERVER_PORT` | `8080` | Spring 서버 포트 |
| `LOGGING_LEVEL_ROOT` | `info` | 루트 로그 레벨 |
| `LOGGING_LEVEL_APP` | `info` | 프로젝트 패키지 로그 레벨 |
| `APP_LOG_SLOW_REQUEST_MILLIS` | `1000` | API 지연 경고 기준(ms), GitHub Actions Variable |
| `COMPLAINT_RESULT_MAX_SIZE` | `5` | 한 번의 팝업에 표시할 미확인 신고 조치 결과 최대 건수 |

## 프로필 고정 설정

- 로그인 유지 기간의 기준은 [계정 및 인증 정책](policies/account-auth-policy.md)의 JWT 절입니다. 로컬 `loc` 프로필도 Refresh Token 유효시간을 `2592000`초로 설정합니다.
- `mac-production` Environment 또는 저장소 Variables에 `JWT_REFRESH_TOKEN_SECONDS`가 이미 등록되어 있으면 기본값보다 우선하므로 `2592000`으로 변경한 뒤 배포합니다. 새 설정은 로그인 또는 성공한 재발급부터 JWT, Cookie와 Redis 세션에 반영되며 이미 만료된 세션은 다시 로그인해야 합니다.
- 배포 후 로그인 또는 재발급 응답의 Refresh Token Cookie Max-Age와 해당 Redis 세션 TTL이 30일인지 확인합니다. 토큰 원문은 로그에 기록하지 않습니다. 이전 설정으로 되돌릴 때는 `JWT_REFRESH_TOKEN_SECONDS=86400`으로 배포하며, 이미 발급된 토큰의 만료시간은 소급 변경되지 않습니다.
- 운영 애플리케이션은 외부 Docker 네트워크의 `sadari-mysql:3306`과 `sadari-redis:6379`에 직접 연결합니다.
  비밀번호와 Redis 인증값은 Mac mini의 `secrets/infra.env`에서만 주입합니다.
- 운영 애플리케이션용 MySQL과 Redis 포트는 Mac mini의 루프백에만 게시합니다. 별도로 격리한 개발
  데이터베이스는 Tailscale Serve의 비공개 TCP 전달로 Tailnet에만 공개하고, 허용한 개발자 장치별
  전용 계정에는 개발 데이터베이스 권한만 부여합니다. 공유기 포트포워딩은 사용하지 않습니다.
- 로컬 `loc` 프로필은 운영 데이터베이스 대신 격리한 개발 데이터베이스를 사용합니다. 개발용 스키마는
  운영 스키마 구조와 필수 기준정보만 복사하며 사용자 활동 데이터는 복사하지 않습니다. 접속 비밀번호는
  Git에서 제외한 로컬 설정 또는 환경변수에만 저장합니다.
- 운영 파일 저장소는 컨테이너의 `/app/uploads`이고 Mac mini 배포 폴더의 `uploads`와 연결됩니다.
  `application-prod.yml`이나 GitHub Actions에는 Mac 사용자별 절대 경로를 하드코딩하지 않습니다.
- Tailnet 장치에서 로컬 OAuth를 검증할 때는 `application-loc.yml`의 `domain.front`와
  `domain.back` 기본값을 같은 `https://<tailscale-device>.<tailnet>.ts.net` 주소로 설정하고
  `app.cookie.secure=true`, `app.cookie.same-site=Lax`를 사용합니다.
- `application-loc.yml`의 `domain.local-front`는 localhost 로그인 완료 후 이동할 Vite 주소인
  `http://localhost:5173`으로 고정합니다.
- `loc` 프로필은 `/api/oauth/local-login?userNumb=<test-user-number>` 간편 로그인 URL을 제공합니다.
  활성 회원만 DB 원본 권한으로 로그인시키며 비활성화, 영구 탈퇴 대기 및 이용정지 회원은 상태 변경 없이
  차단합니다. 해당 Controller와 Service는 `loc` 프로필이 활성화되고 운영 프로필은 비활성화된 경우에만
  등록되므로 두 프로필이 잘못 함께 활성화되더라도 운영 환경에는 Endpoint가 생성되지 않습니다.
- Vite 개발 서버는 `application-loc.yml`의 `domain.proxy=http://127.0.0.1:8080`을 읽어 `/api` 요청을
  로컬 Spring 서버로 전달합니다. Vite는 Tailscale Serve 대상과 동일한 `127.0.0.1:5173`에 고정되며,
  포트가 이미 사용 중이면 다른 포트로 이동하지 않고 시작에 실패하여 잘못된 프록시 연결을 차단합니다.
- Vite 개발 프록시는 원래 브라우저 Host를 `X-Forwarded-Host`로 전달합니다. 로컬 로그인 Controller는
  이 값을 허용 주소 선택에만 사용하여 localhost 요청은 `domain.local-front`, 그 외 loc 요청은
  설정된 `domain.front` 호스트와 일치할 때만 Tailnet 주소로 이동시킵니다. 그 외 Host에서는 회원 조회와
  세션 발급을 시작하지 않으며 요청값으로 임의 리다이렉트 주소를 받지 않습니다.
- Vite Host 허용 목록에는 `domain.front`의 Tailnet 호스트만 추가하여 휴대폰 요청을 허용하고 임의 Host
  헤더 요청은 차단합니다.
- Vite의 내부 전달에서는 브라우저의 개발 Origin을 제거하여 POST와 PUT 요청이 외부 CORS 요청으로
  오인되지 않게 하며, Spring은 `domain.back`의 Tailscale 기본값으로 OAuth 콜백 URI를 생성합니다.
- 프런트엔드는 HTTPS를 사용하는 `*.ts.net` 개발 주소에서도 서비스워커를 등록하여 Tailnet 장치의
  PWA 설치와 오프라인 앱 셸 검증을 허용합니다.
- 카카오 개발자 콘솔의 Redirect URI에는
  `https://<tailscale-device>.<tailnet>.ts.net/api/oauth/callback/kakao`를 등록해야 합니다.
- `application-prod.yml`의 기본 `DB_URL`은 Docker 내부 MySQL 주소를 사용하며 `secrets/infra.env`로
  환경별 값을 덮어쓸 수 있습니다.
- 로컬과 운영의 `book.search.url`은 종료된 네이버 도서 API의 대체 공급자인 카카오 도서 검색
  `https://dapi.kakao.com/v3/search/book`으로 고정하며 인증에는 `secrets/app.env`의
  `KAKAO_REST_API_KEY`를 사용합니다.
- Google 번역은 `GOOGLE_TRANSLATION_API_KEY`가 있을 때 활성화하고, 키가 없으면 기존 번역 캐시만 표시하며 신규 번역 버튼은 숨깁니다. 영어 설정의 도서 검색에는 `GOOGLE_BOOKS_API_KEY`가 필요하며 키가 없으면 외부 요청 없이 검색 실패 응답을 반환합니다.
- 번역 잠금 시간은 외부 HTTP 연결·응답 제한시간과 짧은 DB 저장 시간을 합한 시간보다 여유 있게 설정합니다. 작업이 잠금 만료를 넘으면 중복 외부 호출 가능성이 있지만 월간 사용량 예약은 계속 적용되고, 저장 직전 권한·원문·기존 캐시를 다시 확인합니다.
- 비동기 실행기는 기본 스레드 수가 최대 스레드 수를 넘지 않게 설정합니다. 실행기가 포화되면 새 푸시를 요청 스레드에서 대신 전송하지 않고 생략하며, 이미 커밋된 알림센터 기록과 사용자 응답은 유지합니다. 자동 푸시 재처리는 제공하지 않습니다.
- Google Cloud Console의 `API 및 서비스 > 사용자 인증 정보`에서 `sadari-translation-server` 값은 `GOOGLE_TRANSLATION_API_KEY`, `sadari-books-server` 값은 `GOOGLE_BOOKS_API_KEY`에 각각 등록합니다.
- Google 번역은 Cloud Translation Basic v2 서버 주소를 사용하고 앱 전체 월간 신규 번역을 500,000 유니코드 코드 포인트로 고정합니다. 월간 경계는 Google 쿼터 기준 시간대와 맞추며, Redis에서 사용량을 확인할 수 없으면 신규 Google 호출을 중단합니다.
- 운영 도서 검색은 한국어 Kakao에서 최대 50권, 영어 Google Books에서 최대 40권을 조회하며 캐시 적중 300회·미적중 60회의 회원별 60초 제한, 회원별 일간 제한, 공급자별 앱 전체 실제 호출 제한과 10분 공용 캐시를 Redis에서 관리합니다.
- 도서 인기 검색어는 최근 7일의 일별 Redis 점수를 합산하고 동일 회원의 같은 검색어를 기간 내 한 번만 반영하며 최소 3명 이상인 상위 10건을 제공합니다.
- 운영의 `book.search.popular-keyword-user-dedup-enabled`는 순위 조작 방지를 위해 `true`로 고정하며 환경변수로 노출하지 않습니다.
- 로컬의 `book.search.popular-keyword-user-dedup-enabled`는 한 계정의 반복 검색으로 화면을 검증할 수 있도록 `false`를 사용하고 최소 노출 인원은 `1`로 설정합니다.
- `BOOK_SEARCH_PROVIDER_CALL_LIMIT_PER_DAY` 기본값은 카카오 도서 검색 일일 30,000건 중 3,000건을 장애 대응과 운영 확인용으로 남기는 `27,000`입니다.
- 도서 검색 제한값, 캐시 유효시간과 인기 검색어 집계 기준은 공개 가능한 운영 정책이므로 Actions Variables로 관리합니다. Redis가 검색 제한을 확인할 수 없으면 외부 호출을 중단하고 인기 검색어 집계나 조회만 실패하면 일반 도서 검색은 유지합니다.
- `application-loc.yml`은 운영과 동일하게 `withdrawal.hard-delete-wait-days`를 `30`으로 설정하고
  `withdrawal.hard-delete-test-enabled`를 `false`로 설정합니다.
- `application-loc.yml`은 Git에서 제외되므로 각 개발 환경의 로컬 파일에 위 두 값을 직접 유지해야 합니다.
- Tailnet OAuth 검증용 `application-loc.yml`은 공유 DB의 삭제 위험을 차단하도록
  `scheduler.enabled=false`를 사용합니다.
- 영구 탈퇴 테스트 스케줄러가 필요한 경우에는 격리된 로컬 DB를 연결한 뒤에만 일시적으로
  `scheduler.enabled=true`, `withdrawal.hard-delete-wait-days=0`, `withdrawal.hard-delete-test-enabled=true`를 사용하고 검증 후 기본값으로 복구해야 합니다.
- `application-prod.yml`은 `withdrawal.hard-delete-test-enabled`를 `false`로 고정합니다.
  이 값은 GitHub Actions 환경변수로 노출하지 않으므로 운영 배포에서 로컬 테스트 스케줄러를
  활성화할 수 없습니다.
- 독서 모임의 종료 회차 확정 스케줄은 로컬과 운영에서 매분 실행하도록 고정합니다.
  `scheduler.round-completion-cron`은 서비스 내부 일자 경계 처리를 빠르게 확정하기 위한 값이며
  운영 중 임의 변경 대상이 아니므로 Actions Variable이나 Secret으로 노출하지 않습니다.
- 운영 유예기간은 `영구 탈퇴 데이터 삭제_처리 대기 일수` Actions Variable로 조정할 수 있으며,
  등록하지 않으면 30일을 사용합니다.
- 사용자 앱과 로컬 전용 관리자 앱의 `application-loc.yml`에 있는 `complaint.auto-action` 임계치는 기능 검증을 위해 독후감, 댓글, 프로필 사진, 배경사진 및 한줄소개 모두 `1`건으로 고정합니다.
- 운영 배포하는 사용자 앱의 `application-prod.yml`에는 같은 다섯 대상의 임계치를 모두 `5`건으로 고정합니다.
  이 값은 운영 중 임의 변경으로 조치 기준이 달라지지 않도록 Actions Variable이나 Secret으로 노출하지 않습니다.
- 로컬과 운영의 `complaint.evidence.retention-days`는 `180`, `cleanup-batch-size`는 `100`,
  증거 정리 스케줄은 매일 `04:20`으로 고정합니다. 미처리 신고와 연결된 증거는 보존하고,
  연결된 신고가 모두 종결된 뒤 최근 처리일로부터 180일이 지난 증거만 물리 삭제합니다.
  이 값들은 신고 감사 정책의 일부이므로 Actions Variable이나 Secret으로 노출하지 않습니다.
- 자동 조치 및 증거 보관 기능을 배포하기 전에 `scripts/db/mysql/01-create.sql`의
  신고 이력, 자동 조치 이력, 관리자 전용 이미지 증거 테이블과
  `승인된 비공개 기준정보 패키지`의 신고 조치 결과, 신고 처리 결과, 신고 대상 유형 공통코드를 먼저 반영합니다.

## Mac mini 사전 조건

- Docker Desktop과 Docker Compose v2가 실행 중이어야 합니다.
- MySQL과 Redis 인프라 Compose 프로젝트가 먼저 실행되고 MySQL 상태가 `healthy`여야 합니다.
- GitHub Actions 자체 실행기를 `self-hosted`, `macOS`, `ARM64`, `sadari-prod` 라벨로 등록해야 합니다.
- 공개 저장소의 Pull Request는 GitHub 제공 실행기에서만 검증합니다. 자체 실행기 배포 작업은 기본 브랜치
  push와 `master`를 선택한 저장소 권한 보유자의 수동 실행에만 반응하도록 유지하고 외부 기여자의 워크플로 실행 승인을
  저장소 설정에서 요구합니다.
- Mac mini의 시스템 잠자기는 비활성화하고 정전 후 자동 재시작을 활성화합니다.
- Tailscale은 무인 실행 상태를 유지하고 HTTPS 서비스 주소는 Tailnet 구성원만 접근하도록 설정합니다.
- PWA와 Secure Cookie, Firebase Web Push는 Tailscale Serve가 제공하는 HTTPS 주소를 사용합니다.

## 격리 개발 데이터베이스 재구축

저장소의 `Actions > Provision development database > Run workflow`에서 수동으로만 실행합니다. `recreate`를
선택한 경우 확인 문구에 `RECREATE sadari_dev`를 입력하고, Mac mini와 접속을 허용할 두 개발 장치의
Tailscale IPv4 주소를 각각 입력합니다. 이 작업은 운영 데이터베이스를 읽기 원본으로만 사용하고 기존
`sadari_dev` 데이터베이스를 삭제한 뒤 다시 만듭니다.

기존 개발 데이터는 유지하고 Tailscale의 Docker 중계 계정만 복구할 때는 `repair-access`를 선택하고
`REPAIR sadari_dev`를 입력합니다. 이 동작은 개발 스키마나 테이블 데이터를 다시 만들지 않습니다.

워크플로는 운영 스키마 구조 전체, 공통 저장 함수와 프로시저, 승인된 13개 기준정보 영역만 복사합니다.
사용자 활동 데이터는 복사하지 않습니다. 복사 후에는 각 기준정보의 원본·개발 행 수와 테이블 체크섬,
전체 스키마 수, 루틴 수, 허용 계정 수를 비교합니다. 하나라도 다르면 실패 처리합니다.

MySQL은 Mac mini의 루프백에만 게시하고 Tailscale Serve가 같은 3306 포트를 Tailnet 안으로 전달합니다.
개발 계정은 두 개발 장치의 Tailscale 주소별 계정과 내부 전달용 로컬 계정으로 나누어 만들고, 모두 개발
데이터베이스에 필요한 조회·등록·수정·삭제·루틴 실행 권한만 부여합니다. Tailscale Serve가 Mac의 루프백을
거쳐 Docker 컨테이너로 전달할 때는 MySQL에 Docker 게이트웨이가 접속 원본으로 보이므로, 현재 인프라
네트워크에서 이 게이트웨이 주소를 읽어 정확히 한 주소만 내부 전달 계정에 추가합니다. 비밀번호 원문은
워크플로 입력이나 로그에 전달하지 않고 기존 운영 애플리케이션 계정의 인증값을 복사합니다.

## 독서 타이머 8시간 및 목표 알림 배포

- 애플리케이션 배포 전에 `scripts/db/mysql/01-create.sql`의 중요도 순서대로 독서 타이머 세션을 재구성해야 합니다. 기존 테이블 끝에 컬럼을 단순 추가하지 않습니다.
- 유지보수 창에서 애플리케이션을 중지하고 DB 스냅샷을 만든 뒤, 교체 테이블을 기준 DDL로 생성해 기존 10개 컬럼을 명시적으로 복사합니다. 신규 알림 목표 독서 시간 초, 목표시간 알림 예정 일시, 알림 발송 일시는 기존 세션에 `NULL`로 둡니다.
- 원본과 교체 테이블의 전체 행 수, 사용자별 활성 세션 수, 확정 독서 시간 초 합계, FK 및 인덱스를 대조한 뒤 원자적 이름 교환으로 전환합니다. 검증 전 원본 테이블을 삭제하지 않습니다.
- 재구성된 테이블에는 업무 조회 최적화 인덱스 (독서 타이머 상태 코드, 알림 발송 일시, 목표시간 알림 예정 일시, 독서 타이머 세션 번호)`가 있어야 합니다.
- `승인된 비공개 기준정보 패키지`를 적용해 독서 타이머 기간 초과 스케줄러 분류값과 알림 템플릿을 등록합니다. 기존 동일 코드의 관리자 문구와 사용 여부는 덮어쓰지 않습니다.
- GitHub Actions Variable `TIMER_MAX_SESSION_SECONDS`를 별도로 등록했다면 `28800`으로 변경합니다. 기존 `14400` 값이 남아 있으면 화면과 서버가 8시간 설정을 거부합니다.

## 기기별 인증 세션 전환

`sid` 기반 기기별 세션을 처음 배포할 때는 기존 사용자별 단일 Refresh Token 키와 새 세션 키가 일시적으로 함께 존재할 수 있습니다.

1. 모든 애플리케이션 인스턴스를 새 버전으로 교체하고 구버전 인스턴스가 요청을 처리하지 않는지 확인합니다.
2. `sid`가 없는 기존 JWT는 새 버전에서 인증할 수 없으므로 사용자가 한 번 다시 로그인할 수 있음을 배포 공지와 점검 항목에 포함합니다.
3. Redis에서 `SCAN`을 사용해 구형 `auth:refresh:*` 키의 존재와 TTL을 확인합니다. 운영 Redis에서 전체 키를 한 번에 조회하는 `KEYS` 명령은 사용하지 않습니다.
4. 구형 키의 TTL이 남아 있으면 자연 만료를 기다릴 수 있습니다. 즉시 정리해야 하면 구버전 인스턴스 종료를 확인한 뒤 `UNLINK`를 사용해 비동기로 삭제합니다.
5. 새 로그인 후 `auth:session:{sid}`, `auth:user:sessions:{userNumb}`, `auth:user:nick:{userNumb}`와 `auth:user:status:{userNumb}`가 생성되는지 확인합니다.
6. 현재 디바이스 로그아웃은 현재 `auth:session:{sid}`만 제거하고, 전체 디바이스 로그아웃은 회원별 Set에 연결된 모든 세션을 제거하는지 확인합니다.

현재 버전은 구형 `auth:refresh:{userNumb}`를 읽거나 생성하지 않으며 새 로그아웃 처리에서도 해당 키를 삭제하지 않습니다. 구버전과 새 버전을 동시에 운영하는 동안 구형 키를 먼저 삭제하면 구버전 사용자의 재발급이 실패하므로 배포 순서를 지켜야 합니다.

## 최초 설정 순서

1. Mac mini에 저장소 전용 자체 실행기를 설치하고 `sadari-prod` 라벨을 추가합니다.
2. `mac-production` Environment에 애플리케이션 비밀값과 Tailnet HTTPS Origin을 등록합니다.
3. `secrets/infra.env`에 MySQL과 Redis 연결값을 기록합니다.
4. Firebase 서비스 계정 파일을 `secrets/firebase-service-account.json`에 저장합니다.
5. 세 비밀 파일의 권한을 소유자 읽기·쓰기만 허용합니다.
6. 필요한 공개 Actions Variables를 등록합니다.
7. Tailscale Serve에서 HTTPS 요청을 `127.0.0.1:8080`으로 전달합니다.
8. 애플리케이션 또는 운영 배포 파일을 `master` 브랜치에 push하거나 Actions 화면에서 `Sadari CI/CD`를 수동 실행합니다.

현재 `SadariApplicationTests`는 Git에서 제외된 로컬 설정과 실제 DB/Redis를 요구하므로 CI에서
자동 실행하지 않습니다. 추후 Testcontainers나 독립 `application-test.yml`을 추가하면 워크플로의
`-x test`를 제거해 통합 테스트까지 배포 차단 조건으로 사용할 수 있습니다.

## 로컬 파일 저장소 설정

운영 환경의 영구 이미지는 배포 서버의 일반 디렉터리에 저장합니다. 애플리케이션은 서버 운영체제와 관계없이 컨테이너 내부의 `/app/uploads`를 사용하고, Docker Compose가 서버의 실제 디렉터리를 이 경로에 연결합니다. 브라우저에서 사용하는 `/uploads/{type}/{yyMMdd}/{uuid}.{ext}` 주소와 데이터베이스의 상대 객체 키는 변경하지 않습니다.

Mac mini의 기본 호스트 경로는 배포 폴더 아래의 `uploads`입니다. 컨테이너에는 `/app/uploads`로
연결되며 배포 이미지 교체나 컨테이너 재생성 후에도 파일이 유지됩니다.

Actions Variables에는 다음 값을 등록합니다.

| 이름 | 기본값 | 용도 |
| --- | --- | --- |
| `STORAGE_PROVIDER` | `local` | 운영 파일 저장소 구현 |
| `STORAGE_LOCAL_ROOT` | `/app/uploads` | 애플리케이션 컨테이너 내부의 공통 저장 경로 |
| `STORAGE_HOST_ROOT` | `./uploads` | Docker Compose 파일을 기준으로 한 서버의 실제 저장 경로 |
| `STORAGE_S3_BUCKET` | 없음 | S3를 선택할 때 사용하는 비공개 버킷 이름 |
| `STORAGE_S3_REGION` | `ap-northeast-2` | S3 버킷 리전 |
| `STORAGE_S3_ENDPOINT` | 빈 값 | S3 호환 저장소를 선택할 때 사용하는 API 주소 |
| `STORAGE_S3_PATH_STYLE_ACCESS` | `false` | S3 호환 저장소의 경로형 접근 사용 여부 |
| `AWS_ACCESS_KEY_ID` | 없음 | S3 인증 접근 키, 보호된 서버 환경 파일에 Secret으로 주입 |
| `AWS_SECRET_ACCESS_KEY` | 없음 | S3 인증 비밀 키, 보호된 서버 환경 파일에 Secret으로 주입 |

API 로그의 지연 기준은 loc와 prod에 공통 적용합니다. 두 프로필의 고정 로그 패턴은 `requestId`와 `jobId`를 표시합니다. 로그 조회, 보존 한계 및 복구 절차는 [사용자 서비스 운영 로그](operations/application-logging.md)를 참고합니다.

워크플로는 Mac mini 배포에서 `STORAGE_PROVIDER=local`, `STORAGE_LOCAL_ROOT=/app/uploads`를 고정합니다.
`STORAGE_HOST_ROOT` 기본값 `./uploads`는 배포 폴더 아래의 영구 디렉터리로 해석됩니다.

Windows에서 실행 중인 애플리케이션은 macOS의 `/Users/...` 경로를 직접 사용할 수 없습니다. Windows 로컬 실행은 Windows에서 접근 가능한 경로를 사용하고, Mac mini의 실제 디스크를 사용하려면 애플리케이션 컨테이너도 Mac mini에서 실행합니다.

사용자 애플리케이션과 관리자 애플리케이션을 같은 서버에서 실행하면 두 컨테이너가 동일한 `STORAGE_HOST_ROOT`를 연결해야 합니다. 서로 다른 장비의 로컬 디스크는 같은 경로 문자열만으로 파일을 공유하지 못합니다.

EC2에서 Mac mini로 전환할 때는 먼저 파일 쓰기를 중지하고 `~/sadari/uploads`의 내용을 Mac mini 업로드 디렉터리로 복사합니다. 파일 수와 전체 크기를 대조한 뒤 Mac mini 애플리케이션을 시작하고 기존 이미지 조회와 신규 업로드를 확인합니다. 검증이 끝나기 전에는 EC2 원본 폴더를 삭제하지 않습니다.

Garage나 S3 호환 저장소의 내부 데이터 디렉터리는 일반 파일 구조가 아니므로 직접 복사하지 않습니다. 기존 객체는 저장소 API를 통해 상대 객체 키를 보존하며 내보낸 뒤 파일 수와 크기를 검증합니다. 프로필 편집 중 생성되는 30분 임시 이미지는 공개 경로와 분리된 컨테이너 임시 디렉터리에 계속 저장하며 재배포 시 소실될 수 있습니다.

Mac mini 자동 배포는 로컬 저장소만 사용합니다. S3 호환 구현은 소스에 남아 있지만 다시 선택하려면
워크플로와 비밀값 전달 정책을 별도로 검토한 뒤 배포해야 합니다.

### 채팅 열람 상태와 알림 읽음 처리

채팅 열람 유효 시간은 로컬과 운영 설정의 `reading-club.chat-view-ttl-seconds`에서 초 단위로 관리하며 기본값은 15입니다. 화면은 3초마다 열람 상태를 갱신하므로 유효 시간은 갱신 주기보다 충분히 길게 유지합니다. Redis를 공유하는 서버들은 동일한 시각 기준과 설정을 사용해야 합니다. Redis 장애 시 알림 생략을 중단하고 일반 수신 조건으로 발송합니다.

배포 전 [초기 테이블 정의](../scripts/db/mysql/01-create.sql)의 알림 원본 채팅 번호 필드를 기존 데이터베이스에 먼저 반영합니다. 기존 알림은 원본 연결이 비어 있어도 조회할 수 있고, 해당 채팅방의 최신 메시지까지 읽으면 함께 읽음 처리합니다. 앱을 이전 버전으로 되돌려도 추가 필드는 유지할 수 있습니다.

표지 대표색 캐시는 사용자 정보와 원본 이미지를 저장하지 않고 검증된 표지 주소와 RGB만 프로세스 메모리에 보관합니다. 재시작 시 초기화되며 실패 결과는 캐시하지 않습니다. 현재 색상 코드는 요청마다 다시 조회합니다. 로컬 프로필은 같은 설정의 기본값을 사용합니다.

## 이지스 익명 장애 수집기 설정

수집기는 일반 실행에서 기본 비활성이며 활성화 시 `prod` 단독 프로필을 요구합니다. 설정은 공통 `application.yml`에서 아래 환경 변수로 읽습니다. 기본 Compose는 마지막 raw `env_file`로 호스트의 `secrets/aegis-collector.env`를 연결합니다. 일반 환경에서는 optional이지만 운영 CI의 `scripts/deploy-app.sh`는 파일 0600·상위 비밀 디렉터리 0700·활성값·출처·서비스·환경·HTTPS·전용 키 형식·라우트를 필수 검사합니다. 운영 파일이 없거나 비활성이면 현재 앱이나 설정을 변경하기 전에 실패합니다. 수집 키 파일은 CI가 만들거나 덮어쓰거나 아티팩트에 넣지 않습니다. 출처·라우트 등록·실제 전달 검증은 별도 운영 근거가 필요하며 값 자체를 로그에 출력하지 않습니다.

| 환경 변수 | 기본값 | 구분·등록 위치와 용도 |
| --- | --- | --- |
| `AEGIS_COLLECTOR_ENABLED` | `false` | Variable, 별도 운영 환경에서만 명시적 활성화 |
| `AEGIS_COLLECTOR_ENDPOINT` | 빈 값 | Variable, HTTPS의 고정 수신 API 주소 |
| `AEGIS_COLLECTOR_WEBHOOK_KEY` | 빈 값 | Secret, 보호된 서버 환경 또는 비밀 저장소에서만 주입하는 전용 hex 64자 키 |
| `AEGIS_COLLECTOR_SOURCE` | `SADARI` | Variable, 수신기에 사전 등록할 출처 |
| `AEGIS_COLLECTOR_SERVICE` | `sadari-api` | Variable, 수신기에 사전 등록할 서비스 |
| `AEGIS_COLLECTOR_ENVIRONMENT` | `prod` | Variable, 활성화 시 운영 환경만 허용 |
| `AEGIS_COLLECTOR_ALLOWED_ROUTES` | 빈 값 | Variable, 쉼표로 구분한 서버 매핑 패턴. 활성화 시 한 개 이상이며 수신기에도 동일 등록 |
| `AEGIS_COLLECTOR_QUEUE_CAPACITY` | `32` | Variable, 대기 건수 1~256. 진행 중 한 건은 별도 |
| `AEGIS_COLLECTOR_CONNECT_TIMEOUT_MILLIS` | `1000` | Variable, 연결 제한 1~10000ms |
| `AEGIS_COLLECTOR_REQUEST_TIMEOUT_MILLIS` | `2000` | Variable, 헤더 수신까지 전체 제한. 연결 제한 이상이며 최대 30000ms |

실제 값은 `.env.example`에 넣지 않습니다. 운영에서는 TLS와 전용 네트워크를 확인하며 loopback HTTP 예외는 격리된 대역 테스트에만 사용합니다. 수집 키와 조회·승인 토큰은 분리합니다. 입력 정보 제한·등록 사전 조건·유실·검증·중단과 복구 절차는 [익명 HTTP 장애 수집기](operations/aegis-collector.md)를 따릅니다.

## 수집 설정을 유지하는 배포와 복구

2026년 12월 8일 배포 파일 보완 기준입니다. 기존 검증 WAR 아티팩트 재사용·`ci-runtime` 이미지 게시 구조를 유지하고 배포만 `scripts/deploy-app.sh DEPLOY_ROOT BUNDLE_DIR IMAGE_REF`로 인계합니다. PR 검증은 이전 실행을 취소하지만 운영 master 배포는 새 push 때문에 진행 중 실행을 취소하지 않습니다. 같은 호스트의 CI/수동 작업은 앱별 `.app-deploy.lock`을 사용합니다. 잔여 잠금은 자동 탈취하지 않고 프로세스와 앱 상태를 먼저 확인합니다.

CI는 후보 SHA 태그 이미지를 현재 설정 설치 전에 pull하고 로컬 immutable ID로 고정합니다. 로컬 `sha256:` ID를 전달하는 검증 작업은 pull하지 않습니다. 수집 클래스와 구성 유효성을 확인한 뒤 `.env`·Compose·앱 비밀·Firebase 네 파일을 제한 권한 `secrets/deployment-backups/app.*`에 보존하고 앱만 `--no-deps --no-build --pull never`로 교체합니다. 인프라 비밀·수집 키·영구 업로드·DB/Redis는 덮어쓰거나 재시작하지 않습니다.

기동·HTTP 확인 실패 또는 INT/TERM 중단이면 네 파일과 직전 컨테이너의 `.Image` 불변 ID로 복구하고 HTTP 200·수집 활성 상태를 재확인한 뒤 실패 종료합니다. 이전 base에 수집 파일이 없던 최초 수동 배포도 보완 raw override를 사용해 수집 설정을 유지합니다. `.Config.Image` 가변 태그만으로 복구하지 않습니다. 복구 실패는 `ROLLBACK FAILED`로 구분합니다. 전체 앱 로그나 비밀 포함 Compose config를 CI에 출력하지 않습니다.

새 기본 Compose 배포에는 과거 수동 이미지 선택 override를 겹치지 않습니다. 이전 override의 별도 이미지 변수가 새 검증 이미지를 덮어쓸 수 있습니다. 비밀 백업은 0700 디렉터리에 보관하고 일반 로그·아티팩트·Git에 복사하지 않습니다. SIGKILL·호스트 장애·DB DDL 복구·자동 백업 정리는 이 진입점으로 보장하지 않습니다.

사전 검사는 `bash -n scripts/deploy-app.sh`, `python3 scripts/test-deploy-app.py`, 기본 프로젝트 규칙 검사로 수행합니다. 테스트는 가짜 키·임시 파일·Docker/curl 대역으로 정상, 필수 입력·출처·키·잠금·pull/config 거절, 시작/health 실패, 첫 수동 base 복구와 TERM 중단을 검사합니다. 테스트 통과와 GitHub 원격 CI 실행·실제 운영 재배포는 별도 증거로 구분합니다. 배포/수집의 정보 제한은 [익명 수집기 운영 문서](operations/aegis-collector.md)를 따릅니다.

참고: [Docker env_file](https://docs.docker.com/reference/compose-file/container-spec/#env_file), [GitHub 동시 실행 제어](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency).

## 2026년 12월 8일 실제 CI 배포 기록

소스 커밋 `03288be304c8dca48744f54ecd18e1c984aa971f`를 `master`에 push한 [CI/CD 실행 #49](https://github.com/hwaiplay/sadari/actions/runs/47986045912)가 성공했습니다. 배포 대역 13개 시나리오, 프런트엔드와 `bootWar -x test` 빌드, 검증 WAR 전달, linux/amd64·linux/arm64 이미지 게시와 보호된 운영 배포가 모두 완료됐습니다. `-x test`는 전체 Java 애플리케이션 회귀 테스트를 제외하므로 전체 테스트 통과로 표현하지 않습니다.

| 검증 대상 | 실제 식별값·결과 |
| --- | --- |
| 검증 WAR 아티팩트 | ID `16133749487`. 게시 작업이 같은 ID를 내려받고 `digest-mismatch: error` 적용 |
| WAR 파일 | 122,606,600바이트, SHA-256 `7db078bbaa29038f45b630a44bacb7f9a16e7ce9636a3244b3e05c72b4b13ae4`. ZIP 아티팩트 digest와 구분 |
| 게시·운영 이미지 | GHCR index digest와 확인한 실행 image ID `sha256:8e2f863d1cdc1cec9dc6d5fdf45f2bc2d817e08bf65dcb36ca398f12eaff3b14` |
| 실제 실행 | ARM64·위 소스 revision·확인 시 재시작 횟수 0. 실행 WAR는 CI 아티팩트와 동일, 루트 HTTP 본문도 해당 WAR의 정적 index와 동일 |

기존 가변 `eclipse-temurin:17-jre`가 이번 빌드에서 Java 17.0.21.1 패치로 해석됐습니다. 이전 실행본과 JRE/기반 이미지가 달라졌으므로 원문 환경 hash 전체가 같다고 기록하지 않습니다. 이미지 참조와 `JAVA_VERSION`만 정규화한 업무 환경, 포트·마운트·격리 설정과 전용 수집 키·출처·라우트·보호 파일은 보존됐습니다. 운영 데이터/스키마·기존 완료 알림·대상 외 서비스도 유지됐으며 독립 후속 읽기 검사 11개가 통과했습니다. 원격 실행·다운로드 아티팩트 관찰과 새 ARM64 운영 이미지 검증을 각각 확인했습니다.

이지스는 별도 검증 전용 CI가 성공했고 운영 이미지는 그대로 유지했습니다. 무료 폴백·Slack 모드와 유료 AI·승인/외부 실행 비활성을 유지합니다. 새 CI 이미지에서 추가 웹훅/canary·Slack 전송은 수행하지 않았으며 기존 알림을 새 종단 검사로 세지 않습니다. AMD64 실제 실행·전체 사용자 화면·장기 장애 복구와 전체 Java 회귀는 이번 검증 범위가 아닙니다. 초기 수동 배포·복구 기록과 이 새 CI 배포 결과를 구분합니다.
