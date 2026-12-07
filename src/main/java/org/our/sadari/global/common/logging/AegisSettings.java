package org.our.sadari.global.common.logging;

import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * fileName       : AegisSettings
 * author         : SeungHyeon.Kang
 * date           : 2026-12-07
 * description    : 익명 장애 웹훅의 명시적 활성화와 전송 한도 설정
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-12-07        SeungHyeon.Kang    최초 생성
 */
@Getter
@Setter
@ConfigurationProperties("app.aegis")
public class AegisSettings {

    // 명시적으로 켜기 전 외부 전송과 작업기 생성 차단
    private boolean enabled;
    // 운영자가 지정한 단일 수신 웹훅 주소
    private String endpoint = "";
    // 수신 출처 전용 소문자 hex 64자 비밀 키
    private String webhookKey = "";
    // 수신기에 사전 등록한 익명 출처 코드
    private String source = "SADARI";
    // 수신기에 사전 등록한 서비스 코드
    private String service = "sadari-api";
    // 실제 운영 이벤트로 한정하는 출처 환경
    private String environment = "prod";
    // 수신기에도 동일하게 등록할 서버 매핑 패턴
    private Set<String> allowedRoutes = Set.of();
    // 실행 중인 한 건과 별개인 대기열 최대 건수
    private int queueCapacity = 32;
    // 연결 수립 제한 밀리초
    private int connectTimeoutMillis = 1000;
    // 응답 헤더까지의 요청 전체 제한 밀리초
    private int requestTimeoutMillis = 2000;
}
