package org.our.sadari.global.security.jwt;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.RequiredArgsConstructor;
import org.our.sadari.global.common.logging.RequestLogFilter;
import org.our.sadari.global.common.constant.Constant;
import org.our.sadari.global.common.util.StringUtil;
import org.our.sadari.user.dto.UserDto;
import org.our.sadari.user.mapper.UserMapper;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * fileName       : JwtFilter
 * author         : SeungHyeon.Kang
 * date           : 2026-03-22
 * description    : 인증과 보안 요청의 인증 상태를 검사
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-03-22        SeungHyeon.Kang    최초 생성
 * 2026-07-30        SeungHyeon.Kang    제한 회원 API 접근 제어 추가
 * 2026-07-31        SeungHyeon.Kang    정지 회원의 계정 처리 API 접근 차단
 * 2026-08-11        SeungHyeon.Kang    기기별 세션 유효성 검사와 DB 상태 보정 추가
 * 2026-08-13        SeungHyeon.Kang    제한 상태 CSRF·탈퇴 접근 허용
 * 2026-09-03        SeungHyeon.Kang      로컬 간편 로그인 필터 제외
 * 2026-09-19        SeungHyeon.Kang         운영 로그 및 안전한 오류 진단
 * 2026-12-16        SeungHyeon.Kang    요청 인증 Redis 조회 통합
 */
@Component
@RequiredArgsConstructor
public class JwtFilter extends OncePerRequestFilter {

    // 접근 TOKEN COOKIE 명칭 설정값
    private static final String ACCESS_TOKEN_COOKIE_NAME = "accessToken";
    // REFRESH TOKEN API URI 설정값
    private static final String REFRESH_TOKEN_API_URI = "/api/oauth/refresh";
    // loc 프로필의 개발용 로그인 API URI
    private static final String LOCAL_LOGIN_API_URI = "/api/oauth/local-login";
    // 영구 삭제 대기 회원에게 허용할 회원 탈퇴 API 접두사
    private static final String WITHDRAWAL_API_PREFIX = "/api/user/withdrawal";
    // 영구 삭제 대기 회원에게 허용할 로그아웃 API URI
    private static final String LOGOUT_API_URI = "/api/oauth/logout";
    // 영구 삭제 대기 회원에게 허용할 토큰 검사 API URI
    private static final String TOKEN_CHECK_API_URI = "/api/oauth/tokenCheck";
    // 제한 상태 회원의 허용된 변경 요청에 사용할 CSRF Token API URI
    private static final String CSRF_TOKEN_API_URI = "/api/oauth/csrf";
    // 정지 회원에게 허용할 정지 상태 조회 API URI
    private static final String SUSPENSION_STATUS_API_URI = "/api/user/suspension";
    // 정지 회원에게 허용할 고객문의 API 접두사
    private static final String INQUIRY_API_PREFIX = "/api/inquiries";

    // Jwt 외부 연동 제공 객체
    private final JwtProvider jwtProvider;
    // TokenRedis 업무 처리 서비스
    private final TokenRedisService tokenRedisService;
    // Redis 상태 캐시 누락 시 계정 원본 상태를 조회할 데이터 접근 객체
    private final UserMapper userMapper;

    /**
     * HTTP 요청 헤더/쿠키에서 Access Token을 추출하여 유효성 및 블랙리스트 등록 여부를 검증한 후 SecurityContext에 인증 객체를 등록
     *
     * @author SeungHyeon.Kang
     * @param request 서블릿 요청 객체
     * @param response 서블릿 응답 객체
     * @param filterChain 서블릿 필터 체인
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain) throws ServletException, IOException {
        // extractAccessToken 호출로 요청에서 인증 토큰을 추출
        String token = extractAccessToken(request);

        // Access Token이 존재하고, 서명/만료시간이 유효하며, Redis 블랙리스트(로그아웃된 토큰)에 등록되지 않은 경우 인증 객체를 생성
        if (!StringUtil.isEmpty(token) && jwtProvider.validateAccessToken(token)) {
            // 토큰에 기록된 회원 번호를 조회
            Long userNumb = jwtProvider.getUserNumb(token);
            // 토큰에 기록된 기기별 로그인 세션 식별자를 조회
            String sessionId = jwtProvider.getSessionId(token);
            // 블랙리스트, 세션 소유자와 회원 상태를 한 번의 Redis 왕복으로 조회
            TokenRedisService.AccessState accessState = tokenRedisService.getAccessState(
                    jwtProvider.getTokenId(token), userNumb, sessionId
            );

            // 로그아웃으로 차단된 Access Token은 인증 객체를 만들지 않음
            if (accessState.blacklisted()) {
                filterChain.doFilter(request, response);
                return;
            }

            // 현재 또는 전체 기기 로그아웃으로 제거된 세션이면 인증 객체를 만들지 않음
            if (!accessState.sessionActive()) {
                // 사용자와 세션 식별값 없이 인증 제외 원인 기록
                request.setAttribute(RequestLogFilter.SECURITY_REASON, "inactive_session");
                // 인증 없이 남은 필터 체인을 수행
                filterChain.doFilter(request, response);
                // 제거된 세션의 요청 처리를 종료
                return;
            }

            // getAuthentication 조회로 후속 처리에 필요한 데이터를 가져옴
            Authentication authentication = jwtProvider.getAuthentication(token);
            // 한 요청에서 동일 Redis 회원 상태를 한 번만 조회
            String userStat = accessState.userStat();

            // 상태 캐시가 없으면 ACTIVE로 추정하지 않고 DB 계정 원본으로 보정
            if (StringUtil.isEmpty(userStat)) {
                // 계정 원본을 회원 번호로 조회
                UserDto savedUser = userMapper.getUserByNumb(userNumb);
                // 물리 삭제됐거나 조회할 수 없는 회원은 인증 객체를 만들지 않음
                if (StringUtil.isEmpty(savedUser) || StringUtil.isEmpty(savedUser.getUserStat())) {
                    // 조회 실패와 정상 권한 거절을 구분하는 원인 기록
                    request.setAttribute(RequestLogFilter.SECURITY_REASON, "account_unavailable");
                    // 인증 없이 남은 필터 체인을 수행
                    filterChain.doFilter(request, response);
                    // 존재하지 않는 회원의 요청 처리를 종료
                    return;
                }

                // DB의 현재 계정 상태를 이번 요청 판단값으로 사용
                userStat = savedUser.getUserStat();
                // 다음 요청부터 같은 상태를 사용하도록 Redis 캐시를 채움
                tokenRedisService.uptUserStatus(userNumb, userStat);
            }

            // 영구 삭제 대기 회원은 상태 조회, 취소, 로그아웃 이외의 API를 사용할 수 없음
            if (Constant.USER_STAT_DELETE_PENDING.equals(userStat)
                    && !isDeletePendingPath(request.getRequestURI())) {
                // 제한된 회원 상태의 일반 API 요청을 권한 없음으로 응답
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                // 사용자 식별값 없이 계정 제한 원인 기록
                request.setAttribute(RequestLogFilter.SECURITY_REASON, "account_restricted");
                // 영구 삭제 대기 회원 요청의 필터 처리를 종료
                return;
            }

            // 비활성화 회원은 같은 Kakao 계정 재로그인과 로그아웃 이외의 일반 API를 사용할 수 없음
            if (Constant.USER_STAT_WITHDRAWN.equals(userStat)
                    && !isWithdrawnAllowedPath(request.getRequestURI())) {
                // 비활성화 회원의 일반 서비스 API 요청을 권한 없음으로 응답
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                // 사용자 식별값 없이 계정 제한 원인 기록
                request.setAttribute(RequestLogFilter.SECURITY_REASON, "account_restricted");
                // 비활성화 회원 요청의 필터 처리를 종료
                return;
            }

            // 관리자 정지 회원은 정지 안내와 로그아웃 이외의 API를 사용할 수 없음
            if (Constant.USER_STAT_SUSPENDED.equals(userStat)
                    && !isSuspendedAllowedPath(request.getRequestURI())) {
                // 정지 회원의 일반 서비스 API 요청을 권한 없음으로 응답
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                // 사용자 식별값 없이 계정 제한 원인 기록
                request.setAttribute(RequestLogFilter.SECURITY_REASON, "account_restricted");
                // 정지 회원 요청의 필터 처리를 종료
                return;
            }

            // SecurityContext에 Authentication 객체를 세팅하여 이 후 컨트롤러에서 @AuthenticationPrincipal 등으로 유저 정보를 참조할 수 있도록 처리
            SecurityContextHolder.getContext().setAuthentication(authentication);
        }

        // JWT 검증 뒤 남은 보안 필터 체인을 계속 실행
        filterChain.doFilter(request, response);
    }

    /**
     * 특정 요청 URI에 대해 해당 JWT 필터 수행을 건너뛸지 여부를 결정
     * 인증 Controller가 직접 검증하는 요청과 로컬 개발용 계정 전환은 중복 JWT 검사를 하지 않도록 제외
     *
     * @author SeungHyeon.Kang
     * @param request 서블릿 요청 객체
     * @return 필터 제외 여부 (true: 필터 미실행, false: 필터 실행)
     */
    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 인증 Controller가 직접 검증하는 요청과 loc 전용 계정 전환 경로의 JWT 필터 제외 여부를 반환
        return REFRESH_TOKEN_API_URI.equals(request.getRequestURI())
                || LOCAL_LOGIN_API_URI.equals(request.getRequestURI())
                || TOKEN_CHECK_API_URI.equals(request.getRequestURI());
    }

    /**
     * HTTP 요청의 쿠키 목록에서 Access Token 쿠키 값을 추출
     *
     * @author SeungHyeon.Kang
     * @param request 서블릿 요청 객체
     * @return 추출된 Access Token 문자열 (존재하지 않을 경우 null)
     */
    private String extractAccessToken(HttpServletRequest request) {
        // 요청 헤더에 쿠키가 존재하지 않는 경우 null을 반환
        if (StringUtil.isEmpty(request.getCookies())) {
            // 조회하거나 생성할 값이 없음을 반환
            return null;
        }

        // 목록 또는 문자열 항목을 누락 없이 순차 처리하기 위한 반복 블록
        for (Cookie cookie : request.getCookies()) {
            // Access Token 쿠키명과 일치하는 쿠키가 존재하면 해당 토큰 값을 반환
            if (ACCESS_TOKEN_COOKIE_NAME.equals(cookie.getName())) {
                // HTTP 요청의 쿠키 목록에서 Access Token 쿠키 값을 추출 결과를 반환
                return cookie.getValue();
            }
        }

        // 조회하거나 생성할 값이 없음을 반환
        return null;
    }

    /**
     * 영구 삭제 대기 회원에게 허용된 최소 API 경로인지 확인
     *
     * @author SeungHyeon.Kang
     * @param requestUri 현재 요청 URI
     * @return 허용 경로 여부
     */
    private boolean isDeletePendingPath(String requestUri) {
        // 탈퇴 상태 확인과 취소 또는 인증 종료 경로만 허용
        return requestUri.startsWith(WITHDRAWAL_API_PREFIX)
                || LOGOUT_API_URI.equals(requestUri)
                || TOKEN_CHECK_API_URI.equals(requestUri)
                || CSRF_TOKEN_API_URI.equals(requestUri);
    }

    /**
     * 비활성화 회원에게 허용된 최소 인증 API 경로인지 확인
     *
     * @author SeungHyeon.Kang
     * @param requestUri 현재 요청 URI
     * @return 허용 경로 여부
     */
    private boolean isWithdrawnAllowedPath(String requestUri) {

        // 재로그인 전에는 인증 상태 확인과 로그아웃 경로만 허용
        return LOGOUT_API_URI.equals(requestUri)
                || TOKEN_CHECK_API_URI.equals(requestUri)
                || CSRF_TOKEN_API_URI.equals(requestUri);
    }

    /**
     * 정지 회원에게 정지 안내와 로그아웃 관련 API만 허용
     *
     * @author SeungHyeon.Kang
     * @param requestUri 확인할 요청 URI
     * @return 정지 상태에서 접근할 수 있으면 true
     */
    private boolean isSuspendedAllowedPath(String requestUri) {

        // 정지 상태 확인과 본인 고객문의 및 인증 종료 경로만 허용
        return SUSPENSION_STATUS_API_URI.equals(requestUri)
                || requestUri.startsWith(WITHDRAWAL_API_PREFIX)
                || requestUri.equals(INQUIRY_API_PREFIX)
                || requestUri.startsWith(INQUIRY_API_PREFIX + "/")
                || LOGOUT_API_URI.equals(requestUri)
                || TOKEN_CHECK_API_URI.equals(requestUri)
                || CSRF_TOKEN_API_URI.equals(requestUri);
    }
}
