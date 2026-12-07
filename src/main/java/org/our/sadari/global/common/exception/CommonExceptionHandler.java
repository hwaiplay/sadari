package org.our.sadari.global.common.exception;

import java.sql.SQLException;
import lombok.extern.slf4j.Slf4j;
import org.our.sadari.global.common.logging.LogSafe;
import org.our.sadari.global.common.logging.AegisCollector;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTimeoutException;
import java.sql.SQLTransientConnectionException;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.apache.ibatis.exceptions.PersistenceException;
import org.mybatis.spring.MyBatisSystemException;
import org.our.sadari.global.common.constant.Constant;
import org.our.sadari.global.common.result.ResultData;
import org.our.sadari.global.common.result.ResultEnum;
import org.our.sadari.global.common.util.StringUtil;
import org.springframework.context.MessageSource;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MultipartException;

/**
 * fileName       : CommonExceptionHandler
 * author         : SeungHyeon.Kang
 * date           : 2026-03-22
 * description    : 공통 예외를 표현하고 공통 응답으로 변환
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-03-22        SeungHyeon.Kang    최초 생성
 * 2026-08-27        HanWon.Jang         JDBC 장애 판정 범위 제한
 * 2026-09-19        SeungHyeon.Kang         운영 로그 및 안전한 오류 진단
 * 2026-12-07        SeungHyeon.Kang         처리된 서버 장애 근거 보존
 */
@Slf4j
@RestControllerAdvice
@RequiredArgsConstructor
public class CommonExceptionHandler {

    // MySQL 컬럼 데이터 길이 초과 오류 코드
    private static final int MYSQL_DATA_TOO_LONG_ERROR_CODE = 1406;

    // 다국어 메시지 조회 객체
    private final MessageSource messageSource;

    /**
     * 비즈니스 로직 수행 중 직접 발생시킨 커스텀 예외(CustomException)를 포착하여 지정된 결과 코드와 메시지를 반환
     *
     * @author SeungHyeon.Kang
     * @param e 발생한 CustomException
     * @param locale 사용자 언어 환경
     * @return 예외 상태 코드 및 메시지가 포함된 ResponseEntity
     */
    @ExceptionHandler(CustomException.class)
    public ResponseEntity<ResultData> handleCustomException(CustomException e, Locale locale) {
        // getResultEnum 조회로 후속 처리에 필요한 데이터를 가져옴
        ResultEnum result = e.getResultEnum();
        // 비즈니스 로직 수행 중 직접 발생시킨 커스텀 예외(CustomException)를 포착하여 지정된 결과 코드와 메시지를 반환
        return ResponseEntity
                .status(e.getStatus())
                .body(ResultData.fail(result));
    }

    /**
     * @Valid 또는 @Validated 어노테이션 기반의 DTO 요청 파라미터 유효성 검증 실패 예외를 포착하여 공통 잘못된 요청 응답을 반환
     *
     * @author SeungHyeon.Kang
     * @param e 유효성 검증 예외
     * @param locale 사용자 언어 환경
     * @return 400 BAD_REQUEST 응답
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ResultData> handleInvalidArgument(MethodArgumentNotValidException e, Locale locale) {
        // "요청값이 올바르지 않아요."
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST));
    }

    /**
     * multipart 요청 크기 초과 또는 본문 파싱 실패를 허용하지 않은 이미지 요청으로 변환
     *
     * @author SeungHyeon.Kang
     * @param e multipart 파싱 과정에서 발생한 예외
     * @param locale 사용자 언어 환경
     * @return 이미지 업로드 검증 실패 응답
     */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<ResultData> handleMultipartException(MultipartException e, Locale locale) {
        // "JPG 또는 PNG 형식의 10MB 이하 이미지 파일만 업로드할 수 있어요."
        return ResponseEntity
                .status(HttpStatus.BAD_REQUEST)
                .body(ResultData.fail(ResultEnum.COMMON_IMAGE_INVALID));
    }

    /**
     * Spring의 DataAccessException 및 하위 데이터베이스 접근 예외를 포착하여 세부 원인별로 분기 처리
     *
     * @author SeungHyeon.Kang
     * @param e 데이터 접근 예외
     * @param locale 사용자 언어 환경
     * @return 예외 세부 원인에 맞는 ResponseEntity
     */
    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ResultData> handleDataAccessException(DataAccessException e, Locale locale) {
        // 예외 체인에서 데이터베이스 예외를 찾음
        SQLException sqlException = findSqlException(e);

        /*
         * DataAccessException은 SQL 문법 오류, 제약조건 오류, 커넥션 획득 실패를 모두 감쌈
         * 모든 DB 장애를 400으로 내려주면 프론트가 "요청값 오류"로 오해하므로, 커넥션 계열 원인은 먼저 분리
         */
        if (isDbConnectionFailure(e)) {
            // 503으로 변환한 실제 원인을 요청 완료 수집에만 임시 연결
            AegisCollector.setHandledFailure(e);
            // 연결 장애는 사용자 입력 거절과 구분되는 서버 오류
            log.error("event=database_failure failure={}", LogSafe.getFailure(e));
            // Spring의 DataAccessException 및 하위 데이터베이스 접근 예외를 포착하여 세부 원인(커넥션 오류, 오라클 바이트 초과 등)별로 분기 처리 결과를 반환
            return createFailResponse(ResultEnum.COMMON_DB_CONNECTION_FAILED, HttpStatus.SERVICE_UNAVAILABLE);
        }

        // MySQL 데이터 길이 초과 오류이면 입력값 길이 초과 전용 메시지를 응답
        if (!StringUtil.isEmpty(sqlException)
                && (sqlException.getErrorCode() == MYSQL_DATA_TOO_LONG_ERROR_CODE
                || "22001".equals(sqlException.getSQLState()))) {
            // 입력 길이 초과는 서버 장애가 아닌 요청 거절로 기록
            log.warn("event=database_rejected reason=data_too_long failure={}", LogSafe.getFailure(e));
            // "독후감 내용은 {0}byte 이하로 입력해주세요."
            return ResponseEntity
                    .status(HttpStatus.BAD_REQUEST)
                    .body(ResultData.fail(ResultEnum.COMMON_REPORT_CONTENT_TOO_LONG, Constant.REPORT_CONTENT_MAX_BYTES));
        }

        // 기타 DB 실행 실패의 원문 SQL과 파라미터 제외
        log.error("event=database_failure failure={}", LogSafe.getFailure(e));
        // Spring의 DataAccessException 및 하위 데이터베이스 접근 예외를 포착하여 세부 원인(커넥션 오류, 오라클 바이트 초과 등)별로 분기 처리 결과를 반환
        return createFailResponse(ResultEnum.COMMON_INVALID_REQUEST, HttpStatus.BAD_REQUEST);
    }

    /**
     * MyBatis 실행 중 발생한 시스템 예외를 공통 응답으로 변환
     * 내부 원인이 DB 커넥션 실패라면 사용자에게 DB 연결 실패 메시지를 명확하게 반환
     *
     * @author SeungHyeon.Kang
     * @param e MyBatis 실행 중 발생한 예외
     * @param locale 사용자 locale
     * @return 예외 처리 결과
     */
    @ExceptionHandler(MyBatisSystemException.class)
    public ResponseEntity<ResultData> handleMyBatisException(MyBatisSystemException e, Locale locale) {
        // SQL과 입력값을 제외한 데이터 계층 실패 원인 기록
        log.error("event=database_failure failure={}", LogSafe.getFailure(e));
        // 예외 체인에서 DB 연결 실패 여부를 판별
        ResultEnum resultEnum = isDbConnectionFailure(e)
                ? ResultEnum.COMMON_DB_CONNECTION_FAILED
                : ResultEnum.COMMON_INVALID_REQUEST;
        // 두 값이 동일한지 안전하게 비교
        HttpStatus status = ResultEnum.COMMON_DB_CONNECTION_FAILED.equals(resultEnum)
                ? HttpStatus.SERVICE_UNAVAILABLE
                : HttpStatus.BAD_REQUEST;
        // 서버 장애로 변환한 경우에만 원문 없이 실제 원인 인계
        if (status == HttpStatus.SERVICE_UNAVAILABLE) {
            // 필터에서 안전 JSON을 만들 때까지의 요청 범위 참조
            AegisCollector.setHandledFailure(e);
        }

        // MyBatis 실행 중 발생한 시스템 예외를 공통 응답으로 변환 결과를 반환
        return createFailResponse(resultEnum, status);
    }

    /**
     * MyBatis 또는 트랜잭션 시작 단계에서 DB 커넥션을 얻지 못한 예외를 공통 DB 연결 실패 응답으로 변환
     * Mapper 호출 전 트랜잭션 생성 시점에 실패하면 DataAccessException까지 내려오지 않을 수 있어 별도로 포착
     *
     * @author SeungHyeon.Kang
     * @param e DB 접근 준비 단계에서 발생한 예외
     * @param locale 사용자 locale
     * @return DB 연결 실패 응답
     */
    @ExceptionHandler({

            CannotCreateTransactionException.class,
            TransactionSystemException.class,
            PersistenceException.class,
            SQLException.class
    })
    public ResponseEntity<ResultData> handleDbConnectException(Exception e, Locale locale) {
        // SQL과 입력값을 제외한 데이터 계층 실패 원인 기록
        log.error("event=database_failure failure={}", LogSafe.getFailure(e));
        /*
         * 위 예외들은 DB 연결 실패 외의 SQL 실행 오류도 감쌀 수 있음
         * 실제 원인 체인을 확인해 연결 장애이면 503, 그 외 DB 오류이면 기존 공통 요청 오류로 응답
         */
        if (isDbConnectionFailure(e)) {
            // 503으로 변환한 실제 원인을 요청 완료 수집에만 임시 연결
            AegisCollector.setHandledFailure(e);
            // MyBatis 또는 트랜잭션 시작 단계에서 DB 커넥션을 얻지 못한 예외를 공통 DB 연결 사용자에게 DB 연결 오류 메시지를 제공
            return createFailResponse(ResultEnum.COMMON_DB_CONNECTION_FAILED, HttpStatus.SERVICE_UNAVAILABLE);
        }

        // MyBatis 또는 트랜잭션 시작 단계에서 DB 커넥션을 얻지 못한 예외를 공통 DB 연결 사용자에게 DB 연결 오류 메시지를 제공
        return createFailResponse(ResultEnum.COMMON_INVALID_REQUEST, HttpStatus.BAD_REQUEST);
    }

    /**
     * 다른 계층에서 RuntimeException으로 한 번 더 감싸져 올라온 DB 연결 실패를 마지막으로 포착
     * 연결 실패가 아닌 일반 런타임 예외는 기존처럼 서버 오류로 남겨 원인을 숨기지 않도록 다시 던짐
     *
     * @author SeungHyeon.Kang
     * @param e 처리 중 발생한 런타임 예외
     * @param locale 사용자 locale
     * @return DB 연결 실패 응답
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<ResultData> handleRuntimeException(RuntimeException e, Locale locale) {
        // 요청값이 업무에서 허용한 범위와 상태를 만족하는지 구분
        if (isDbConnectionFailure(e)) {
            // 503으로 변환한 실제 원인을 요청 완료 수집에만 임시 연결
            AegisCollector.setHandledFailure(e);
            // 공통 응답으로 변환되어 필터까지 전파되지 않는 DB 장애 진단
            log.error("event=database_failure failure={}", LogSafe.getFailure(e));
            // 다른 계층에서 RuntimeException으로 한 번 더 감싸져 올라온 DB 연결 실패를 마지막으로 포착 결과를 반환
            return createFailResponse(ResultEnum.COMMON_DB_CONNECTION_FAILED, HttpStatus.SERVICE_UNAVAILABLE);
        }

        throw e;
    }

    /**
     * 예외 원인 체인(Throwable cause chain)을 순회하여 내부에 래핑된 최하위 SQLException 객체를 탐색하여 반환
     *
     * @author SeungHyeon.Kang
     * @param throwable 탐색을 시작할 최상위 예외 객체
     * @return 추출된 SQLException (존재하지 않을 경우 null)
     */
    private SQLException findSqlException(Throwable throwable) {

        Throwable current = throwable;

        // current 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        while (!StringUtil.isEmpty(current)) {
            // 원인 체인을 순회하는 도중 SQLException 인스턴스를 발견하면 즉시 해당 예외 객체를 반환
            if (current instanceof SQLException sqlException) {
                // 예외 원인 체인에서 확인한 최하위 SQLException을 반환
                return sqlException;
            }

            // 상위 예외에 포함된 원인 예외를 조회
            current = current.getCause();
        }

        // 조회하거나 생성할 값이 없음을 반환
        return null;
    }

    /**
     * 예외 원인 체인에서 DB 연결 실패에 해당하는 예외 또는 JDBC 연결 실패 상태를 찾음
     * 각 API에서 직접 try/catch하지 않아도 커넥션풀, 트랜잭션, MyBatis, JDBC 드라이버가 감싼 연결 장애를 같은 ResultData 실패 응답으로 반환하기 위해 사용
     *
     * @author SeungHyeon.Kang
     * @param throwable 확인할 최상위 예외
     * @return DB 연결 실패 여부
     */
    private boolean isDbConnectionFailure(Throwable throwable) {
        // 예외 체인에서 데이터베이스 예외를 찾음
        SQLException sqlException = findSqlException(throwable);

        // Spring과 JDBC가 명시한 데이터베이스 연결 예외만 전역 DB 장애로 처리
        if (hasCause(throwable, CannotGetJdbcConnectionException.class) || hasCause(throwable, CannotCreateTransactionException.class)
                || hasCause(throwable, SQLRecoverableException.class) || hasCause(throwable, SQLTransientConnectionException.class)
                || hasCause(throwable, SQLNonTransientConnectionException.class) || hasCause(throwable, SQLTimeoutException.class)) {
            // 예외 원인 체인에서 확인한 DB 연결 실패 판정값을 반환
            return true;
        }

        // sqlException 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        if (StringUtil.isEmpty(sqlException)) {
            // SQL 예외가 없으므로 연결 실패가 아닌 것으로 반환
            return false;
        }

        // SQLState 08 계열을 MySQL을 포함한 JDBC 연결 예외로 판정
        return "08".equals(getSqlStateClass(sqlException));
    }

    /**
     * SQLState 앞 두 자리는 오류 분류를 나타내며, 08 계열은 연결 예외(Connection Exception)를 의미
     * SQLState가 비어 있으면 null을 반환
     *
     * @author SeungHyeon.Kang
     * @param sqlException 확인할 SQL 예외
     * @return SQLState 분류 코드
     */
    private String getSqlStateClass(SQLException sqlException) {
        // getSQLState 조회로 후속 처리에 필요한 데이터를 가져옴
        String sqlState = sqlException.getSQLState();

        // sqlState 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        if (StringUtil.isEmpty(sqlState) || sqlState.length() < 2) {
            // 조회하거나 생성할 값이 없음을 반환
            return null;
        }

        // SQLState 앞 두 자리는 오류 분류를 나타내며, 08 계열은 연결 예외(Connection Exception)를 의미 결과를 반환
        return sqlState.substring(0, 2);
    }

    /**
     * ResultData.fail 응답을 HTTP 상태와 함께 감싸 반환
     * 전역 예외 처리 응답도 컨트롤러 정상 응답과 같은 code/message/data 구조를 유지하기 위해 사용
     *
     * @author SeungHyeon.Kang
     * @param resultEnum 반환할 업무 실패 코드
     * @param status 반환할 HTTP 상태
     * @return ResultData 실패 응답
     */
    private ResponseEntity<ResultData> createFailResponse(ResultEnum resultEnum, HttpStatus status) {
        // 공통 결과 코드에 대응하는 사용자 메시지와 HTTP 상태
        return ResponseEntity
                .status(status)
                .body(ResultData.fail(resultEnum));
    }

    /**
     * 예외 원인 체인 안에 특정 예외 타입이 포함되어 있는지 확인
     * MyBatisSystemException처럼 감싸진 예외도 실제 원인을 기준으로 분기하기 위해 사용
     *
     * @author SeungHyeon.Kang
     * @param throwable 확인할 최상위 예외
     * @param causeType 찾을 원인 예외 타입
     * @return 원인 체인에 해당 타입이 있으면 true
     */
    private boolean hasCause(Throwable throwable, Class<? extends Throwable> causeType) {

        Throwable current = throwable;

        // 원인 체인을 끝까지 순회해 MyBatis나 Spring이 감싼 실제 DB 연결 예외를 찾음
        while (!StringUtil.isEmpty(current)) {
            // 요청값이 업무에서 허용한 범위와 상태를 만족하는지 구분
            if (causeType.isInstance(current)) {
                // 예외 원인 체인 안에 특정 예외 타입이 포함되어 있는지 확인 판정값을 반환
                return true;
            }

            // 상위 예외에 포함된 원인 예외를 조회
            current = current.getCause();
        }

        // 예외 원인 체인 안에 특정 예외 타입이 포함되어 있는지 확인 판정값을 반환
        return false;
    }
}
