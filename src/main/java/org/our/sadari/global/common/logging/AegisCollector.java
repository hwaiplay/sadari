package org.our.sadari.global.common.logging;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import org.our.sadari.global.common.util.StringUtil;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * fileName       : AegisCollector
 * author         : SeungHyeon.Kang
 * date           : 2026-12-07
 * description    : 요청 장애의 허용 진단만 제한 큐에 인계하는 단일 웹훅 전송기
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-12-07        SeungHyeon.Kang    최초 생성
 */
@Component
@EnableConfigurationProperties(AegisSettings.class)
@Slf4j
public class AegisCollector {

    // 처리된 실제 서버 예외를 요청 종료까지만 보관하는 속성
    static final String HANDLED_FAILURE = AegisCollector.class.getName() + ".handledFailure";
    // 수신 계약에서 허용하는 HTTP 메서드
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    // 고정 입력 계약의 최대 원인 깊이
    private static final int MAX_CAUSES = 8;
    // 프레임 탐색의 요청 스레드 작업 상한
    private static final int MAX_SCAN = 1024;
    // 전송 설정과 자격 증명
    private final AegisSettings settings;
    // 큐에 넣기 전 JSON 직렬화 전용 객체
    private final ObjectMapper mapper;
    // 활성화 시에만 생성하는 단일 수신 주소
    private final URI endpoint;
    // 기존 Boot 비동기 실행기에 영향을 주지 않는 비공개 작업기
    private final ThreadPoolExecutor worker;
    // 리다이렉트와 인증 재시도가 없는 전용 HTTP 클라이언트
    private final HttpClient client;

    /**
     * 운영 프로필과 필수 설정 확인 후 제한 전송기 초기화
     *
     * @author SeungHyeon.Kang
     * @param configuration 익명 웹훅 설정
     * @param environment 실제 활성 프로필
     * @param mapper 기존 JSON 직렬화 객체
     */
    public AegisCollector(AegisSettings configuration, Environment environment, ObjectMapper mapper) {

        // 바인딩 객체의 외부 setter 변경이 검증된 전송 설정을 바꾸지 않는 불변 경계
        AegisSettings settings = getSnapshot(configuration);
        this.settings = settings;
        this.mapper = mapper;
        // 기본 비활성에서는 주소·키 검증과 HTTP·작업기 초기화도 생략
        if (!settings.isEnabled()) {
            endpoint = null;
            worker = null;
            client = null;
            // 실행 자원이 없는 비활성 수집기 초기화 종료
            return;
        }

        // 실제 운영 이벤트만 수집하며 로컬 프로필 혼합 차단
        if (environment.getActiveProfiles().length != 1 || !"prod".equals(environment.getActiveProfiles()[0])
                || !"prod".equals(settings.getEnvironment())) {
            throw new IllegalStateException("Aegis collector requires the exclusive production profile");
        }

        // 비밀 원문을 예외에 포함하지 않는 설정 검증
        setValidation();
        // 검증한 서버 설정만 목적지로 사용
        endpoint = getEndpoint();
        // 인증서 검증 유지와 리다이렉트 전송 차단
        client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(settings.getConnectTimeoutMillis()))
                .followRedirects(HttpClient.Redirect.NEVER).version(HttpClient.Version.HTTP_1_1).build();
        // CallerRunsPolicy를 사용하지 않는 전용 단일 작업기
        worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(settings.getQueueCapacity()), this::getThread, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * HTTP 요청에서 허용 진단만 직렬화하여 즉시 인계
     *
     * @author SeungHyeon.Kang
     * @param requestId 필터에서 발급한 서버 UUID
     * @param method 서버 요청의 허용 메서드
     * @param route 서버 매핑 패턴 또는 미매핑 표시
     * @param status 원래 응답 상태
     * @param failure 필터까지 전파된 실제 예외
     * @param unhandled 미처리 예외의 전파 여부
     */
    public void setFailure(String requestId, String method, String route
                         , int status, Throwable failure, boolean unhandled) {
        // 비활성·4xx·정상·업무 거절·지연 WARN은 수집 제외
        if (StringUtil.isEmpty(worker) || (status >= 400 && status < 500)
                || (!unhandled && (status < 500 || status > 599))) {
            // 외부 전송이 필요 없는 요청 종료
            return;
        }

        // 직렬화와 큐 포화도 원래 요청 결과에 영향 없이 격리
        try {
            // 원문 요청과 Throwable을 큐에서 보유하지 않는 불변 바이트 준비
            byte[] payload = getPayload(requestId, method, route, status, failure, unhandled, Instant.now());
            // 허용 근거가 없는 HTTP 오류는 원시 URL로 대체하지 않고 생략
            if (payload.length == 0) {
                // 등록되지 않은 위치를 안전하게 관찰할 최소 결과
                log.warn("event=aegis_delivery result=insufficient_context");
                // 수신 계약을 충족하지 못한 이벤트 인계 중단
                return;
            }

            // 큐에는 안전한 JSON과 서버 UUID만 전달
            worker.execute(() -> setDelivery(payload, requestId));
        }

        // 포화 시 요청 스레드에서 네트워크 실행 없이 즉시 폐기
        catch (RejectedExecutionException error) {
            // 원문과 자격 증명 없는 유실 결과
            log.warn("event=aegis_delivery result=queue_full");
        }

        // 선택적 진단 실패가 기존 응답 또는 예외를 교체하지 않도록 격리
        catch (JsonProcessingException | RuntimeException error) {
            // Throwable 자체와 메시지 없는 진단 실패 분류
            log.warn("event=aegis_delivery result=preparation_failed");
        }
    }

    byte[] getPayload(String requestId, String method, String route
                     , int status, Throwable failure, boolean unhandled
                     , Instant occurredAt) throws JsonProcessingException {
        // 외부 헤더나 사용자 식별값을 상관 ID로 받아들이지 않는 경계
        if (!requestId.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")) {
            throw new IllegalArgumentException("A server UUID is required");
        }

        // 허용된 정적 필드로만 본문 구성
        ObjectNode root = mapper.createObjectNode();
        // 사전 등록한 출처 코드 연결
        root.put("source", settings.getSource());
        // 요청 한 번에 발급한 동일 발생 식별자 유지
        root.put("sourceEventId", requestId);
        // 사전 등록한 서비스 연결
        root.put("service", settings.getService());
        // 사전 등록한 운영 환경 연결
        root.put("environment", settings.getEnvironment());
        // UTC 시각을 직렬화 전에 한 번 확정
        root.put("occurredAt", occurredAt.toString());
        // 실제 예외 유무로만 유형 구분
        root.put("eventType", unhandled ? "UNHANDLED_EXCEPTION" : "HTTP_5XX");
        // 미처리 예외의 기본 200 상태를 임의 500으로 바꾸지 않는 계약
        if (status >= 500 && status <= 599) {
            // 실제 관찰한 서버 실패 상태만 포함
            root.put("httpStatus", status);
        }

        // 원시 URL 대신 양쪽에 사전 등록한 매핑만 전달
        boolean located = METHODS.contains(method) && settings.getAllowedRoutes().contains(route);
        // 예외 없는 HTTP 오류에는 등록된 위치가 필수
        if (StringUtil.isEmpty(failure) && !located) {
            // 원시 경로나 가짜 예외를 만들지 않고 수집 생략
            return new byte[0];
        }

        // 요청 식별자는 서버 생성값만 전달
        ObjectNode context = root.putObject("requestContext");
        // 원본 요청과 별개인 익명 상관 식별자
        context.put("requestId", requestId);
        // 두 서버가 허용한 위치만 전달
        if (located) {
            // 허용 목록의 메서드 연결
            context.put("method", method);
            // 서버 매핑 패턴 연결
            context.put("route", route);
        }

        // 실제 예외가 있는 경우에만 구조적 진단 추출
        if (!StringUtil.isEmpty(failure)) {
            // 예외 메시지·SQL·toString을 제외한 근거 생성
            setException(root, failure);
        }

        // 요청·Throwable 참조를 캡처하기 전에 직렬화 완료
        byte[] payload = mapper.writeValueAsBytes(root);
        // 수신 본문 상한을 넘어가는 이벤트의 네트워크 전송 차단
        if (payload.length > 262144) {
            throw new IllegalArgumentException("Aegis payload exceeds the intake limit");
        }

        // 큐와 네트워크에 전달할 안전한 JSON 바이트
        return payload;
    }

    private void setException(ObjectNode root, Throwable failure) {
        // 사용자 정의 예외 문자열 변환 없이 런타임 클래스만 사용
        String type = failure.getClass().getName();
        // 수신 예외 클래스 계약을 위반한 데이터는 전송 제외
        if (!isClass(type)) {
            throw new IllegalArgumentException("Invalid exception class");
        }

        // 예외 메시지 필드 자체를 생성하지 않는 최소 진단
        ObjectNode exception = root.putObject("exception");
        // 실제 예외 클래스 연결
        exception.put("type", type);
        // 수신기의 fp1·ctx1 파서가 이해하는 제한된 스택 배열
        ArrayNode stack = exception.putArray("stackTrace");
        // 비어 있는 실제 스택에서도 클래스를 근거로 유지
        stack.add(type);
        // equals/hashCode도 호출하지 않는 원인 순환 방지 집합
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = failure;
        int depth = 0;
        // 원인 깊이·순환·출력 행수를 동시에 제한
        while (!StringUtil.isEmpty(current) && depth < MAX_CAUSES && seen.add(current)) {
            // 실제 원인 클래스의 안전한 식별자 확인
            String currentType = current.getClass().getName();
            // 잘못된 클래스 이름은 원인 경계에서 중단
            if (!isClass(currentType)) {
                break;
            }

            // 최초 예외 클래스는 exception.type과 스택 첫 행으로 표현
            if (depth > 0) {
                // 원인 메시지를 읽지 않는 fp1 원인 경계
                stack.add("Caused by: " + currentType);
            }

            // 각 원인의 애플리케이션 위치를 우선 보존
            setFrames(stack, current.getStackTrace());
            // 제한 깊이의 실제 원인만 다음 순회 대상으로 선택
            current = current.getCause();
            depth++;
        }
    }

    /**
     * 공통 처리기가 503으로 변환한 실제 예외를 현재 요청 종료까지만 보관
     *
     * @author SeungHyeon.Kang
     * @param failure 실제로 처리한 서버 예외
     */
    public static void setHandledFailure(Throwable failure) {
        // 직접 호출 테스트처럼 요청 문맥이 없는 경우 기존 처리 계약 유지
        try {
            // 현재 스레드의 요청만 조회하며 별도 요청·전송 작업 미생성
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
                // 필터가 제거할 요청 범위에만 원인 참조 임시 보관
                attributes.getRequest().setAttribute(HANDLED_FAILURE, failure);
            }
        }

        // 선택적 원인 보존의 실패도 원래 503 응답을 교체하지 않는 경계
        catch (RuntimeException error) {
            // 원문 오류 없는 최소 진단 실패 관찰
            log.warn("event=aegis_delivery result=context_unavailable");
        }
    }

    private void setFrames(ArrayNode stack, StackTraceElement[] frames) {
        // 무제한 진단 적재 없이 핵심 프레임만 보관
        List<String> application = new ArrayList<>();
        // 애플리케이션 위치가 없는 원인의 제한된 대체 위치
        List<String> fallback = new ArrayList<>();
        // shortcut: 프레임 탐색 1024개, 실제 원인 위치가 더 깊은 사례 확인 시 별도 진단 검토
        for (int index = 0; index < Math.min(frames.length, MAX_SCAN); index++) {
            // StackTraceElement.toString도 사용하지 않는 안전한 직접 조립
            String frame = getFrame(frames[index]);
            // 식별자 허용 형식 밖의 프레임은 외부 전송 제외
            if (StringUtil.isEmpty(frame)) {
                continue;
            }

            // 실제 서비스 패키지의 발생 위치 우선
            if (frames[index].getClassName().startsWith("org.our.sadari.") && application.size() < 3) {
                // 원래 순서의 애플리케이션 위치 보존
                application.add(frame);
            }

            // 서비스 프레임이 없는 라이브러리 원인의 대체 근거
            if (fallback.size() < 3) {
                // 상위 세 개 위치만 보관
                fallback.add(frame);
            }
        }

        // 원인별 최대 세 프레임으로 깊은 원인도 50행 안에 보존
        for (String frame : application.isEmpty() ? fallback : application) {
            // 직접 검증한 제한 프레임만 JSON에 추가
            stack.add(frame);
        }
    }

    private String getFrame(StackTraceElement frame) {
        // 프레임에 임의 문자열이 주입되어도 경로·원문 전송 방지
        if (!isClass(frame.getClassName())
                || !frame.getMethodName().matches("[A-Za-z_$<>][A-Za-z0-9_$<>]{0,127}")) {
            // 수신기가 위치로 해석할 수 없는 프레임 생략
            return "";
        }

        // 전체 경로를 제외한 컴파일 시 파일 이름만 사용
        String file = frame.getFileName();
        // 파일명에 들어간 경로·개인정보·제어 문자 차단
        if (StringUtil.isEmpty(file) || !file.matches("[A-Za-z_$][A-Za-z0-9_.$-]{0,127}\\.java")) {
            file = "Unknown Source";
        }

        // 유효한 소스 줄 번호가 있는 경우에만 위치에 포함
        if (frame.getLineNumber() >= 0 && !"Unknown Source".equals(file)) {
            file += ":" + frame.getLineNumber();
        }

        // fp1과 ctx1의 표준 프레임 문법 유지
        String result = "at " + frame.getClassName() + "." + frame.getMethodName() + "(" + file + ")";
        // 줄 단위 상한은 자르지 않고 유효한 프레임만 반환
        return result.length() <= 512 && !isSecret(result) ? result : "";
    }

    private boolean isClass(String type) {
        // 익명 진단에 허용되는 Java 클래스 식별자만 반환
        return type.length() <= 256 && type.matches("[A-Za-z_$][A-Za-z0-9_.$]*") && !isSecret(type);
    }

    private boolean isSecret(String value) {
        // 현재 송신 키가 구조적 식별자에 섞인 경우도 전송 차단
        return !StringUtil.isEmpty(settings.getWebhookKey()) && value.contains(settings.getWebhookKey());
    }

    private AegisSettings getSnapshot(AegisSettings configuration) {
        // Spring 바인딩 객체를 비공개 전용 값으로 복사
        AegisSettings snapshot = new AegisSettings();
        // 활성화 값 고정
        snapshot.setEnabled(configuration.isEnabled());
        // 검증할 단일 목적지 고정
        snapshot.setEndpoint(configuration.getEndpoint());
        // 전용 자격 증명 고정
        snapshot.setWebhookKey(configuration.getWebhookKey());
        // 등록 출처 고정
        snapshot.setSource(configuration.getSource());
        // 등록 서비스 고정
        snapshot.setService(configuration.getService());
        // 등록 환경 고정
        snapshot.setEnvironment(configuration.getEnvironment());
        // 외부 Set 변경이 허용 라우트에 반영되지 않는 경계
        snapshot.setAllowedRoutes(StringUtil.isEmpty(configuration.getAllowedRoutes()) ? Set.of() : Set.copyOf(configuration.getAllowedRoutes()));
        // 대기열 상한 고정
        snapshot.setQueueCapacity(configuration.getQueueCapacity());
        // 연결 제한 고정
        snapshot.setConnectTimeoutMillis(configuration.getConnectTimeoutMillis());
        // 요청 전체 제한 고정
        snapshot.setRequestTimeoutMillis(configuration.getRequestTimeoutMillis());
        // 외부에 노출하지 않는 복사본 반환
        return snapshot;
    }

    private void setDelivery(byte[] payload, String requestId) {
        // 한 번의 요청만 수행하며 실패·불명확 결과도 재전송 제외
        try {
            // 단일 서버 설정 목적지와 동일 발생 식별자 연결
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofMillis(settings.getRequestTimeoutMillis()))
                    .header("Content-Type", "application/json")
                    .header("X-Aegis-Webhook-Key", settings.getWebhookKey())
                    .header("Idempotency-Key", requestId).POST(HttpRequest.BodyPublishers.ofByteArray(payload)).build();
            // 오류 응답도 본문 버퍼링 없이 헤더와 스트림 핸들만 수신
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            // 크기와 전송 종료를 신뢰할 수 없는 본문을 읽지 않고 즉시 해제
            try (InputStream ignored = response.body()) {
                // 접수·replay 외 상태는 성공으로 분류하지 않는 고정 결과
                String result = switch (response.statusCode()) {
                    case 200, 202 -> "accepted";
                    case 401 -> "unauthorized";
                    case 409 -> "conflict";
                    case 429 -> "rate_limited";
                    default -> "failed";
                };
                // 실제 접수만 정상 결과로 기록
                if ("accepted".equals(result)) {
                    // 원시 주소·키·응답 본문 없는 접수 관찰
                    log.info("event=aegis_delivery requestId={} result={} status={}"
                           , requestId, result, response.statusCode());
                }

                // 인증·충돌·제한·서버 실패는 성공과 구분되는 경고
                else {
                    // 원시 응답 없는 실패 상태 관찰
                    log.warn("event=aegis_delivery requestId={} result={} status={}"
                           , requestId, result, response.statusCode());
                }
            }
        }

        // 종료 시 현재 전송을 중단하고 인터럽트 상태 복원
        catch (InterruptedException error) {
            // 다른 작업으로 인터럽트가 유실되지 않도록 복원
            Thread.currentThread().interrupt();
            // 결과 불명확을 성공으로 표시하지 않는 최소 로그
            log.warn("event=aegis_delivery requestId={} result=interrupted", requestId);
        }

        // 연결·타임아웃·응답 실패를 격리하고 재시도 없이 종료
        catch (IOException | RuntimeException error) {
            // 예외 메시지에 포함될 수 있는 목적지와 자격 증명 제외
            log.warn("event=aegis_delivery requestId={} result=unknown", requestId);
        }
    }

    private void setValidation() {
        // 활성화된 설정만 검사하며 오류에 거절값을 포함하지 않는 계약
        if (StringUtil.isEmpty(settings.getWebhookKey()) || !settings.getWebhookKey().matches("[a-f0-9]{64}")
                || !isIdentity(settings.getSource(), 32) || !isIdentity(settings.getService(), 64)
                || isSecret(settings.getSource()) || isSecret(settings.getService())
                || settings.getQueueCapacity() < 1 || settings.getQueueCapacity() > 256
                || settings.getConnectTimeoutMillis() < 1 || settings.getConnectTimeoutMillis() > 10000
                || settings.getRequestTimeoutMillis() < settings.getConnectTimeoutMillis()
                || settings.getRequestTimeoutMillis() > 30000 || StringUtil.isEmpty(settings.getAllowedRoutes())) {
            throw new IllegalStateException("Missing or invalid Aegis collector configuration");
        }

        // 수신기와 동일한 정적 라우트 형식 검증
        for (String route : settings.getAllowedRoutes()) {
            // 원시 URL·쿼리·개인 식별 경로를 설정으로 우회하지 않는 형식 경계
            if (route.length() > 256 || !route.matches("/[A-Za-z0-9_/{}/.:-]*")
                    || route.contains("..") || route.contains("//") || isSecret(route)) {
                throw new IllegalStateException("Invalid Aegis route configuration");
            }
        }
    }

    private boolean isIdentity(String value, int maximum) {
        // 수신 등록 코드의 길이와 허용 문자 확인
        return !StringUtil.isEmpty(value) && value.length() <= maximum && value.matches("[A-Za-z0-9][A-Za-z0-9_.-]*");
    }

    private URI getEndpoint() {
        // URI 파싱 오류의 원문 주소도 외부 로그에 전파하지 않는 경계
        try {
            // 운영자가 설정한 주소만 단일 목적지로 해석
            URI uri = URI.create(settings.getEndpoint());
            // 평문 HTTP는 외부 네트워크가 없는 정확한 loopback 테스트 주소만 허용
            boolean loopback = Set.of("localhost", "127.0.0.1", "[::1]").contains(uri.getHost());
            // 경로·인증·쿼리·fragment 우회와 상대 주소 차단
            if (StringUtil.isEmpty(uri.getHost()) || uri.getRawUserInfo() != null
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !"/api/v1/triage/events".equals(uri.getRawPath())
                    || !("https".equals(uri.getScheme()) || (loopback && "http".equals(uri.getScheme())))) {
                throw new IllegalArgumentException();
            }

            // 검증한 단일 웹훅 주소 반환
            return uri;
        }

        // 파싱 오류에 원문이나 원인 객체를 연결하지 않는 고정 오류
        catch (IllegalArgumentException | NullPointerException error) {
            throw new IllegalStateException("Invalid Aegis endpoint configuration");
        }
    }

    private Thread getThread(Runnable task) {
        // 서버 종료를 막지 않는 전용 작업 스레드
        Thread thread = new Thread(task, "aegis-delivery");
        // 종료 시 비영속 진단 대기열을 기다리지 않는 정책
        thread.setDaemon(true);
        // 일반 업무용 Boot 실행기에 등록하지 않는 스레드 반환
        return thread;
    }

    /**
     * 애플리케이션 종료 시 대기 진단 폐기와 진행 전송 중단
     *
     * @author SeungHyeon.Kang
     */
    @PreDestroy
    public void close() {
        // 기본 비활성 수집기는 종료할 자원도 미생성
        if (!StringUtil.isEmpty(worker)) {
            // 진단 보존을 위해 업무 종료를 지연하지 않는 정책
            worker.shutdownNow();
        }
    }
}
