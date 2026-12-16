package org.our.sadari.user.auth.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.Cookie;
import java.time.LocalDateTime;
import java.util.Collection;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.our.sadari.global.common.result.ResultData;
import org.our.sadari.global.common.logging.RequestLogFilter;
import org.our.sadari.global.file.service.FileService;
import org.our.sadari.global.security.jwt.JwtProvider;
import org.our.sadari.global.security.jwt.TokenRedisService;
import org.our.sadari.push.service.PushService;
import org.our.sadari.user.auth.provider.KakaoAuthProvider;
import org.our.sadari.user.auth.service.AuthService;
import org.our.sadari.user.dto.AuthStateDto;
import org.our.sadari.user.mapper.UserMapper;
import org.our.sadari.user.dto.UserWithdrawalDto;
import org.our.sadari.user.service.UserWithdrawalService;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * fileName       : AuthLoginControllerTest
 * author         : SeungHyeon.Kang
 * date           : 2026-08-24
 * description    : OAuth 상태값 결속과 실패 콜백의 기존 세션 보존을 검증
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-08-24        SeungHyeon.Kang    OAuth 로그인 CSRF 및 세션 보존 검증 추가
 * 2026-09-13        HanWon.Jang    탈퇴 완료 화면 삭제 예정일 검증
 * 2026-09-17        HanWon.Jang    OAuth 로그인 실패 이동 검증
 * 2026-09-19        SeungHyeon.Kang    콜백 업무 결과 로그 전달 검증
 * 2026-12-16        SeungHyeon.Kang    초기 인증 Redis 통합 조회 검증
 */
@ExtendWith(MockitoExtension.class)
class AuthLoginControllerTest {

    @Mock
    private AuthService authService;
    @Mock
    private KakaoAuthProvider kakaoAuthProvider;
    @Mock
    private JwtProvider jwtProvider;
    @Mock
    private TokenRedisService tokenRedisService;
    @Mock
    private UserMapper userMapper;
    @Mock
    private UserWithdrawalService userWithdrawalService;
    @Mock
    private FileService fileService;
    @Mock
    private PushService pushService;

    // OAuth 로그인 컨트롤러 단위 테스트 대상
    private AuthLoginController authLoginController;

    /** 각 테스트에서 OAuth 컨트롤러와 쿠키 환경 설정을 구성 */
    @BeforeEach
    void setUp() {
        // 인증 흐름의 모든 의존 객체를 대역으로 연결
        authLoginController = new AuthLoginController(
                authService
              , kakaoAuthProvider
              , jwtProvider
              , tokenRedisService
              , userMapper
              , userWithdrawalService
              , fileService
              , pushService
        );
        // 콜백 리다이렉트와 로컬 테스트 쿠키에 사용할 설정값을 주입
        ReflectionTestUtils.setField(authLoginController, "frontDomain", "https://front.example");
        ReflectionTestUtils.setField(authLoginController, "cookieSecure", false);
        ReflectionTestUtils.setField(authLoginController, "cookieSameSite", "Lax");
    }

    /** 인증 상태와 화면 언어를 한 번의 초기 응답으로 반환 */
    @Test
    void returnsAuthBootstrap() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie("accessToken", "valid-access"));
        when(jwtProvider.validateAccessToken("valid-access")).thenReturn(true);
        when(jwtProvider.getTokenId("valid-access")).thenReturn("token-id");
        when(jwtProvider.getUserNumb("valid-access")).thenReturn(31L);
        when(jwtProvider.getSessionId("valid-access")).thenReturn("session-id");
        when(tokenRedisService.getAccessState("token-id", 31L, "session-id"))
                .thenReturn(new TokenRedisService.AccessState(false, true, "ACTIVE"));
        AuthStateDto authState = new AuthStateDto();
        authState.setUserStat("ACTIVE");
        authState.setOnbdYsno("Y");
        authState.setEnglishYsno("N");
        when(userMapper.getAuthState(31L)).thenReturn(authState);

        ResultData result = authLoginController.tokenCheck(request);

        assertEquals(200, result.getCode());
        assertEquals(authState, result.getData());
        verify(tokenRedisService).getAccessState("token-id", 31L, "session-id");
        verify(tokenRedisService).uptUserStatus(31L, "ACTIVE");
    }

    /** 서버 삭제 예정일을 영구 탈퇴 완료 화면에 전달하는지 검증 */
    @Test
    void withdrawalPassesDeleteDay() throws Exception {
        // 서버에 저장된 영구 탈퇴 처리 결과 생성
        UserWithdrawalDto withdrawal = new UserWithdrawalDto();
        // 영구 탈퇴 완료 화면 유형 설정
        withdrawal.setWthdType("HARD");
        // 신청일로부터 30일 뒤의 삭제 예정일 설정
        withdrawal.setDeltDate(LocalDateTime.of(2026, 10, 13, 12, 0));
        // 탈퇴 콜백 성공 시 저장된 예정 정보를 반환하도록 구성
        when(userWithdrawalService.setWithdrawalCallback("code", "withdrawal-state"))
                .thenReturn(ResultData.success(withdrawal));
        // 쿠키 만료와 완료 화면 이동을 수집할 응답 생성
        MockHttpServletResponse response = new MockHttpServletResponse();
        // 검증된 탈퇴 재인증 콜백 실행
        authLoginController.kakaoAuthLogin("code", "withdrawal-state", new MockHttpServletRequest(), response);
        // 서버 삭제 예정일이 완료 화면 URL에 전달되는지 검증
        assertEquals("https://front.example/withdrawal/result?success=Y&type=HARD&deleteDate=2026-10-13",
                response.getRedirectedUrl());
    }

    /** 로그인 시작 시 동일한 일회성 state가 HttpOnly 쿠키와 Kakao URL에 포함됨 */
    @Test
    void loginStartSetsState() throws Exception {
        // Provider가 전달받은 상태값을 포함한 테스트 인가 URL을 반환하도록 구성
        when(kakaoAuthProvider.getKakaoLoginUrl(anyString()))
                .thenAnswer(invocation -> "https://kakao.example/authorize?state=" + invocation.getArgument(0));
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 일반 Kakao 로그인을 시작
        authLoginController.getKakaoAuthorization(response);

        // Provider에 전달된 일회성 상태값을 조회
        ArgumentCaptor<String> stateCaptor = ArgumentCaptor.forClass(String.class);
        verify(kakaoAuthProvider).getKakaoLoginUrl(stateCaptor.capture());
        String state = stateCaptor.getValue();
        String stateCookie = response.getHeader(HttpHeaders.SET_COOKIE);
        // 추측하기 어려운 로그인 전용 상태값과 HttpOnly 제한 쿠키를 확인
        assertTrue(state.startsWith("login_"));
        assertNotNull(stateCookie);
        assertTrue(stateCookie.contains("oauthLoginState=" + state));
        assertTrue(stateCookie.contains("HttpOnly"));
        assertTrue(stateCookie.contains("Path=/api/oauth/callback/kakao"));
        // Kakao 인가 URL에도 쿠키와 같은 상태값이 전달되는지 확인
        assertEquals("https://kakao.example/authorize?state=" + state, response.getRedirectedUrl());
    }

    /** 일치하지 않는 로그인 state 콜백은 로그인 처리와 기존 인증 쿠키를 변경하지 않음 */
    @Test
    void invalidStateKeepsSession() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(
                new Cookie("oauthLoginState", "login_expected")
              , new Cookie("accessToken", "existing-access")
              , new Cookie("refreshToken", "existing-refresh")
        );
        MockHttpServletResponse response = new MockHttpServletResponse();

        // 브라우저 쿠키와 다른 상태값의 콜백을 전달
        authLoginController.kakaoAuthLogin("untrusted-code", "login_attacker", request, response);

        // 실패 리다이렉트의 원문 상태값 없이 로그 문맥에 거절 이유 전달
        assertEquals("invalid_oauth_state", request.getAttribute(RequestLogFilter.SECURITY_REASON));

        // 검증되지 않은 인가 코드가 로그인 또는 탈퇴 서비스에 전달되지 않는지 확인
        verifyNoInteractions(authService, userWithdrawalService);
        // 실패 콜백이 기존 Access/Refresh 쿠키를 만료시키지 않는지 확인
        assertNoAuthCookieChange(response.getHeaders(HttpHeaders.SET_COOKIE));
        assertEquals("https://front.example/oauth?failed=Y", response.getRedirectedUrl());
    }

    /**
     * 일반 로그인 실패와 재가입 차단 실패를 OAuth 오류 화면으로 전달하는지 검증
     *
     * @author HanWon.Jang
     * @throws Exception OAuth 콜백 리다이렉트 실패
     */
    @Test
    void loginFailureRedirects() throws Exception {
        // 서버가 정상 로그인 콜백으로 인정할 상태값과 브라우저 정보를 구성
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setCookies(new Cookie("oauthLoginState", "login_expected"));
        request.addHeader(HttpHeaders.USER_AGENT, "Test browser");
        // 일반 로그인 실패의 리다이렉트 응답 수집
        MockHttpServletResponse response = new MockHttpServletResponse();
        ResultData loginResult = org.mockito.Mockito.mock(ResultData.class);
        // 일반 로그인 실패 응답을 구성
        when(loginResult.getCode()).thenReturn(400);
        when(authService.kakaoLogin(anyString(), anyString(), anyString()))
                .thenReturn(loginResult);

        // 검증된 상태값으로 로그인 실패 콜백을 실행
        authLoginController.kakaoAuthLogin("code", "login_expected", request, response);

        // HTTP 302를 로그인 성공으로 오인하지 않도록 실제 업무 코드 전달
        assertEquals(400, request.getAttribute(RequestLogFilter.RESULT_CODE));

        // OAuth 화면이 인증 재조회 없이 실패 안내를 표시할 주소인지 검증
        assertEquals("https://front.example/oauth?failed=Y", response.getRedirectedUrl());

        // 정지된 탈퇴 계정에는 기존 전용 안내 사유도 함께 전달
        when(loginResult.getCode()).thenReturn(1005);
        MockHttpServletResponse blockedResponse = new MockHttpServletResponse();
        // 같은 로그인 콜백에서 재가입 차단 실패의 이동 주소 확인
        authLoginController.kakaoAuthLogin("code", "login_expected", request, blockedResponse);
        // 전용 정지 안내가 일반 실패 표시와 함께 전달되는지 검증
        assertEquals("https://front.example/oauth?failed=Y&blocked=suspension", blockedResponse.getRedirectedUrl());
    }

    /** 탈퇴 재인증 처리 실패 시에도 기존 인증 쿠키를 유지 */
    @Test
    void withdrawalKeepsSession() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        ResultData withdrawalResult = org.mockito.Mockito.mock(ResultData.class);
        // 탈퇴 상태값 검증 또는 계정 확인에 실패한 결과를 구성
        when(withdrawalResult.getCode()).thenReturn(400);
        when(userWithdrawalService.setWithdrawalCallback("code", "withdrawal-state"))
                .thenReturn(withdrawalResult);

        // 실패하는 탈퇴 재인증 콜백을 실행
        authLoginController.kakaoAuthLogin("code", "withdrawal-state", request, response);

        // 탈퇴 실패 리다이렉트도 공통 완료 로그에서 판별
        assertEquals(400, request.getAttribute(RequestLogFilter.RESULT_CODE));

        // 탈퇴 서비스 호출 뒤에도 인증 쿠키 만료 응답이 없는지 확인
        verify(userWithdrawalService).setWithdrawalCallback("code", "withdrawal-state");
        assertNoAuthCookieChange(response.getHeaders(HttpHeaders.SET_COOKIE));
        assertEquals("https://front.example/withdrawal/result?success=N", response.getRedirectedUrl());
    }

    /** 인증 쿠키를 추가하거나 만료하는 Set-Cookie 응답이 없는지 확인 */
    private void assertNoAuthCookieChange(Collection<String> setCookieHeaders) {
        // 기존 로그인 세션을 나타내는 두 쿠키명이 응답에 포함되지 않았는지 확인
        assertTrue(setCookieHeaders.stream().noneMatch(header -> header.startsWith("accessToken=")));
        assertTrue(setCookieHeaders.stream().noneMatch(header -> header.startsWith("refreshToken=")));
    }
}
