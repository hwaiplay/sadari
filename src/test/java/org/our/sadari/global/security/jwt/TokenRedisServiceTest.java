package org.our.sadari.global.security.jwt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * fileName       : TokenRedisServiceTest
 * author         : SeungHyeon.Kang
 * date           : 2026-12-16
 * description    : 요청 인증 Redis 통합 조회 결과 변환을 검증
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-12-16        SeungHyeon.Kang    최초 생성
 */
class TokenRedisServiceTest {

    /** 정상 Redis 응답에서 차단, 세션과 회원 상태를 함께 복원 */
    @Test
    void parsesAccessState() {
        TokenRedisService.AccessState state = TokenRedisService.parseAccessState("0|31|ACTIVE", 31L);

        assertFalse(state.blacklisted());
        assertTrue(state.sessionActive());
        assertEquals("ACTIVE", state.userStat());
    }

    /** 손상된 Redis 응답은 인증을 허용하지 않는 상태로 변환 */
    @Test
    void rejectsBadAccessState() {
        TokenRedisService.AccessState state = TokenRedisService.parseAccessState("invalid", 31L);

        assertFalse(state.blacklisted());
        assertFalse(state.sessionActive());
        assertNull(state.userStat());
    }
}
