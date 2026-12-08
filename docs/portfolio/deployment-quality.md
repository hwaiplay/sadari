# 배포와 품질

## 문서 목적

- 목적: Sadari의 빌드·배포 자동화와 테스트 현황을 사실에 근거해 설명
- 적용 범위: Gradle, Docker, Docker Compose, GitHub Actions, 테스트, 운영 한계
- 배포 파이프라인 변경 기준일: 2026-11-07
- 이번 변경의 검증 범위와 측정 근거: [Docker 배포 빌드 중복 제거](../performance/docker-deployment-build-optimization.md)

## 저장소별 빌드 범위

### 사용자 서비스

Gradle은 백엔드 빌드 전에 React 의존성을 설치하고 Vite 빌드를 실행한 뒤 결과물을 Spring Boot 정적 리소스에 복사한다. 최종 산출물은 프론트와 백엔드를 함께 포함한 WAR다.

구현 근거:

- `build.gradle`
- `src/main/frontend/package.json`

### 관리자 서비스

`sadari-admin`도 Spring Boot와 React를 한 저장소에서 관리하지만 현재 사용자 서비스의 Docker·GitHub Actions 파이프라인에는 포함되지 않는다.

- 백엔드: Java 17, Spring Boot 4.1.0, MyBatis, MySQL 8.4, Redis
- 프론트엔드: React 19, TypeScript 6, Vite 8
- 테스트: Context Load 테스트 1건
- 확인되지 않은 구성: Dockerfile, Docker Compose, GitHub Actions

구현 근거:

- `../sadari-admin/build.gradle`
- `../sadari-admin/src/main/frontend/package.json`
- `../sadari-admin/src/test/java/org/sadari/admin/sadariadmin/SadariAdminApplicationTests.java`

## 멀티 스테이지 Docker

`Dockerfile`은 공통 실행 설정을 두고 빌드 입력에 따라 대상을 나눈다.

1. `runtime-base`: Java 17 JRE, 작업 디렉터리, 운영 프로필과 실행 명령
2. `frontend-build`, `backend-build`: 직접 Docker 빌드할 때 사용하는 프론트엔드·백엔드 빌드
3. `ci-runtime`: CI에서 검증한 WAR를 재사용하는 이미지 생성 대상
4. `runtime`: 기존 소스 빌드를 기본 경로로 유지하는 마지막 대상

CI는 `ci-runtime`을 선택하므로 Docker 안에서 npm과 Gradle을 실행하지 않는다. 두 실행 대상이 JRE 설정을 공유해 실행 명령이 서로 달라지는 문제를 줄였다. 빌드 도구와 프론트 소스는 최종 이미지에 포함하지 않는다.

## Docker Compose

`docker-compose.yml`은 애플리케이션을 기존 MySQL·Redis 인프라의 외부 Docker 네트워크에 연결한다.

- 애플리케이션 프로필: `prod`
- 인프라 접속 정보: 운영 환경 파일로 주입
- 업로드 파일: 호스트의 영구 디렉터리를 컨테이너에 연결
- Firebase 서비스 계정: 읽기 전용 파일 마운트
- 환경값: 저장소에 포함하지 않는 환경 파일

운영 파일 저장은 Mac mini의 영구 디렉터리를 사용한다. 현재 운영 구성과 복구 절차의 기준은 [운영 배포 절차](../github-actions-deployment.md)다.

## GitHub Actions 파이프라인

`.github/workflows/ci-cd.yml`은 다음 단계로 구성된다.

### Pull Request

1. 소스 Checkout
2. Java 17과 Node 24 설정
3. Gradle·npm 캐시 사용
4. 프론트와 백엔드 통합 WAR 빌드 검증

### Master Push

1. 통합 WAR 빌드 검증과 단일·비어 있지 않은 WAR 확인
2. 검증 산출물을 Actions 아티팩트로 전달하고 후속 작업에서 ID와 다이제스트 확인
3. Docker Buildx의 `ci-runtime` 대상으로 같은 WAR를 AMD64·ARM64 실행 이미지에 복사
4. Git Commit SHA와 `latest` 태그로 GHCR Push
5. Mac mini 자체 실행기에서 Secrets와 Variables로 제한 권한 임시 배포 묶음 준비
6. 호스트 수집 설정과 후보 이미지를 검사하고 기존 설정 파일 설치 전에 GHCR Pull 및 불변 이미지 ID 확인
7. 직전 불변 이미지 ID와 변경할 설정 파일을 보존한 뒤 앱만 교체하고 제한 횟수·타임아웃으로 HTTP 200 확인
8. 기동·HTTP 확인 실패 시 이전 설정과 불변 이미지로 복구하고 수집 활성·HTTP 상태 재확인. 원시 앱 로그는 출력하지 않음

2026년 12월 8일 보완한 배포 안전 절차이며 원격 워크플로 실행·새 CI 이미지 검증 여부는 [운영 배포 절차](../github-actions-deployment.md#수집-설정을-유지하는-배포와-복구)와 실제 실행 기록에서 구분한다. 이전 실행 취소는 PR 검증에만 적용하고 운영 master 배포는 새 push 때문에 진행 중 실행을 취소하지 않는다. CI와 수동 배포는 같은 앱별 잠금을 사용하며 실패 복구가 끝난 뒤에도 실패 종료 코드를 유지한다.

## 비밀값 관리

다음 값은 저장소에 직접 기록하지 않고 GitHub Secrets 또는 운영 환경변수로 주입한다.

- MySQL 접속 정보
- JWT 비밀키
- Kakao 로그인과 도서 검색 API Key
- Firebase Web 설정
- Firebase 서비스 계정 JSON
- EC2 SSH Key와 GHCR Token
- 운영 Front/Back Domain

전체 환경변수 목록과 등록 위치는 `docs/github-actions-deployment.md`에서 관리한다.

## 테스트 자산

현재 `src/test/java`에는 14개 테스트 클래스와 42개 `@Test` 메서드가 있다.

주요 검증 영역:

- JWT 발급·파싱·만료
- 파일 시그니처와 이미지 검증
- 도서 표지 대표색 계산과 폴백
- 공통코드 다중 조회
- 알림 템플릿과 중복 처리
- 스케줄러 실행 조건과 로그 실패 격리
- 목표기간 초과 알림
- 알림 삭제
- 닉네임 발급 동시 충돌 처리
- 사용자 메뉴 조회

대표 경로:

- `src/test/java/org/our/sadari/global/security/jwt/JwtProviderTest.java`
- `src/test/java/org/our/sadari/global/file/service/FileServiceTest.java`
- `src/test/java/org/our/sadari/book/service/BookCoverColorServiceTest.java`
- `src/test/java/org/our/sadari/global/scheduler/SchedulerTest.java`
- `src/test/java/org/our/sadari/alim/service/AlimServiceImplTest.java`

## 현재 품질 한계

### CI에서 테스트 제외

현재 GitHub Actions의 검증 명령은 `-x test`를 사용한다. 일부 테스트가 Git에서 제외한 `application-loc.yml`, MySQL, Redis에 의존하기 때문이다.

따라서 다음 표현은 사용하지 않는다.

- 모든 테스트를 통과한 뒤 자동 배포한다.
- CI가 회귀를 완전히 차단한다.

정확한 표현은 다음과 같다.

- CI는 프론트·백엔드 통합 빌드를 검증한다.
- 단위 테스트 자산은 존재하지만 CI 필수 단계로 아직 연결되지 않았다.

### 배포 상태

현재 배포 대상은 Mac mini다. 2026년 11월 2일의 기존 파이프라인 운영 배포는 성공 기록이 있다. 이번 산출물 재사용 리팩토링은 로컬 소스에 적용한 상태이며 원격 워크플로 실행과 운영 배포는 미실행이다. 개선 후 배포 시간 단축률도 아직 측정하지 않았다.

### 저장소와 데이터베이스

MySQL은 외부 접속 URL로 주입하므로 Amazon RDS for MySQL 또는 별도 MySQL 8.4 서버에 연결할 수 있다. 현재 구성만으로 실제 RDS 사용 여부는 확정하지 않는다.

사용자 서비스와 관리자 서비스의 연동은 공통코드 그룹과 세부 항목, 알림 템플릿, 사용자 화면 메뉴, 스케줄러 실행 로그, 스케줄러 실행 실패 상세를 같은 MySQL 데이터베이스에서 공유한다는 전제가 필요하다. 두 애플리케이션을 서로 다른 데이터베이스에 배포하면 운영 설정과 실행 로그 연동이 끊어진다.

관리자 서비스는 독립 인증 Cookie와 Redis 세션을 사용하므로 운영 배포 시 사용자 서비스와 Cookie 이름, 경로, 도메인, Redis Key Prefix가 충돌하지 않도록 분리해야 한다.

## 우선 개선 순서

1. MySQL Testcontainers 또는 테스트 전용 DB 전략을 마련한다.
2. Redis를 CI Service Container로 실행한다.
3. 단위 테스트와 통합 테스트를 분리한다.
4. `test` 작업을 PR 필수 Check로 전환한다.
5. 배포 Health Check를 전용 Actuator Endpoint로 변경한다.
6. 기존 헬스 체크 실패 시 이전 이미지 복구 경로를 장애 주입으로 검증한다.
7. S3를 도입할 경우 업로드 인터페이스를 로컬·S3 구현체로 분리하고 기존 파일을 마이그레이션한다.
8. `sadari-admin` 전용 Dockerfile과 CI/CD를 추가하고 사용자·관리자 두 애플리케이션의 공유 DB 마이그레이션 순서를 정의한다.
9. 관리자 권한과 운영 설정 변경을 검증하는 통합 테스트를 배포 전 단계에 추가한다.
