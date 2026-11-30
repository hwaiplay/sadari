package org.our.sadari.alim.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.sql.Connection;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.our.sadari.alim.dto.AlimDto;
import org.our.sadari.alim.mapper.AlimMapper;
import org.our.sadari.global.common.constant.Constant;
import org.our.sadari.global.common.result.ResultData;
import org.our.sadari.global.common.util.MessageUtils;
import org.our.sadari.push.service.PushService;
import org.our.sadari.social.service.UserBlockService;
import org.our.sadari.user.dto.UserSettingDto;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.our.sadari.push.dto.PushDto;
import org.our.sadari.push.mapper.PushMapper;
import org.our.sadari.push.service.PushServiceImpl;
import org.our.sadari.push.service.FirebaseMessagingProvider;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.scheduling.annotation.AsyncAnnotationBeanPostProcessor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * fileName       : AlimServiceImplTest
 * author         : SeungHyeon.Kang
 * date           : 2026-07-27
 * description    : 알림 로직의 동작을 검증
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-07-27        SeungHyeon.Kang    최초 생성
 * 2026-08-12        SeungHyeon.Kang    알림 아이콘 처리 검증
 * 2026-08-25        HanWon.Jang        템플릿 링크 우선 검증
 * 2026-08-27        SeungHyeon.Kang    알림번호 기반 라우팅과 사진 프로필 이동 검증
 * 2026-09-04        SeungHyeon.Kang    모임 채팅 알림 설정과 이동 경로 검증
 * 2026-09-14        HanWon.Jang        개인 알림의 차단 동시 실행 잠금 검증
 * 2026-09-15        HanWon.Jang        개인 알림 내부 발신자 저장 검증
 * 2026-11-23        SeungHyeon.Kang    커밋 후 푸시 동기 대기 검증
 * 2026-11-30        SeungHyeon.Kang    알림 페이지 오프셋 범위 검증
 */
@ExtendWith(MockitoExtension.class)
class AlimServiceImplTest {

    /**
     * 큰 페이지 번호도 음수 오프셋 없이 다음 페이지 확인용 한 건만 추가 조회하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void getAlimUsesLongOffset() {
        // 실제 Mapper에 전달할 페이지 경계를 캡처할 객체 생성
        org.mockito.ArgumentCaptor<AlimDto.AlimListReqDto> captured = org.mockito.ArgumentCaptor.forClass(AlimDto.AlimListReqDto.class);
        // 큰 페이지에서도 빈 목록 응답을 정상 처리
        when(alimMapper.getMyAlimList(any())).thenReturn(List.of());
        // 정수 최대 페이지 조회 요청
        ResultData result = alimService.getMyAlimList(31L, Integer.MAX_VALUE);
        // 입력 오프셋과 조회 상한 캡처
        verify(alimMapper).getMyAlimList(captured.capture());
        // 곱셈 전에 long 변환이 적용됐는지 확인
        assertEquals(21_474_836_460L, captured.getValue().getPageOffset());
        // 페이지 10건과 다음 페이지 확인용 한 건만 조회
        assertEquals(11, captured.getValue().getPageLimit());
        // 빈 큰 페이지도 기존 성공 응답 계약 유지
        assertEquals(200, result.getCode());
    }

    /**
     * 커밋 후 비동기 푸시가 대기해도 요청과 JDBC 연결이 반환되고 포화 시 알림 저장이 유지되는지 검증
     *
     * @author SeungHyeon.Kang
     * @throws Exception 격리된 트랜잭션 또는 비동기 테스트 실행 실패
     */
    @Test
    void commitDispatchesPush() throws Exception {
        // 운영 DB에 연결하지 않을 JDBC 대역 생성
        DataSource dataSource = mock(DataSource.class);
        // 커밋과 반환 시점을 확인할 JDBC 연결 대역 생성
        Connection connection = mock(Connection.class);
        // 알림 저장 트랜잭션에 사용할 연결 설정
        when(dataSource.getConnection()).thenReturn(connection);
        // 실제 트랜잭션 시작 조건 설정
        when(connection.getAutoCommit()).thenReturn(true);
        // 호출 서비스가 여는 실제 Spring 트랜잭션 경계 생성
        TransactionTemplate transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        // 발송 가능한 가상 알림 템플릿 생성
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        // 가상 알림 제목 설정
        template.setAlimTitl("테스트 알림");
        // 가상 알림 본문 설정
        template.setTempCont("푸시 대기 검증");
        // 활성 테스트 수신자 조회 결과 설정
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        // 외부 설정 조회 없이 가상 템플릿 사용
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        // 저장된 알림 번호를 반환할 DB 처리 대역 구성
        doAnswer(invocation -> {
            // 저장할 알림 데이터 조회
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            // 가상 저장 결과 식별값 설정
            alim.setAlimNumb(7L);
            // 알림 한 건 저장 결과 반환
            return 1;
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));
        // 푸시 호출 진입을 확인할 신호 생성
        CountDownLatch started = new CountDownLatch(1);
        // Firebase 통신 없이 푸시 완료 시점을 제어할 신호 생성
        CountDownLatch release = new CountDownLatch(1);
        // 비동기 푸시 완료와 테스트 종료 시점 분리
        CountDownLatch finished = new CountDownLatch(1);
        // 실제 PushService에 연결할 구독 조회 대역 생성
        PushMapper pushMapper = mock(PushMapper.class);
        // Firebase 통신 대역 생성
        FirebaseMessagingProvider firebase = mock(FirebaseMessagingProvider.class);
        // 비동기 작업의 가상 구독 생성
        PushDto.PushSubDto subscription = new PushDto.PushSubDto();
        // 실제 인증정보 대신 가상 구독 식별값 지정
        subscription.setEndpUrlx("test-token");
        // 실행 시점에 활성 구독 한 건만 조회
        when(pushMapper.getActivePushSubList(31L)).thenReturn(List.of(subscription));
        // 실제 커밋 콜백이 호출하는 Firebase 응답 대기 재현
        doAnswer(invocation -> {
            // 푸시 시작 전에 DB 커밋이 완료된 사실 확인
            verify(connection).commit();
            // 외부 푸시 호출 중 DB 트랜잭션이 없는지 확인
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            // 커밋 후 푸시 진입을 테스트 스레드에 전달
            started.countDown();
            // 테스트에서 허용할 때까지 푸시 완료 보류
            assertTrue(release.await(5, TimeUnit.SECONDS));
            // 완료된 외부 전송 신호 전달
            finished.countDown();
            // 실제 Firebase 요청 없이 푸시 대역 완료
            return true;
        }).when(firebase).send(any(), any(), any(), any(), any());
        // 운영 서비스의 Async와 Transactional 어노테이션을 검증할 실제 대상 생성
        PushServiceImpl pushTarget = new PushServiceImpl(pushMapper, firebase, new DefaultResourceLoader(), new ObjectMapper());
        // 실제 트랜잭션 어노테이션 해석기 생성
        TransactionInterceptor interceptor = new TransactionInterceptor();
        // 요청과 푸시 양쪽에 같은 JDBC 트랜잭션 관리자 적용
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        // 운영 메서드의 트랜잭션 전파 설정 적용
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        // 실제 푸시 메서드의 트랜잭션 프록시 생성
        ProxyFactory pushFactory = new ProxyFactory(pushTarget);
        // 비동기 어노테이션의 원본 클래스 탐색을 유지할 클래스 프록시 지정
        pushFactory.setProxyTargetClass(true);
        // 푸시 외부 호출의 트랜잭션 제외 설정 적용
        pushFactory.addAdvice(interceptor);
        // 포화 시 요청 스레드로 실행을 돌리지 않을 제한된 테스트 실행기 생성
        ThreadPoolTaskExecutor pushExecutor = new ThreadPoolTaskExecutor();
        // 포화 상태를 재현할 단일 작업 스레드 지정
        pushExecutor.setCorePoolSize(1);
        // 포화 시 추가 스레드 생성 방지
        pushExecutor.setMaxPoolSize(1);
        // 두 번째 작업의 접수 거절을 검증할 대기열 크기 지정
        pushExecutor.setQueueCapacity(0);
        // 테스트용 비동기 실행기 시작
        pushExecutor.initialize();
        // 운영 Async 어노테이션을 실제로 적용할 후처리기 생성
        AsyncAnnotationBeanPostProcessor async = new AsyncAnnotationBeanPostProcessor();
        // 테스트의 명시적 실행기를 비동기 프록시에 연결
        async.setExecutor(pushExecutor);
        // 실제 컨테이너와 같은 비동기 Advisor 초기화
        async.setBeanFactory(new org.springframework.beans.factory.support.DefaultListableBeanFactory());
        // 실제 어노테이션 기반 비동기 푸시 프록시 생성
        PushService asyncPush = (PushService) async.postProcessAfterInitialization(pushFactory.getProxy(), "pushService");
        // 운영과 같은 비동기 프록시를 사용하는 알림 서비스 생성
        AlimServiceImpl asyncAlim = new AlimServiceImpl(alimMapper, asyncPush, userBlockService);
        // 요청 처리 스레드를 대신할 실행기 생성
        ExecutorService executor = Executors.newSingleThreadExecutor();
        // 실패 경로에서도 대기 중인 작업을 정리할 경계
        try {
            // 알림 저장과 실제 Spring 커밋 콜백 실행
            Future<ResultData> result = executor.submit(() ->
                    // 푸시가 등록될 실제 호출부 트랜잭션 실행
                    transaction.execute(status -> {
                        // 알림 저장과 커밋 후 푸시 예약 수행
                        ResultData saved = asyncAlim.sendAlim(31L, "LIKE", "LIKE_REPORT"
                                                  , Constant.LIKE_TARGET_REPORT, 10L, null
                                                  , Map.of());
                        // 커밋 전에는 구독 조회와 Firebase 발송을 시작하지 않은 상태 확인
                        org.mockito.Mockito.verifyNoInteractions(pushMapper, firebase);
                        // 알림 저장 결과 반환
                        return saved;
                    }));
            // 커밋이 끝난 후 푸시가 대기 중인 시점 확인
            assertTrue(started.await(5, TimeUnit.SECONDS));
            // 외부 푸시 완료 전에 사용자 요청 성공 반환 확인
            assertEquals(200, result.get(5, TimeUnit.SECONDS).getCode());
            // 외부 푸시 대기 중에도 JDBC 연결이 반환된 상태 확인
            verify(connection).close();
            // 실행기가 포화된 상태에서도 다음 알림 저장과 커밋 성공 확인
            ResultData saturated = transaction.execute(status -> {
                // 푸시 접수 거절이 이미 저장한 알림을 실패로 바꾸지 않는지 검증
                return asyncAlim.sendAlim(31L, "LIKE", "LIKE_REPORT", Constant.LIKE_TARGET_REPORT, 10L, null, Map.of());
            });
            // 포화 상태의 기존 알림 성공 계약 확인
            assertEquals(200, saturated.getCode());
            // 외부 푸시 완료 허용
            release.countDown();
            // 비동기 푸시가 테스트 종료 전에 완료되는지 확인
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            // 롤백될 알림은 비동기 작업을 접수하지 않도록 실제 콜백 경계 실행
            transaction.execute(status -> {
                // 저장 후 롤백될 알림의 푸시 예약 생성
                asyncAlim.sendAlim(31L, "LIKE", "LIKE_REPORT", Constant.LIKE_TARGET_REPORT, 10L, null, Map.of());
                // 업무 실패로 인한 트랜잭션 롤백 지정
                status.setRollbackOnly();
                // 롤백 검증 경계 완료
                return null;
            });
            // 롤백된 알림의 구독 조회 미실행 확인
            verify(pushMapper).getActivePushSubList(31L);
        }

        // 비동기 테스트 실패 시에도 대기와 스레드 정리
        finally {
            // 푸시 대역의 대기 해제
            release.countDown();
            // 별도 푸시 실행기 종료
            pushExecutor.shutdown();
            // 테스트 실행기 종료
            executor.shutdownNow();
            // 잔여 요청 스레드 정리 확인
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }

    }

    // Alim 데이터 접근 객체
    @Mock
    private AlimMapper alimMapper;

    // Push 업무 처리 서비스
    @Mock
    private PushService pushService;

    // 사용자 간 양방향 차단 관계 조회 서비스
    @Mock
    private UserBlockService userBlockService;

    // 알림 서비스 단위 테스트 대상
    private AlimServiceImpl alimService;

    /**
     * 각 테스트가 독립된 Mock 의존성을 사용하는 알림 서비스 구현체를 구성
     *
     * @author SeungHyeon.Kang
     */
    @BeforeEach
    void setUp() {
        // 실제 공통 실패 메시지를 사용할 메시지 소스를 생성
        ResourceBundleMessageSource messageSource = new ResourceBundleMessageSource();
        // 테스트 메시지 프로퍼티 기준을 설정
        messageSource.setBasename("messages");
        // 한글 메시지 원문이 손상되지 않도록 인코딩을 설정
        messageSource.setDefaultEncoding("UTF-8");
        // 실패 응답이 실제 메시지 소스를 조회하도록 정적 객체를 초기화
        new MessageUtils().setMessageSource(messageSource);
        // 알림 서비스 단위 테스트 대상을 담을 객체를 생성
        alimService = new AlimServiceImpl(alimMapper, pushService, userBlockService);
        // 기존 알림 테스트는 모든 선택형 알림을 켠 사용자 설정을 기본으로 사용
        UserSettingDto setting = new UserSettingDto();
        setting.setLikeAlimYsno(Constant.COMM_YES);
        setting.setReplyAlimYsno(Constant.COMM_YES);
        setting.setFollowAlimYsno(Constant.COMM_YES);
        setting.setClubAlimYsno(Constant.COMM_YES);
        setting.setChatAlimYsno(Constant.COMM_YES);
        setting.setReportDueAlimYsno(Constant.COMM_YES);
        lenient().when(alimMapper.getUserAlimSetting(anyLong())).thenReturn(setting);
    }

    /**
     * 목록 조회가 미읽음 알림을 반환하되 읽음 UPDATE 없이 조회 결과만 구성하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void getAlimListKeepsUnread() {
        // 알림 목록 항목을 담을 객체를 생성
        AlimDto.AlimItemDto alimItem = new AlimDto.AlimItemDto();
        // AlimNumb 업무 값을 alimItem DTO에 설정
        alimItem.setAlimNumb(1L);
        // ReadYsno 업무 값을 alimItem DTO에 설정
        alimItem.setReadYsno("N");

        // MyAlimList 데이터를 DB에서 조회
        when(alimMapper.getMyAlimList(any(AlimDto.AlimListReqDto.class)))
                .thenReturn(List.of(alimItem));
        // UnreadAlimCnt 데이터를 DB에서 조회
        when(alimMapper.getUnreadAlimCnt(31L)).thenReturn(1);

        // getMyAlimList 업무 로직을 alimService에 위임
        ResultData result = alimService.getMyAlimList(31L, 1);
        // 공통 응답에 포함된 업무 데이터를 조회
        AlimDto.AlimListResDto data = (AlimDto.AlimListResDto) result.getData();

        // getCode 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(200, result.getCode());
        // 필요한 값으로 불변 객체를 생성
        assertEquals(List.of(alimItem), data.getList());
        // getUnreadCnt 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(1, data.getUnreadCnt());
        // 다음 알림 페이지 존재 여부를 확인
        assertFalse(data.isHasNext());
    }

    /**
     * 개별 알림 클릭 시 인증 사용자 번호를 요청 DTO에 설정하고 남은 미읽음 수를 반환하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void uptAlimReadReturnsCnt() {
        // 알림 읽음 처리 조건을 담을 객체를 생성
        AlimDto.AlimReadReqDto req = new AlimDto.AlimReadReqDto();
        // AlimNumb 업무 값을 req DTO에 설정
        req.setAlimNumb(3L);

        // AlimRead 데이터를 DB에서 수정
        when(alimMapper.uptAlimRead(req)).thenReturn(1);
        // UnreadAlimCnt 데이터를 DB에서 조회
        when(alimMapper.getUnreadAlimCnt(31L)).thenReturn(2);

        // uptAlimRead 업무 로직을 alimService에 위임
        ResultData result = alimService.uptAlimRead(31L, req);
        // 공통 응답에 포함된 업무 데이터를 조회
        AlimDto.AlimUnreadCntDto data = (AlimDto.AlimUnreadCntDto) result.getData();

        // getCode 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(200, result.getCode());
        // getUserNumb 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(31L, req.getUserNumb());
        // getUnreadCnt 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(2, data.getUnreadCnt());
        // 의존 객체가 예상한 인자로 호출되었는지 검증
        verify(alimMapper).uptAlimRead(req);
    }

    /**
     * 모두 지우기 요청이 읽음 상태가 아닌 삭제 상태 일괄 갱신 매퍼를 호출하는지 검증
     * 화면에 아직 조회되지 않은 알림도 같은 사용자 번호로 함께 삭제 처리되어야 하는 조건
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void delAllAlimReturnsZero() {
        // delAllAlim 업무 로직을 alimService에 위임
        ResultData result = alimService.delAllAlim(31L);
        // 공통 응답에 포함된 업무 데이터를 조회
        AlimDto.AlimUnreadCntDto data = (AlimDto.AlimUnreadCntDto) result.getData();

        // getCode 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(200, result.getCode());
        // getUnreadCnt 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(0, data.getUnreadCnt());
        // 의존 객체가 예상한 인자로 호출되었는지 검증
        verify(alimMapper).delAllAlim(31L);
    }

    /**
     * 알림 INSERT에서 반환된 사용자별 알림 번호가 FCM payload 발송 단계까지 전달되는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void sendAlimUsesInsertedNumb() {
        // 알림 발송에 사용할 템플릿 정보를 담을 객체를 생성
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        // AlimTitl 업무 값을 template DTO에 설정
        template.setAlimTitl("좋아요 알림");
        // TempCont 업무 값을 template DTO에 설정
        template.setTempCont("#{sender}님이 좋아요를 눌렀습니다.");
        // 알림 수신자가 정상 이용 회원인 조건을 설정
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        // AlimTemp 데이터를 DB에서 조회
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        // 한 시간 안에 동일한 알림이 중복 등록되지 않았는지 검증
        when(alimMapper.dupSameAlimInHour(any(AlimDto.AlimItemDto.class))).thenReturn(0);
        doAnswer(invocation -> {
            // getArgument 조회로 후속 처리에 필요한 데이터를 가져옴
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            // AlimNumb 업무 값을 alim DTO에 설정
            alim.setAlimNumb(7L);
            // 테스트 콜백에서 준비한 처리 결과를 반환
            return 1;
        // 테스트 대상 의존 호출의 동작을 정의
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));

        // sendAlim 업무 로직을 alimService에 위임
        ResultData result = alimService.sendAlim(
                31L
              , "LIKE"
              , "LIKE_REPORT"
              , Constant.LIKE_TARGET_REPORT
              , 10L
              , null
              , Map.of("sender", "테스트")
        );

        // getCode 조회로 후속 처리에 필요한 데이터를 가져옴
        assertEquals(200, result.getCode());
        // 의존 객체가 예상한 인자로 호출되었는지 검증
        verify(pushService).sendPush(
                31L
              , "좋아요 알림"
              , "테스트님이 좋아요를 눌렀습니다."
              , "/notification-target/7"
              , 7L
        );
    }

    /**
     * 모임 알림도 저장된 알림번호를 공통 이동 경로로 전달하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void sendAlimLinksTarget() {
        // 모임 멤버 관리 화면으로 이동할 알림 템플릿을 구성
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        template.setAlimTitl("새로운 가입 신청");
        template.setTempCont("#{clubName}에 새로운 가입 신청이 있어요.");
        // 활성 모임장과 사용 가능한 알림 템플릿 및 신규 알림 저장 결과를 구성
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        doAnswer(invocation -> {
            // 저장된 알림 번호를 푸시 payload에 전달하도록 구성
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            alim.setAlimNumb(9L);
            return 1;
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));

        // 신규 가입 신청 알림을 모임장에게 발송
        ResultData result = alimService.sendAlim(
                31L
              , Constant.ALIM_SITU_FOLLOW_CLUB
              , Constant.ALIM_TEMP_CODE_CLUB_JOIN_REQUESTED
              , Constant.ALIM_TARGET_READING_CLUB
              , 10L
              , null
              , Map.of("clubName", "책벌레 모임")
        );

        // 문구와 알림번호 기반 공통 이동 경로가 포함된 푸시 발송을 검증
        assertEquals(200, result.getCode());
        verify(pushService).sendPush(
                31L
              , "새로운 가입 신청"
              , "책벌레 모임에 새로운 가입 신청이 있어요."
              , "/notification-target/9"
              , 9L
        );
        // 같은 모임에서 연속 신청이 들어와도 가입 신청 알림은 중복 차단 조회를 하지 않는지 검증
        verify(alimMapper, never()).dupSameAlimInHour(any(AlimDto.AlimItemDto.class));
    }

    /**
     * 상세 번호가 없는 타이머 알림도 알림번호 기반 공통 이동 경로를 사용하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void sendTimerAlimUsesTarget() {
        // 타이머 종료 알림 템플릿 정보를 생성
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        // 타이머 종료 알림 제목을 설정
        template.setAlimTitl("독서 타이머 알림");
        // 타이머 종료 알림 내용을 설정
        template.setTempCont("독서 타이머가 종료되었습니다.");
        // 알림 수신자가 정상 이용 회원인 조건을 설정
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        // 타이머 종료 템플릿 조회 결과를 설정
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        // 알림 저장 뒤 푸시 payload에 사용할 알림 번호를 설정
        doAnswer(invocation -> {
            // 저장할 타이머 종료 알림을 조회
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            // 푸시 payload에 사용할 알림 번호를 설정
            alim.setAlimNumb(8L);
            // 알림 한 건 저장 결과를 반환
            return 1;
        // 테스트 대상 의존 호출의 동작을 정의
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));

        // 별도 대상 번호가 없는 타이머 종료 알림을 발송
        ResultData result = alimService.sendAlim(
                31L, Constant.ALIM_SITU_TIMER, Constant.ALIM_TEMP_CODE_BOOK_TIMER_OVER
              , Constant.ALIM_TARGET_TIMER, null, null, Map.of());

        // 타이머 종료 알림 발송이 성공했는지 확인
        assertEquals(200, result.getCode());
        // 푸시 알림이 저장된 알림번호 기반 공통 이동 경로를 사용하는지 확인
        verify(pushService).sendPush(
                31L
              , "독서 타이머 알림"
              , "독서 타이머가 종료되었습니다."
              , "/notification-target/8"
              , 8L
        );
    }

    /**
     * 사진 댓글 좋아요 알림도 알림번호 기반 공통 이동 경로를 사용하는지 검증
     *
     * @author SeungHyeon.Kang
     */
    @Test
    void sendImageReplyLikeTarget() {
        // 사진 댓글 좋아요 알림 템플릿 정보를 생성
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        // 알림 제목을 설정
        template.setAlimTitl("댓글 알림");
        // 알림 내용을 설정
        template.setTempCont("사진 댓글에 새로운 반응이 있습니다.");
        // 알림 수신자가 정상 이용 회원인 조건을 설정
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        // 대상별 댓글 좋아요 템플릿 조회 결과를 설정
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        // 동일 알림 중복 검사에서 신규 알림으로 판정하는 조건을 설정
        when(alimMapper.dupSameAlimInHour(any(AlimDto.AlimItemDto.class))).thenReturn(0);
        // 알림 저장 뒤 푸시 payload에 사용할 알림 번호를 설정
        doAnswer(invocation -> {
            // 저장할 댓글 좋아요 알림을 조회
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            // 푸시 payload에 사용할 알림 번호를 설정
            alim.setAlimNumb(9L);
            // 알림 한 건 저장 결과를 반환
            return 1;
        // 테스트 대상 의존 호출의 동작을 정의
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));

        // 프로필 사진을 대상으로 하는 댓글 좋아요 알림을 발송
        ResultData result = alimService.sendAlim(
                31L, "LIKE", Constant.ALIM_TEMP_CODE_REPLY_LIKE
              , Constant.LIKE_TARGET_PROFILE_IMAGE, 157L, null, Map.of());

        // 대상별 댓글 좋아요 알림 발송이 성공했는지 확인
        assertEquals(200, result.getCode());
        // 푸시 링크가 저장된 알림번호 기반 공통 이동 경로인지 확인
        verify(pushService).sendPush(
                31L,
                "댓글 알림",
                "사진 댓글에 새로운 반응이 있습니다.",
                "/notification-target/9",
                9L
        );
    }

    /** 대댓글 알림도 알림번호 기반 공통 이동 경로를 사용하는지 검증 */
    @Test
    void sendReplyUsesTargetRoute() {
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        template.setAlimTitl("댓글 알림");
        template.setTempCont("답글이 등록됐습니다.");
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);
        doAnswer(invocation -> {
            AlimDto.AlimItemDto alim = invocation.getArgument(0);
            alim.setAlimNumb(10L);
            return 1;
        }).when(alimMapper).setAlim(any(AlimDto.AlimItemDto.class));

        ResultData result = alimService.sendAlim(
                31L, "REPLY", Constant.ALIM_TEMP_CODE_REPLY_TO_COMMENT
              , Constant.LIKE_TARGET_REPORT, 157L, 8L, Map.of());

        assertEquals(200, result.getCode());
        verify(pushService).sendPush(
                31L,
                "댓글 알림",
                "답글이 등록됐습니다.",
                "/notification-target/10",
                10L
        );
    }

    /** 본인 독후감 댓글 알림은 현재 공개 여부와 관계없이 본인 상세 화면으로 이동하는지 검증 */
    @Test
    void getOwnerReportTarget() {
        AlimDto.AlimTargetDto target = createReportTarget(31L, Constant.COMM_NO, Constant.COMM_NO);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals("/report/detail/157?showReplies=Y&replNumb=8", data.getLinkUrlx());
    }

    /** 현재 팔로우 중인 사용자의 공개 독후감 알림은 피드 항목으로 이동하는지 검증 */
    @Test
    void getFollowerReportTarget() {
        AlimDto.AlimTargetDto target = createReportTarget(32L, Constant.COMM_YES, Constant.COMM_YES);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals("/feed?tagtType=REPORT&tagtNumb=157&replNumb=8", data.getLinkUrlx());
    }

    /** 현재 비팔로워인 사용자의 공개 독후감 알림은 공개 독후감 대상 화면으로 이동하는지 검증 */
    @Test
    void getPublicReportTarget() {
        AlimDto.AlimTargetDto target = createReportTarget(32L, Constant.COMM_YES, Constant.COMM_NO);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals("/report/public-reports/target/157?replNumb=8", data.getLinkUrlx());
    }

    /** 사진 알림 생성 후 팔로우를 끊어도 현재 사진이면 소유자의 공개 프로필로 이동하는지 검증 */
    @Test
    void getUnfollowedImageTarget() {
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTagtType(Constant.LIKE_TARGET_PROFILE_IMAGE);
        target.setTagtNumb(157L);
        target.setTargetUserNumb(32L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        target.setFollowYsno(Constant.COMM_NO);
        target.setReplNumb(8L);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals(
                "/social/profile/32?tagtType=PROFILE_IMAGE&tagtNumb=157&replNumb=8",
                data.getLinkUrlx()
        );
    }

    /** 본인 현재 배경사진 알림은 마이페이지의 해당 사진으로 이동하는지 검증 */
    @Test
    void getOwnerImageTarget() {
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTagtType(Constant.LIKE_TARGET_BACKGROUND_IMAGE);
        target.setTagtNumb(159L);
        target.setTargetUserNumb(31L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals(
                "/mypage/profile?tagtType=BACKGROUND_IMAGE&tagtNumb=159",
                data.getLinkUrlx()
        );
    }

    /** 팔로우 알림은 현재 활성 상태인 대상 사용자의 프로필로 이동하는지 검증 */
    @Test
    void getActiveUserTarget() {
        // 활성 사용자 프로필을 가리키는 알림 대상 정보를 생성
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTagtType(Constant.ALIM_TARGET_USER);
        target.setTagtNumb(32L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        // 팔로우 알림의 현재 이동 대상을 조회
        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        // 활성 사용자 프로필 경로가 반환되는지 확인
        assertEquals(200, result.getCode());
        assertEquals("/social/profile/32", data.getLinkUrlx());
    }

    /** 타이머 종료 알림은 별도 대상 번호 없이 타이머 화면으로 이동하는지 검증 */
    @Test
    void getTimerTarget() {
        // 타이머 종료 알림 대상 정보를 생성
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTempCode(Constant.ALIM_TEMP_CODE_BOOK_TIMER_OVER);
        target.setTagtType(Constant.ALIM_TARGET_TIMER);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        // 타이머 종료 알림의 현재 이동 대상을 조회
        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        // 타이머 화면 경로가 반환되는지 확인
        assertEquals(200, result.getCode());
        assertEquals("/timer", data.getLinkUrlx());
    }

    /** 모임 가입 승인 알림은 현재 모임 관계를 확인할 수 있는 내 모임 화면으로 이동하는지 검증 */
    @Test
    void getClubMembershipTarget() {
        // 모임 가입 승인 알림 대상 정보를 생성
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTempCode(Constant.ALIM_TEMP_CODE_CLUB_JOIN_APPROVED);
        target.setTagtType(Constant.ALIM_TARGET_READING_CLUB);
        target.setTagtNumb(10L);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        // 모임 가입 승인 알림의 현재 이동 대상을 조회
        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        // 내 모임 화면 경로가 반환되는지 확인
        assertEquals(200, result.getCode());
        assertEquals("/reading-clubs/mine", data.getLinkUrlx());
    }

    /** 모임 가입 신청 알림은 현재 활성 모임장에게만 멤버 관리 화면을 제공하는지 검증 */
    @Test
    void getClubManageForOwner() {
        // 현재 모임장이 수신자인 가입 신청 알림 대상 정보를 생성
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTempCode(Constant.ALIM_TEMP_CODE_CLUB_JOIN_REQUESTED);
        target.setTagtType(Constant.ALIM_TARGET_READING_CLUB);
        target.setTagtNumb(10L);
        target.setTargetUserNumb(31L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        // 모임 가입 신청 알림의 현재 이동 대상을 조회
        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        // 현재 모임장에게 멤버 관리 화면 경로가 반환되는지 확인
        assertEquals(200, result.getCode());
        assertEquals("/reading-clubs/manage/members/10", data.getLinkUrlx());
    }

    /** 모임장이 변경된 뒤에는 과거 가입 신청 알림으로 멤버 관리 화면을 열 수 없는지 검증 */
    @Test
    void rejectFormerClubOwner() {
        // 알림 수신자와 현재 모임장이 다른 가입 신청 알림 대상 정보를 생성
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTempCode(Constant.ALIM_TEMP_CODE_CLUB_JOIN_REQUESTED);
        target.setTagtType(Constant.ALIM_TARGET_READING_CLUB);
        target.setTagtNumb(10L);
        target.setTargetUserNumb(32L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        // 과거 모임장이 가입 신청 알림의 이동 대상을 조회
        ResultData result = alimService.getAlimTarget(31L, 7L);

        // 현재 권한이 없는 멤버 관리 화면 접근이 거부되는지 확인
        assertEquals(2020, result.getCode());
    }

    /** 인증 사용자가 소유하지 않은 알림번호는 대상 정보 없이 접근 거부되는지 검증 */
    @Test
    void getForeignAlimTarget() {
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(null);

        ResultData result = alimService.getAlimTarget(31L, 7L);

        assertEquals(2020, result.getCode());
    }

    /** 현재 활성 모임원인 채팅 알림 수신자는 해당 모임 채팅으로 이동하는지 검증 */
    @Test
    void getChatTargetForMember() {
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTempCode(Constant.ALIM_TEMP_CODE_CLUB_CHAT_MESSAGE);
        target.setTagtType(Constant.ALIM_TARGET_READING_CLUB);
        target.setTagtNumb(10L);
        target.setTargetUserNumb(31L);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        when(alimMapper.getAlimTargetDtl(any(AlimDto.AlimTargetDto.class))).thenReturn(target);

        ResultData result = alimService.getAlimTarget(31L, 7L);
        AlimDto.AlimTargetDto data = (AlimDto.AlimTargetDto) result.getData();

        assertEquals(200, result.getCode());
        assertEquals("/reading-clubs/chat/10", data.getLinkUrlx());
    }

    /** 채팅 알림을 끈 사용자는 알림 이력과 푸시를 받지 않는지 검증 */
    @Test
    void sendChatAlimBySetting() {
        UserSettingDto setting = new UserSettingDto();
        setting.setChatAlimYsno(Constant.COMM_NO);
        when(alimMapper.getActiveAlimUserCnt(31L)).thenReturn(1);
        when(alimMapper.getUserAlimSetting(31L)).thenReturn(setting);

        ResultData result = alimService.sendAlim(
                31L, Constant.ALIM_SITU_REPLY, Constant.ALIM_TEMP_CODE_CLUB_CHAT_MESSAGE
              , Constant.ALIM_TARGET_READING_CLUB, 10L, null, Map.of()
        );

        assertEquals(200, result.getCode());
        verify(alimMapper, never()).setAlim(any(AlimDto.AlimItemDto.class));
        verify(pushService, never()).sendPush(anyLong(), any(), any(), any(), any());
    }

    /** 차단 관계인 개인 소셜 알림은 이력과 푸시 준비를 모두 생략하는지 검증 */
    @Test
    void sendUserAlimSkipsBlocked() {
        // 발신자와 수신자 사이에 한 방향 차단 관계가 존재하도록 설정
        when(userBlockService.isBlocked(3L, 4L)).thenReturn(true);
        // 차단된 사용자가 만든 팔로우 알림 발송을 요청
        ResultData result = alimService.sendUserAlim(
                3L, 4L, Constant.ALIM_SITU_FOLLOW_CLUB, Constant.ALIM_TEMP_CODE_FOLLOW_USER
              , Constant.ALIM_TARGET_USER, 3L, null, Map.of("userName", "sender"));
        // 차단 사실을 노출하지 않는 정상 생략 응답인지 검증
        assertEquals(200, result.getCode());
        // 차단된 수신자의 활성 상태 조회 전부터 알림 저장 흐름이 중단되는지 검증
        verify(alimMapper, never()).getActiveAlimUserCnt(4L);
        // 차단 여부를 확인하는 개인 알림 경로에서도 사용자 원본 잠금 유지
        verify(userBlockService).lockUsers(3L, 4L);
    }

    /** 차단되지 않은 개인 알림에 내부 발신자 번호를 저장하는지 검증 */
    @Test
    void sendUserAlimStoresSender() {
        AlimDto.AlimTempDto template = new AlimDto.AlimTempDto();
        template.setAlimTitl("팔로우 알림");
        template.setTempCont("새 팔로우가 있습니다.");
        UserSettingDto setting = new UserSettingDto();
        setting.setFollowAlimYsno(Constant.COMM_YES);
        when(alimMapper.getActiveAlimUserCnt(4L)).thenReturn(1);
        when(alimMapper.getUserAlimSetting(4L)).thenReturn(setting);
        when(alimMapper.getAlimTemp(any(AlimDto.AlimTempDto.class))).thenReturn(template);

        ResultData result = alimService.sendUserAlim(
                3L, 4L, Constant.ALIM_SITU_FOLLOW_CLUB, Constant.ALIM_TEMP_CODE_FOLLOW_USER
              , Constant.ALIM_TARGET_USER, 3L, null, Map.of("userName", "sender"));

        assertEquals(200, result.getCode());
        verify(alimMapper).setAlim(argThat(alim -> Long.valueOf(3L).equals(alim.getSendNumb())));
    }

    /**
     * 독후감 알림 이동 테스트에서 공통으로 사용할 현재 콘텐츠 상태를 생성
     *
     * @author SeungHyeon.Kang
     * @param targetUserNumb 독후감 작성자 번호
     * @param pubcYsno 현재 독후감 공개 여부
     * @param followYsno 현재 알림 수신자의 작성자 팔로우 여부
     * @return 댓글 위치가 포함된 독후감 알림 대상 상태
     */
    private AlimDto.AlimTargetDto createReportTarget(Long targetUserNumb, String pubcYsno, String followYsno) {
        AlimDto.AlimTargetDto target = new AlimDto.AlimTargetDto();
        target.setTagtType(Constant.LIKE_TARGET_REPORT);
        target.setTagtNumb(157L);
        target.setReplNumb(8L);
        target.setTargetUserNumb(targetUserNumb);
        target.setTargetUserStat(Constant.USER_STAT_ACTIVE);
        target.setPubcYsno(pubcYsno);
        target.setReptStat("DONE");
        target.setFollowYsno(followYsno);
        // 현재 독후감과 관계 상태가 설정된 알림 대상 객체를 반환
        return target;
    }
}
