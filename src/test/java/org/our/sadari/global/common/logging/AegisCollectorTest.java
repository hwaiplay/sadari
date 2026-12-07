package org.our.sadari.global.common.logging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.task.TaskExecutionAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.env.PropertiesPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerMapping;

/**
 * fileName       : AegisCollectorTest
 * author         : SeungHyeon.Kang
 * date           : 2026-12-07
 * description    : 익명 직렬화·수집 범위·실패 격리·제한 큐·HTTP 계약 검증
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-12-07        SeungHyeon.Kang    최초 생성
 */
@ExtendWith(OutputCaptureExtension.class)
class AegisCollectorTest {

    // 실제 운영 UUID와 무관한 고정 합성 식별자
    private static final String ID = "123e4567-e89b-42d3-a456-426614174000";
    // 직렬화 계약 fixture의 UTC 기준 시각
    private static final Instant TIME = Instant.parse("2026-12-07T00:00:00Z");
    // 운영 비밀과 무관한 가상 테스트 키
    private static final String KEY = "a".repeat(64);
    // 실제 본문 직렬화 대상
    private final ObjectMapper mapper = new ObjectMapper();
    // 테스트마다 정리할 비공개 작업기 소유자
    private AegisCollector collector;
    // 외부 네트워크를 사용하지 않는 HTTP 수신 대역
    private HttpServer server;

    /** 테스트가 생성한 전송기와 loopback 서버만 정리 */
    @AfterEach
    void clearResources() {
        // 생성된 경우에만 현재 테스트 작업기 종료
        if (collector != null) {
            // 미완료 작업과 제한 큐 해제
            collector.close();
        }

        // 생성된 경우에만 현재 테스트 수신 대역 종료
        if (server != null) {
            // 운영 서비스와 무관한 loopback 서버 종료
            server.stop(0);
        }

        // 필터 실패 테스트의 상위 문맥 정리
        MDC.clear();
    }

    /** 비활성 기본값은 키·주소·운영 프로필과 실행 자원 없이 유지 */
    @Test
    void disabledNeedsNoSecrets() {
        // 설정 없이도 안전한 기본 상태 구성
        collector = new AegisCollector(new AegisSettings(), new MockEnvironment(), mapper);
        // 비활성에서는 예외 추출·큐 작업도 생략
        collector.setFailure(ID, "GET", "/api/items/{id}", 500, new IllegalStateException("private"), true);
        // 네트워크와 worker를 만들지 않은 상태 확인
        assertThat(ReflectionTestUtils.getField(collector, "worker")).isNull();
        // 네트워크 초기화 부재 확인
        assertThat(ReflectionTestUtils.getField(collector, "client")).isNull();
    }

    /** 운영 프로필과 안전한 단일 목적지가 없으면 활성화 차단 */
    @Test
    void rejectsUnsafeConfig() {
        // 정상 형식의 합성 활성 설정
        AegisSettings settings = getSettings();
        // 로컬 실행에서 활성 수집 차단
        assertThatThrownBy(() -> new AegisCollector(settings, new MockEnvironment(), mapper))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("production profile");
        // 다른 활성 프로필이 운영과 섞여도 실제 수집 차단
        for (String profile : List.of("loc", "test", "local", "qa")) {
            // 프로필 혼합 환경만 구성하고 실제 외부 자원은 로드하지 않는 대역
            MockEnvironment mixed = new MockEnvironment();
            // 운영 존재만으로 통과하지 않아야 하는 조합
            mixed.setActiveProfiles("prod", profile);
            // 운영 단독 프로필 계약 확인
            assertThatThrownBy(() -> new AegisCollector(settings, mixed, mapper))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("production profile");
        }

        // 외부 평문 HTTP와 원문 query·자격 증명 목적지 차단
        for (String endpoint : List.of("http://example.invalid/api/v1/triage/events",
                "https://user:private@example.invalid/api/v1/triage/events",
                "https://example.invalid/api/v1/triage/events?token=private", "/api/v1/triage/events")) {
            // 검증 실패 원문 주소를 오류에 포함하지 않는 계약
            settings.setEndpoint(endpoint);
            // 승인되지 않은 목적지의 안전한 시작 실패 확인
            assertThatThrownBy(() -> new AegisCollector(settings, getEnvironment(), mapper))
                    .isInstanceOf(IllegalStateException.class).hasMessage("Invalid Aegis endpoint configuration")
                    .hasNoCause();
        }

        // 부적합 키가 시작 오류에 노출되지 않는 계약
        settings.setWebhookKey("private-key");
        // 실제 거절값 없이 실패 확인
        assertThatThrownBy(() -> new AegisCollector(settings, getEnvironment(), mapper))
                .hasMessage("Missing or invalid Aegis collector configuration").hasNoCause();
    }

    /** 실제 직렬화 출력과 양쪽 저장소가 공유하는 수신 fixture 일치 */
    @Test
    void serializesContract() throws Exception {
        // 네트워크 실행 없는 실제 직렬화 객체
        AegisSettings settings = new AegisSettings();
        // 양쪽의 같은 등록 라우트 계약
        settings.setAllowedRoutes(Set.of("/api/items/{id}"));
        // 내부 snapshot을 사용하는 실제 직렬화 객체
        collector = new AegisCollector(settings, new MockEnvironment(), mapper);
        // 바인딩 원본의 사후 변경이 검증된 목적지·키·출처에 반영되지 않는지 확인
        settings.setSource("changed-source");
        // 외부에서 설정 객체를 변경해도 수집기는 기존 등록값만 유지
        settings.setWebhookKey("changed-key");
        // 민감한 메시지와 경로 대신 안전한 실제 구조만 제공
        IllegalStateException failure = getFailure();
        // 송신기가 실제 사용하는 직렬화 결과 확인
        JsonNode actual = mapper.readTree(collector.getPayload(ID, "GET", "/api/items/{id}", 500, failure, true, TIME));
        // 기대 JSON은 실제 Aegis 수신 파서 테스트에서도 동일하게 사용
        assertThat(actual).isEqualTo(getFixture("unhandled-exception"));
        // 원문 메시지와 사용자 관련 정보가 필드로 추가되지 않도록 확인
        assertThat(actual.toString()).doesNotContain("private", "message", "headers", "body", "metadata", "precedingLogs");
        // 미처리 예외에서는 관찰된 기본 200 상태를 생략
        assertThat(mapper.readTree(collector.getPayload(ID, "TRACE", "/private/raw", 200, failure, true, TIME))
                .has("httpStatus")).isFalse();
        // 지원하지 않는 메서드와 원시 위치는 문맥에서 제외
        assertThat(mapper.readTree(collector.getPayload(ID, "TRACE", "/private/raw", 200, failure, true, TIME))
                .path("requestContext").size()).isEqualTo(1);
        // 예외 없는 실제 503은 예외를 꾸며내지 않는 계약
        assertThat(mapper.readTree(collector.getPayload(ID, "GET", "/api/items/{id}", 503, null, false, TIME)))
                .isEqualTo(getFixture("http-5xx"));
        // 예외가 없고 위치도 미등록이면 수집 생략
        assertThat(collector.getPayload(ID, "GET", "/private/raw", 503, null, false, TIME)).isEmpty();
        // 실제 예외가 있는 처리503은 HTTP 유형과 코드 근거를 함께 보존
        JsonNode handled = mapper.readTree(collector.getPayload(ID, "GET", "/private/raw", 503, failure, false, TIME));
        // 처리된 예외를 미처리 예외로 분류하지 않는 계약
        assertThat(handled.path("eventType").asText()).isEqualTo("HTTP_5XX");
        // 미등록 위치도 실제 예외 근거만으로 수집 가능
        assertThat(handled.path("exception").path("type").asText()).isEqualTo("java.lang.IllegalStateException");
        // 원시 위치가 안전 본문에 포함되지 않도록 확인
        assertThat(handled.toString()).doesNotContain("/private/raw");
    }

    /** 깊고 긴 원인의 핵심 위치·순환·형식 제한과 비밀 메시지 비접근 */
    @Test
    void boundsStructuredEvidence() throws Exception {
        // 네트워크 없는 실제 직렬화 경로
        AegisSettings settings = new AegisSettings();
        // 실제 자격 증명과 무관한 합성 키의 구조적 위치 유출 차단
        settings.setWebhookKey(KEY);
        // 안전한 값만 선택할 직렬화 대상
        collector = new AegisCollector(settings, new MockEnvironment(), mapper);
        // 원문 문자열 접근 자체가 금지되는 합성 예외
        PoisonException failure = new PoisonException();
        // 상위 50개 밖 애플리케이션 위치 보존 확인
        StackTraceElement[] frames = new StackTraceElement[100];
        // 라이브러리 프레임으로 앞부분 채우기
        java.util.Arrays.fill(frames, new StackTraceElement("example.Framework", "run", "Framework.java", 1));
        // 절단 뒤에 숨겨질 수 있는 안전한 서비스 위치
        frames[99] = new StackTraceElement("org.our.sadari.SafeService", "getItem", "SafeService.java", 42);
        // 클래스 식별자로 위장한 현재 웹훅 키도 송신 대상에서 제외
        frames[98] = new StackTraceElement("org.our.sadari." + KEY, "getItem", "SafeService.java", 1);
        // 원문 없이 실제 구조적 스택만 지정
        failure.setStackTrace(frames);
        // 순환 원인을 가진 제한된 체인 구성
        RuntimeException inner = new RuntimeException("private", failure);
        // 순환 참조 재현
        failure.initCause(inner);
        // 요청 스레드에서 제한 시간 안에 완료되는 직렬화
        byte[] payload = collector.getPayload(ID, "GET", "unmapped", 200, failure, true, TIME);
        // 클래스·메서드 핵심 위치 보존과 원문 비수집 확인
        assertThat(new String(payload, StandardCharsets.UTF_8)).contains("SafeService.getItem").doesNotContain("private");
        // 허용 문자로만 구성된 현재 키의 비출력 확인
        assertThat(new String(payload, StandardCharsets.UTF_8)).doesNotContain(KEY);
        // 깊이와 원인별 프레임 상한이 수신 행수 안에 머무는지 확인
        assertThat(mapper.readTree(payload).path("exception").path("stackTrace").size()).isLessThanOrEqualTo(32);
        // 수신 본문 바이트 상한 확인
        assertThat(payload.length).isLessThan(262144);
    }

    /** 단일 제한 큐 포화는 요청 스레드에서 즉시 생략하고 안전 바이트만 보유 */
    @Test
    void dropsFullQueue(CapturedOutput output) throws Exception {
        // 첫 전송을 제어하여 큐 포화를 결정적으로 재현
        CountDownLatch entered = new CountDownLatch(1);
        // 테스트 끝에서만 수신 응답을 허용하는 경계
        CountDownLatch release = new CountDownLatch(1);
        // 실제 HTTP 요청으로 전달된 안전 본문
        List<String> bodies = new CopyOnWriteArrayList<>();
        // 대역의 동시 실행 개수 확인
        CountDownLatch delivered = new CountDownLatch(2);
        // loopback 대역 수신 후 응답 지연
        setServer(exchange -> {
            // 대기 전에 전송된 실제 본문만 읽기
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 첫 요청이 네트워크에 도착한 사실 표시
            entered.countDown();
            // 무한 대기가 없는 테스트 동기화
            try {
                // 큐 포화 관찰이 끝날 때까지 응답 지연
                assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            }

            // 테스트 서버 종료 인터럽트 복원
            catch (InterruptedException error) {
                // 인터럽트를 일반 실패로 지우지 않는 테스트 경계
                Thread.currentThread().interrupt();
            }

            // 본문이 필요 없는 정상 접수 상태
            exchange.sendResponseHeaders(202, -1);
            // 응답 자원 정리
            exchange.close();
            // 실제 전송 횟수 관찰
            delivered.countDown();
        });
        // 실행 1건과 대기 1건으로 고정한 전송 설정
        AegisSettings settings = getSettings();
        // loopback 대역만 목적지로 선택
        settings.setEndpoint(getUrl());
        // 포화 조건을 재현할 최소 대기열
        settings.setQueueCapacity(1);
        // 테스트 동기화를 위한 유한 요청 제한
        settings.setRequestTimeoutMillis(5000);
        // 실제 전용 worker 생성
        collector = new AegisCollector(settings, getEnvironment(), mapper);
        // 진행 중 전송 1건 생성
        collector.setFailure(ID, "GET", "/api/items/{id}", 500, getFailure(), true);
        // 작업기가 실제 네트워크에 도달한 뒤 다음 이벤트 적재
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
        // 큐에 보유할 두 번째 실제 예외
        IllegalStateException queued = getFailure();
        // 동일 사건 ID와 직렬화 바이트를 한 번만 큐에 인계
        collector.setFailure(ID, "GET", "/api/items/{id}", 500, queued, true);
        // 인계 뒤 원래 Throwable이 변경되어도 안전한 snapshot 유지
        queued.setStackTrace(new StackTraceElement[] {new StackTraceElement("private.Raw", "raw", "private.java", 1)});
        // 포화 시 호출 스레드에서 실행하지 않는 즉시 반환 확인
        org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofMillis(300),
                () -> collector.setFailure(ID, "GET", "/api/items/{id}", 500, getFailure(), true));
        // 실제 private 큐가 한 건 이상 커지지 않는지 확인
        ThreadPoolExecutor worker = (ThreadPoolExecutor) ReflectionTestUtils.getField(collector, "worker");
        // 포화 한도 보존 확인
        assertThat(worker.getQueue()).hasSize(1);
        // 큐 유실을 로그로 관찰할 수 있는지 확인
        assertThat(output.getOut()).contains("result=queue_full");
        // 차단한 응답 해제
        release.countDown();
        // 제한 시간 안에 두 건만 전송 완료
        assertThat(delivered.await(3, TimeUnit.SECONDS)).isTrue();
        // 큐에 원본 Throwable이나 요청 참조를 남기지 않은 결과 확인
        assertThat(bodies).hasSize(2).allSatisfy(body -> assertThat(body).contains("SafeService.getItem").doesNotContain("private"));
    }

    /** 원래 4xx·정상·업무 실패는 수집하지 않으며 서버 장애만 동일 UUID로 한 번 전송 */
    @Test
    void preservesRequestOutcome() throws Exception {
        // 실제 송신 횟수와 수신 본문 확인
        List<String> bodies = new CopyOnWriteArrayList<>();
        // 필요한 한 건의 도착을 기다릴 경계
        CountDownLatch received = new CountDownLatch(1);
        // 수신 대역에 도착한 요청만 수집
        setServer(exchange -> {
            // 본문에 원시 입력이 섞이지 않았는지 검사할 안전 테스트 자료
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // 동일 발생 ID가 HTTP 멱등 키와 일치하는지 확인
            assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key"))
                    .isEqualTo(mapper.readTree(bodies.get(0)).path("sourceEventId").asText());
            // 수신 인증 헤더 계약 확인
            assertThat(exchange.getRequestHeaders().getFirst("X-Aegis-Webhook-Key")).isEqualTo(KEY);
            // 정상 접수 응답
            exchange.sendResponseHeaders(202, -1);
            // 응답 연결 정리
            exchange.close();
            // 수신 완료 관찰
            received.countDown();
        });
        // 실제 수집 경로 활성화
        AegisSettings settings = getSettings();
        // 외부 전송 대신 loopback 대역 사용
        settings.setEndpoint(getUrl());
        // 실제 필터·수집기 연결
        collector = new AegisCollector(settings, getEnvironment(), mapper);
        // 4xx는 예외가 있어도 제외
        collector.setFailure(ID, "GET", "/api/items/{id}", 404, getFailure(), true);
        // 정상·업무200·지연 WARN에는 예외가 없는 동일 정상 상태 계약
        collector.setFailure(ID, "GET", "/api/items/{id}", 200, null, false);
        // 기존 상위 문맥 복원 검증
        MDC.put("requestId", "outer");
        // 사용자 경로·쿼리·헤더를 포함한 실제 필터 입력
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/items/private");
        // 원시 요청 대신 서버 등록 패턴만 수집 대상으로 연결
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/api/items/{id}");
        // 본문·상태·응답 식별자를 관찰할 원래 응답
        MockHttpServletResponse response = new MockHttpServletResponse();
        // 변경 없이 전파해야 할 실제 IOException
        IOException expected = new IOException("private-message");
        // 예외와 503이 함께 있어도 최종 완료부에서 한 번만 수집
        IOException actual = assertThrows(IOException.class, () -> new RequestLogFilter(1000, collector)
                .doFilter(request, response, (req, res) -> {
                    // 원래 응답 상태 보존 대상
                    response.setStatus(503);
                    // 기존 스트림 예외 그대로 전파
                    throw expected;
                }));
        // 원래 예외가 수집 결과로 교체되지 않는지 확인
        assertThat(actual).isSameAs(expected);
        // 응답 상태와 상위 실행 문맥 보존
        assertThat(response.getStatus()).isEqualTo(503);
        // MDC 복원 확인
        assertThat(MDC.get("requestId")).isEqualTo("outer");
        // 네트워크 전달 완료 관찰
        assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();
        // 제외 대상 0건과 같은 요청의 전송 한 번 확인
        assertThat(bodies).hasSize(1);
        // 응답 UUID를 그대로 발생 식별자로 사용하는지 확인
        assertThat(mapper.readTree(bodies.get(0)).path("sourceEventId").asText())
                .isEqualTo(response.getHeader("X-Request-ID"));
        // 원문 데이터가 진단에 섞이지 않는지 확인
        assertThat(bodies.get(0)).doesNotContain("private");
    }

    /** 오류·리다이렉트·끝나지 않는 본문에서도 상태만 처리하고 다음 전송 진행 */
    @Test
    void neverRetriesOrReadsBody() throws Exception {
        // 자동 재시도와 리다이렉트 요청 횟수 관찰
        AtomicInteger requests = new AtomicInteger();
        // 대기열 처리 완료를 관찰할 마지막 정상 요청
        CountDownLatch complete = new CountDownLatch(1);
        // 앞의 오류 요청과 스트리밍 본문 응답 구성
        setServer(exchange -> {
            // 순서에 따라 서로 다른 실패 상태 반환
            int index = requests.getAndIncrement();
            // 수신한 테스트 요청의 제한된 본문 해제
            exchange.getRequestBody().readAllBytes();
            // 리다이렉트를 따라가면 같은 주소로 추가 요청이 발생하는 대역
            exchange.getResponseHeaders().set("Location", getUrl());
            // 인증·충돌·제한·서버·리다이렉트 오류와 최종 정상 결과
            int status = new int[] {401, 409, 429, 503, 302, 202}[Math.min(index, 5)];
            // Content-Length 없는 본문도 읽지 않고 종료할 수 있는 계약
            exchange.sendResponseHeaders(status, status == 202 ? -1 : 0);
            // 마지막 요청 도착으로 앞 요청들이 본문 읽기에 묶이지 않았음을 관찰
            if (index == 5) {
                // 여섯 요청의 순차 진행 표시
                complete.countDown();
            }

            // 실패 본문에 담긴 비밀을 송신기가 읽거나 기록하지 않는지 확인
            try {
                // 실제 외부 오류 본문을 모사한 합성 문자열
                exchange.getResponseBody().write("private-response".getBytes(StandardCharsets.UTF_8));
            }

            // 송신기가 즉시 닫은 스트림도 정상 테스트 결과
            catch (IOException ignored) {
                // 이미 해제된 테스트 연결의 오류 원문 제외
            }

            // 첫 오류 응답은 본문을 끝내지 않아 무제한 읽기 재현
            if (index == 0) {
                // 송신기 자체의 즉시 스트림 해제 여부를 다음 요청으로 확인
                return;
            }

            // 대역 자원 정리
            exchange.close();
        });
        // 오류 상태 대역으로 실제 전송기 연결
        AegisSettings settings = getSettings();
        // loopback 목적지 지정
        settings.setEndpoint(getUrl());
        // 순차 처리할 오류들을 수용할 제한 큐
        settings.setQueueCapacity(8);
        // 실제 전송 자원 구성
        collector = new AegisCollector(settings, getEnvironment(), mapper);
        // 자동 재시도가 없어야 하는 독립적인 여섯 전송
        for (int index = 0; index < 6; index++) {
            // 동일 본문의 대역 응답 처리 검증
            collector.setFailure(ID, "GET", "/api/items/{id}", 503, null, false);
        }

        // 실패 본문을 소비하지 않고 모든 요청이 진행되는지 확인
        assertThat(complete.await(5, TimeUnit.SECONDS)).isTrue();
        // 최초 요청 외 자동 재전송과 리다이렉트가 없는지 확인
        assertThat(requests.get()).isEqualTo(6);
    }

    /** 응답 헤더가 오지 않는 요청은 제한 시간 뒤 재시도 없이 다음 이벤트 진행 */
    @Test
    void timesOutWithoutRetry(CapturedOutput output) throws Exception {
        // 실제 도착 횟수를 독립적으로 관찰
        AtomicInteger requests = new AtomicInteger();
        // 두 번째 이벤트의 진행으로 worker 복구 확인
        CountDownLatch complete = new CountDownLatch(1);
        // 첫 요청의 응답 헤더를 보내지 않는 대역
        setServer(exchange -> {
            // 첫 전송만 응답을 무기한 생략
            if (requests.getAndIncrement() == 0) {
                // 응답 없는 연결은 서버 종료 시 정리
                return;
            }

            // 다음 이벤트는 정상 접수
            exchange.sendResponseHeaders(202, -1);
            // 대역 연결 정리
            exchange.close();
            // 복구된 worker의 다음 전송 관찰
            complete.countDown();
        });
        // 짧은 제한 시간의 독립 전송기
        AegisSettings settings = getSettings();
        // 실제 외부 연결 대신 loopback 대역 지정
        settings.setEndpoint(getUrl());
        // 유한한 연결 제한
        settings.setConnectTimeoutMillis(100);
        // 헤더 대기의 전체 요청 제한
        settings.setRequestTimeoutMillis(200);
        // 네트워크 작업기 초기화
        collector = new AegisCollector(settings, getEnvironment(), mapper);
        // 시간 초과 대상 이벤트 한 번 인계
        collector.setFailure(ID, "GET", "/api/items/{id}", 503, null, false);
        // 첫 전송 결과와 무관하게 다음 독립 이벤트 한 번 인계
        collector.setFailure(ID, "GET", "/api/items/{id}", 503, null, false);
        // 시간 초과 뒤 다음 전송이 진행되는지 확인
        assertThat(complete.await(3, TimeUnit.SECONDS)).isTrue();
        // 자동 재시도 없는 최초 요청 두 번만 확인
        assertThat(requests.get()).isEqualTo(2);
        // 결과 불명확을 성공으로 기록하지 않는지 확인
        assertThat(output.getOut()).contains("result=unknown").doesNotContain("private-response", KEY);
    }

    /** 전용 작업기가 Boot의 기존 업무 실행기 자동 구성을 대체하지 않는 계약 */
    @Test
    void keepsBootExecutor() {
        // 실제 Boot 자동 구성과 수집기 Bean을 함께 생성
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(TaskExecutionAutoConfiguration.class))
                .withUserConfiguration(AegisCollector.class).withBean(ObjectMapper.class, ObjectMapper::new)
                .withPropertyValues("spring.task.execution.pool.core-size=4", "spring.task.execution.pool.max-size=8",
                        "spring.task.execution.pool.queue-capacity=100").run(context -> {
                    // 기존 업무용 실행기가 그대로 생성되는지 확인
                    ThreadPoolTaskExecutor executor = context.getBean("applicationTaskExecutor", ThreadPoolTaskExecutor.class);
                    // 기존 코어 스레드 수 보존
                    assertThat(executor.getCorePoolSize()).isEqualTo(4);
                    // 기존 최대 스레드 수 보존
                    assertThat(executor.getMaxPoolSize()).isEqualTo(8);
                    // 기존 제한 큐 보존
                    assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity()).isEqualTo(100);
                    // 기존 요청 스레드 실행 차단 정책 보존
                    assertThat(executor.getThreadPoolExecutor().getRejectedExecutionHandler())
                            .isInstanceOf(ThreadPoolExecutor.AbortPolicy.class);
                });
    }

    /** 실제 공통 YML의 기본 비활성과 모든 환경 변수의 바인딩 검증 */
    @Test
    void bindsActualYaml() {
        // 운영 비밀과 DB 없이 실제 패키징 설정만 해석
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        // 이번 변경의 실제 공통 설정 리소스 지정
        yaml.setResources(new ClassPathResource("application.yml"));
        // Placeholder를 유지한 실제 YAML 프로퍼티 확보
        Properties properties = yaml.getObject();
        // 테스트가 설정 누락을 기본값으로 숨기지 않는 경계
        assertThat(properties).isNotNull();
        // 외부 환경이 테스트에 들어오지 않는 실제 설정 바인딩 경로
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(AegisCollector.class).withBean(ObjectMapper.class, ObjectMapper::new)
                .withInitializer(context -> {
                    // 실제 프로세스의 비밀 환경 변수와 분리
                    context.getEnvironment().getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    // 실제 파일의 환경 변수 Placeholder와 기본값을 사용
                    context.getEnvironment().getPropertySources().addLast(new PropertiesPropertySource("aegis-yaml", properties));
                });
        // 환경 변수를 주입하지 않은 기본값의 무자원 시작 확인
        runner.run(context -> {
            // YAML의 false 기본값 확인
            assertThat(context.getBean(AegisSettings.class).isEnabled()).isFalse();
            // 실제 Bean에서도 private 작업기를 만들지 않는 계약
            assertThat(ReflectionTestUtils.getField(context.getBean(AegisCollector.class), "worker")).isNull();
            // HTTP 클라이언트도 만들지 않는 계약
            assertThat(ReflectionTestUtils.getField(context.getBean(AegisCollector.class), "client")).isNull();
        });
        // 코드의 속성명을 직접 주입하지 않고 실제 문서의 환경 변수 이름만 지정
        Map<String, Object> variables = Map.ofEntries(
                Map.entry("AEGIS_COLLECTOR_ENABLED", "true"),
                Map.entry("AEGIS_COLLECTOR_ENDPOINT", "https://example.invalid/api/v1/triage/events"),
                Map.entry("AEGIS_COLLECTOR_WEBHOOK_KEY", KEY),
                Map.entry("AEGIS_COLLECTOR_SOURCE", "SADARI_TEST"),
                Map.entry("AEGIS_COLLECTOR_SERVICE", "test-api"),
                Map.entry("AEGIS_COLLECTOR_ENVIRONMENT", "prod"),
                Map.entry("AEGIS_COLLECTOR_ALLOWED_ROUTES", "/api/items/{id},/api/test"),
                Map.entry("AEGIS_COLLECTOR_QUEUE_CAPACITY", "5"),
                Map.entry("AEGIS_COLLECTOR_CONNECT_TIMEOUT_MILLIS", "250"),
                Map.entry("AEGIS_COLLECTOR_REQUEST_TIMEOUT_MILLIS", "500"));
        // 실제 환경 변수 경로로 명시적 활성화하되 전송은 수행하지 않는 검증
        runner.withInitializer(context -> {
            // DB·운영 설정을 로드하지 않고 활성화 가드의 프로필만 지정
            context.getEnvironment().setActiveProfiles("prod");
            // 운영 환경과 이름이 동일한 가상 환경 변수 소스만 주입
            context.getEnvironment().getPropertySources().addFirst(new SystemEnvironmentPropertySource("synthetic-env", variables));
        }).run(context -> {
            // 실제 ConfigurationProperties 바인딩 결과 조회
            AegisSettings bound = context.getBean(AegisSettings.class);
            // 명시적 활성화 바인딩 확인
            assertThat(bound.isEnabled()).isTrue();
            // 목적지의 실제 환경 변수 매핑 확인
            assertThat(bound.getEndpoint()).isEqualTo(variables.get("AEGIS_COLLECTOR_ENDPOINT"));
            // 가상 전용 키의 실제 환경 변수 매핑 확인
            assertThat(bound.getWebhookKey()).isEqualTo(KEY);
            // 등록 출처 매핑 확인
            assertThat(bound.getSource()).isEqualTo("SADARI_TEST");
            // 등록 서비스 매핑 확인
            assertThat(bound.getService()).isEqualTo("test-api");
            // 등록 환경 매핑 확인
            assertThat(bound.getEnvironment()).isEqualTo("prod");
            // 쉼표로 분리한 서버 라우트의 실제 컬렉션 바인딩 확인
            assertThat(bound.getAllowedRoutes()).containsExactlyInAnyOrder("/api/items/{id}", "/api/test");
            // 제한 큐 환경 변수와 실제 생성된 worker 한도 확인
            assertThat(bound.getQueueCapacity()).isEqualTo(5);
            // 연결 제한 단위와 값 확인
            assertThat(bound.getConnectTimeoutMillis()).isEqualTo(250);
            // 전체 요청 제한 단위와 값 확인
            assertThat(bound.getRequestTimeoutMillis()).isEqualTo(500);
            // 실제 수집기 생성까지 성공한 바인딩 결과 확인
            ThreadPoolExecutor worker = (ThreadPoolExecutor) ReflectionTestUtils.getField(context.getBean(AegisCollector.class), "worker");
            // 대기열의 환경 설정이 private worker에도 반영되는지 확인
            assertThat(worker.getQueue().remainingCapacity()).isEqualTo(5);
        });
    }

    private AegisSettings getSettings() {
        // 실제 계정과 연결되지 않은 합성 활성 설정
        AegisSettings settings = new AegisSettings();
        // 테스트가 명시적으로 켠 수집 경로
        settings.setEnabled(true);
        // 실제 운영 연결이 없는 형식 검증용 주소
        settings.setEndpoint("https://example.invalid/api/v1/triage/events");
        // 가상 키 설정
        settings.setWebhookKey(KEY);
        // 양쪽 수신 계약의 테스트 라우트
        settings.setAllowedRoutes(Set.of("/api/items/{id}"));
        // 테스트 전용 설정 반환
        return settings;
    }

    private MockEnvironment getEnvironment() {
        // DB나 실제 계정을 로드하지 않는 프로필 대역
        MockEnvironment environment = new MockEnvironment();
        // 활성화 검증에 필요한 실제 환경명만 설정
        environment.setActiveProfiles("prod");
        // 외부 시스템 없는 환경 반환
        return environment;
    }

    private IllegalStateException getFailure() {
        // 수집에서 제외할 합성 민감 메시지를 가진 실제 예외
        IllegalArgumentException cause = new IllegalArgumentException("private-cause");
        // 실제 실행 위치를 대신하는 합성 서비스 프레임
        cause.setStackTrace(new StackTraceElement[] {new StackTraceElement("org.our.sadari.SafeService", "getItem", "SafeService.java", 42)});
        // 최상위 예외 역시 원문 메시지 제외 대상
        IllegalStateException failure = new IllegalStateException("private-message", cause);
        // 수신 fixture와 일치하는 안전한 라이브러리 프레임
        failure.setStackTrace(new StackTraceElement[] {new StackTraceElement("example.Framework", "run", "Framework.java", 10)});
        // 실제 유형·구조만 전송할 예외 반환
        return failure;
    }

    private JsonNode getFixture(String name) throws IOException {
        // 양쪽 저장소에서 사용하는 고정 수신 fixture
        try (var stream = new ClassPathResource("aegis/" + name + ".json").getInputStream()) {
            // 송신기의 실제 JSON 트리와 비교할 계약 반환
            return mapper.readTree(stream);
        }
    }

    private void setServer(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        // 외부 공개 인터페이스와 실제 서비스 포트를 사용하지 않는 수신 대역
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 실제 수신 API의 고정 경로 등록
        server.createContext("/api/v1/triage/events", handler);
        // 테스트가 소유한 loopback 서버 시작
        server.start();
    }

    private String getUrl() {
        // 대역이 선택한 임시 loopback 포트만 사용
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1/triage/events";
    }

    /**
     * fileName       : PoisonException
     * author         : SeungHyeon.Kang
     * date           : 2026-12-07
     * description    : 예외 메시지와 문자열 변환 접근을 차단하는 테스트 예외
     * ===========================================================
     * DATE              AUTHOR             NOTE
     * -----------------------------------------------------------
     * 2026-12-07        SeungHyeon.Kang    최초 생성
     */
    private static class PoisonException extends RuntimeException {

        /** 메시지는 수집 경로에서 접근할 수 없는 원문 */
        @Override
        public String getMessage() {

            throw new AssertionError("Throwable message access");
        }

        /** 전체 예외 문자열은 수집 경로에서 접근할 수 없는 원문 */
        @Override
        public String toString() {

            throw new AssertionError("Throwable string access");
        }
    }
}
