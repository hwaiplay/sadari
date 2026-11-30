package org.our.sadari.user.service;

import org.our.sadari.global.common.logging.LogSafe;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.our.sadari.feed.dto.FeedDto;
import org.our.sadari.feed.mapper.FeedMapper;
import org.our.sadari.global.common.constant.Constant;
import org.our.sadari.global.common.result.ResultData;
import org.our.sadari.global.common.result.ResultEnum;
import org.our.sadari.global.common.service.BadWordDetectionService;
import org.our.sadari.global.common.util.StringUtil;
import org.our.sadari.global.common.util.LocaleUtil;
import org.our.sadari.global.file.exception.InvalidImageFileException;
import org.our.sadari.global.file.service.FileService;
import org.our.sadari.global.security.jwt.TokenRedisService;
import org.our.sadari.user.dto.UserDto;
import org.our.sadari.user.dto.UserSettingDto;
import org.our.sadari.user.mapper.UserMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.interceptor.TransactionAspectSupport;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

/**
 * fileName       : UserServiceImpl
 * author         : SeungHyeon.Kang
 * date           : 2026-07-20
 * description    : 사용자 업무 로직을 구현
 * ===========================================================
 * DATE              AUTHOR             NOTE
 * -----------------------------------------------------------
 * 2026-07-20        SeungHyeon.Kang    최초 생성
 * 2026-07-29        SeungHyeon.Kang    닉네임 검증·길이 정책 정리
 * 2026-07-30        SeungHyeon.Kang    최초 로그인 닉네임 확정과 온보딩 완료 처리 추가
 * 2026-08-04        SeungHyeon.Kang    최초 로그인 관심분야 조회와 저장 추가
 * 2026-08-05        SeungHyeon.Kang    회원 관심분야 단일 코드 검증과 현재 선택 조회 반영
 * 2026-08-06        SeungHyeon.Kang    프로필과 배경 이미지 교체 후 기존 파일 삭제 추가
 * 2026-08-07        SeungHyeon.Kang    닉네임 공백 입력 금지
 * 2026-08-19        SeungHyeon.Kang    프로필과 온보딩 닉네임 검증 공통화
 * 2026-08-27        SeungHyeon.Kang    사진 반응 조회 사용자 분리
 * 2026-09-05        Codex               사용자 언어 설정 추가
 * 2026-09-16        HanWon.Jang         이미지 저장 실패 로그 보강
 * 2026-09-19        SeungHyeon.Kang         운영 로그 및 안전한 오류 진단
 * 2026-11-30        SeungHyeon.Kang    프로필 이미지 준비와 쓰기 트랜잭션 분리
 */
@Service
@RequiredArgsConstructor
@Slf4j
@Transactional(readOnly = true)
public class UserServiceImpl implements UserService {

    // 한글과 영문 및 숫자 사이에 단일 언더바 또는 하이픈만 허용하는 닉네임 형식
    private static final Pattern USER_NICK_PATTERN =
            Pattern.compile("^[A-Za-z0-9가-힣]+(?:[_-][A-Za-z0-9가-힣]+)*$");

    // User 데이터 접근 객체
    private final UserMapper userMapper;
    // Feed 데이터 접근 객체
    private final FeedMapper feedMapper;
    // File 업무 처리 서비스
    private final FileService fileService;
    // BadWordDetection 업무 처리 서비스
    private final BadWordDetectionService badWordDetectionService;
    // TokenRedis 업무 처리 서비스
    private final TokenRedisService tokenRedisService;
    // 이미지 준비가 끝난 이후에만 시작할 프로필 쓰기 트랜잭션
    private final PlatformTransactionManager transactionManager;

    /** 로그인 사용자의 알림과 공개 범위 설정을 조회 */
    @Override
    @Transactional
    public ResultData getUserSetting(Long userNumb) {
        if (StringUtil.isEmpty(userNumb)) {
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        UserSettingDto setting = userMapper.getUserSettingDtl(userNumb);
        if (StringUtil.isEmpty(setting)) {
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 아직 선택하지 않은 기존 계정은 최초 요청 기기 언어를 계정 설정으로 확정
        if (StringUtil.isEmpty(setting.getEnglishYsno())) {
            setting.setEnglishYsno(LocaleUtil.getEnglishYsno());
            userMapper.uptUserLanguageSetting(setting);
        }

        return ResultData.success(setting);
    }

    /** 사용자가 선택한 영문 사용 여부를 다른 설정과 독립적으로 저장 */
    @Override
    @Transactional
    public ResultData uptUserLanguageSetting(Long userNumb, UserSettingDto request) {
        if (StringUtil.isEmpty(userNumb) || StringUtil.isEmpty(request)
                || StringUtil.isEmpty(request.getEnglishYsno())) {
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        String englishYsno = request.getEnglishYsno().trim().toUpperCase(Locale.ROOT);
        if (!Constant.COMM_YES.equals(englishYsno) && !Constant.COMM_NO.equals(englishYsno)) {
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        request.setUserNumb(userNumb);
        request.setEnglishYsno(englishYsno);
        userMapper.uptUserLanguageSetting(request);
        return ResultData.success(userMapper.getUserSettingDtl(userNumb));
    }

    /** 선택형 알림 범주와 신규 독후감 알림 기본값을 한 번에 저장 */
    @Override
    @Transactional
    public ResultData uptUserAlimSetting(Long userNumb, UserSettingDto request) {
        if (StringUtil.isEmpty(userNumb) || StringUtil.isEmpty(request)
                || StringUtil.hasEmpty(request.getLikeAlimYsno(), request.getReplyAlimYsno()
                        , request.getFollowAlimYsno(), request.getClubAlimYsno()
                        , request.getReportDueAlimYsno(), request.getReportLikeDefaultYsno()
                        , request.getReportReplyDefaultYsno())) {
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        request.setUserNumb(userNumb);
        userMapper.uptUserAlimSetting(request);
        return ResultData.success(userMapper.getUserSettingDtl(userNumb));
    }

    /** 공개 범위와 신규 독후감 공개 기본값을 한 번에 저장 */
    @Override
    @Transactional
    public ResultData uptUserPrivacySetting(Long userNumb, UserSettingDto request) {
        if (StringUtil.isEmpty(userNumb) || StringUtil.isEmpty(request)
                || StringUtil.hasEmpty(request.getReadingStatisticsYsno(), request.getReadingGoalYsno()
                        , request.getImageFeedYsno(), request.getReportPublicDefaultYsno())) {
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        request.setUserNumb(userNumb);
        userMapper.uptUserPrivacySetting(request);
        return ResultData.success(userMapper.getUserSettingDtl(userNumb));
    }

    /**
     * 로그인 사용자의 최신 프로필 정보를 조회
     * 인증 사용자 번호가 없거나 사용자 레코드가 없으면 다시 로그인해야 하므로 인증 실패로 응답
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @return 프로필 조회 결과
     */
    @Override
    public ResultData getMe(Long userNumb) {
        // userNumb 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        if (StringUtil.isEmpty(userNumb)) {
            // "인증에 실패했어요.\n다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // UserByNumb 데이터를 DB에서 조회
        UserDto user = userMapper.getUserByNumb(userNumb);

        // user 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        if (StringUtil.isEmpty(user)) {
            // "인증에 실패했어요.\n다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        Map<String, Object> profile = new HashMap<>();
        // 후속 처리에 사용할 키와 값을 맵에 저장
        profile.put("userNick", user.getUserNick());
        // 후속 처리에 사용할 키와 값을 맵에 저장
        profile.put("porfPath", user.getPorfPath());
        // 후속 처리에 사용할 키와 값을 맵에 저장
        profile.put("bgimPath", user.getBgimPath());
        // 후속 처리에 사용할 키와 값을 맵에 저장
        profile.put("intrCntn", user.getIntrCntn());
        // 현재 프로필 사진이 있으면 마이페이지에 표시할 좋아요와 댓글 집계를 저장
        profile.put("profileImageReaction", getMyImageReaction(
                userNumb, Constant.LIKE_TARGET_PROFILE_IMAGE, user.getProfNumb()));
        // 현재 배경 사진이 있으면 마이페이지에 표시할 좋아요와 댓글 집계를 저장
        profile.put("backgroundImageReaction", getMyImageReaction(
                userNumb, Constant.LIKE_TARGET_BACKGROUND_IMAGE, user.getBgimNumb()));
        // 첫 로그인 전용 화면의 재노출 여부를 판단할 완료 상태를 저장
        profile.put("onbdYsno", user.getOnbdYsno());
        // 로그인 사용자의 최신 프로필 정보를 조회한 결과를 성공 응답으로 반환
        return ResultData.success(profile);
    }

    /**
     * 현재 사용자 사진이 존재할 때만 좋아요와 댓글 집계를 조회
     * 사용자 행이 현재 파일을 계속 참조하는지도 Mapper에서 다시 검증하여 교체된 사진 반응이 노출되지 않도록 처리
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param tagtType 프로필 또는 배경 사진 대상 유형
     * @param tagtNumb 현재 사진 파일 번호
     * @return 현재 사진 반응 집계 또는 사진이 없을 때 null
     */
    private UserDto.ImageReactionDto getMyImageReaction(Long userNumb, String tagtType, Long tagtNumb) {
        // 현재 사진이 없으면 반응 대상도 없으므로 조회하지 않음
        if (StringUtil.isEmpty(tagtNumb)) {
            // 사진이 없는 상태를 화면에서 구분할 수 있도록 null을 반환
            return null;
        }

        // 현재 사진 소유자와 대상 식별값을 Mapper 요청으로 구성
        UserDto.ImageReactionDto request = new UserDto.ImageReactionDto();
        // 로그인 사용자의 사진 좋아요 여부를 계산할 사용자 번호를 설정
        request.setUserNumb(userNumb);
        // 마이페이지 사진의 현재 소유자 번호를 설정
        request.setOwnerUserNumb(userNumb);
        // TagtType 업무 값을 request DTO에 설정
        request.setTagtType(tagtType);
        // TagtNumb 업무 값을 request DTO에 설정
        request.setTagtNumb(tagtNumb);
        // 현재 사진에 연결된 좋아요와 댓글 집계를 반환
        return userMapper.getImageReactionDtl(request);
    }

    /**
     * 로그인 사용자가 선택한 프로필 또는 배경 이미지를 비공개 임시 저장소에 보관
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param imageFile 임시 저장할 이미지
     * @param imageType 프로필 또는 배경 이미지 구분값
     * @return 서버 미리보기와 임시 식별값
     */
    @Override
    public ResultData setProfileImageDraft(Long userNumb, MultipartFile imageFile, String imageType) {
        // 인증 사용자 번호가 없으면 사용자별 임시 경로를 생성하지 않음
        if (StringUtil.isEmpty(userNumb)) {
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        try {
            // 서버가 검증과 방향 보정 및 축소를 완료한 임시 이미지 정보를 반환
            return ResultData.success(fileService.setProfileImageDraft(imageFile, imageType, userNumb));
        }

        catch (InvalidImageFileException e) {
            // 허용 형식과 크기 및 해상도를 벗어난 파일은 공통 이미지 안내로 응답
            return ResultData.fail(ResultEnum.COMMON_IMAGE_INVALID);
        }

        catch (IOException e) {
            // 임시 저장소 쓰기 실패는 일반 저장 실패로 응답하고 원인을 기록
            log.error("프로필 이미지 임시 저장에 실패했습니다. userNumb={}, imageType={} failure={}"
                    , userNumb, imageType, LogSafe.getFailure(e));
            return ResultData.fail(ResultEnum.COMMON_SAVE_REJECTED);
        }
    }

    /**
     * 로그인 사용자의 만료되지 않은 프로필 이미지 임시 선택본을 조회
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @return 복원 가능한 임시 이미지 목록
     */
    @Override
    public ResultData getProfileImageDraftList(Long userNumb) {
        // 인증 사용자 번호가 없으면 사용자별 임시 저장소를 조회하지 않음
        if (StringUtil.isEmpty(userNumb)) {
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 같은 로그인 사용자의 프로필과 배경 임시 선택본만 반환
        return ResultData.success(fileService.getProfileImageDraftList(userNumb));
    }

    /**
     * 로그인 사용자의 특정 유형 프로필 이미지 임시 선택본을 삭제
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param imageType 프로필 또는 배경 이미지 구분값
     * @return 삭제 처리 결과
     */
    @Override
    public ResultData delProfileImageDraft(Long userNumb, String imageType) {
        // 인증 사용자 번호가 없으면 임시 저장소 삭제를 시작하지 않음
        if (StringUtil.isEmpty(userNumb)) {
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        try {
            // 취소한 이미지 유형의 임시 원본과 미리보기를 즉시 제거
            fileService.delProfileImageDraft(userNumb, imageType);
            return ResultData.success();
        }

        catch (InvalidImageFileException e) {
            // 허용하지 않은 이미지 유형은 잘못된 요청으로 응답
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }
    }

    /**
     * 로그인 사용자의 프로필 정보를 수정
     * 화면에서 별도 닉네임 중복 검사 API를 호출하지 않으므로 저장 요청에서 중복과 욕설을 최종 검증
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param userDto 수정할 사용자 프로필 입력값
     * @param profileImage 새 프로필 이미지 파일
     * @param backgroundImage 새 배경 이미지 파일
     * @return 수정 후 최신 프로필 조회 결과
     */
    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public ResultData uptMe(Long userNumb, UserDto userDto, MultipartFile profileImage
                          , MultipartFile backgroundImage) {
        // userNumb 값이 비어 있을 때 후속 참조를 차단하기 위한 분기
        if (StringUtil.isEmpty(userNumb)) {
            // "인증에 실패했어요.\n다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 직접 호출에서도 필수 수정 DTO가 없는 경우 이미지 준비 차단
        if (StringUtil.isEmpty(userDto)) {
            // "요청값이 올바르지 않아요."
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        // UserNumb 업무 값을 userDto DTO에 설정
        userDto.setUserNumb(userNumb);
        // 닉네임 형식 검증 전에 앞뒤 공백만 제거
        userDto.setUserNick(StringUtil.normalizePlainText(userDto.getUserNick()));
        // IntrCntn 업무 값을 userDto DTO에 설정
        userDto.setIntrCntn(StringUtil.normalizePlainText(userDto.getIntrCntn(), 50));

        // 프로필과 온보딩이 같은 닉네임 형식과 비속어 및 중복 정책을 사용하도록 공통 검증
        Optional<ResultData> validationResult = validateUserNick(userDto, userDto.getIntrCntn());

        // 공통 닉네임 검증에 실패하면 파일과 사용자 정보를 변경하지 않음
        if (validationResult.isPresent()) {
            // 형식과 비속어 및 중복 검증에 대응하는 공통 실패 응답을 반환
            return validationResult.get();
        }

        // 두 번째 이미지 준비 실패 시에도 첫 준비 객체를 정리할 요청 범위 참조
        FileService.PreparedImage preparedProfile = null;
        FileService.PreparedImage preparedBackground = null;
        // 디코딩과 저장소 업로드 중에는 DB 연결과 사용자 잠금 미보유
        try {
            // 프로필 정규화와 저장소 쓰기를 트랜잭션 시작 전에 완료
            preparedProfile = fileService.getPreparedImage(profileImage, Constant.FILE_TYPE_PROFILE, userNumb, userDto.getProfileImageDraftToken());
            // 배경 축소와 저장소 쓰기까지 완료하며 DB 메타정보는 미등록
            preparedBackground = fileService.getPreparedImage(backgroundImage, Constant.FILE_TYPE_BACKGROUND, userNumb, userDto.getBackgroundImageDraftToken());
            // 트랜잭션 콜백에서 사용할 준비 결과 고정
            FileService.PreparedImage profile = preparedProfile;
            FileService.PreparedImage background = preparedBackground;
            // 파일 참조 갱신과 기존 파일 정리는 하나의 짧은 쓰기 트랜잭션에 유지
            TransactionTemplate write = new TransactionTemplate(transactionManager);
            // 준비 중 변경된 사용자와 닉네임을 잠금 이후 재검증
            return write.execute(status -> uptPreparedProfile(userNumb, userDto, profile, background, status));

        }

        // 예외 발생 시 기본값 보정 또는 공통 실패 흐름으로 전환
        catch (InvalidImageFileException e) {
            // "JPG 또는 PNG 형식의 10MB 이하 이미지 파일만 업로드할 수 있어요."
            return ResultData.fail(ResultEnum.COMMON_IMAGE_INVALID);
        }

        // 예외 발생 시 기본값 보정 또는 공통 실패 흐름으로 전환
        catch (IOException e) {
            // 외부 파일 저장소 장애의 서버 진단 로그
            log.error("Profile image storage failed. userNumb={} failure={}", userNumb, LogSafe.getFailure(e));
            // "수정에 실패했어요.\n다시 시도해주세요."
            return ResultData.fail(ResultEnum.COMMON_UPDATE_REJECTED);
        }

        // 성공·거절·예외 경로에서 미등록 준비 객체의 정리 보장
        finally {
            // 준비 실패 또는 계정·닉네임 재검증 거절 시 미등록 객체를 트랜잭션 종료 후 정리
            fileService.delPreparedImage(preparedProfile);
            // 두 번째 이미지도 등록되지 않은 경우에만 개별 정리
            fileService.delPreparedImage(preparedBackground);
        }

    }

    /**
     * 준비된 이미지의 메타정보와 사용자 참조를 같은 쓰기 트랜잭션에 반영
     *
     * @author SeungHyeon.Kang
     * @param userNumb 인증 사용자 번호
     * @param userDto 검증된 프로필 수정값
     * @param profile 준비된 프로필 이미지
     * @param background 준비된 배경 이미지
     * @param status 현재 프로필 쓰기 트랜잭션 상태
     * @return 수정한 프로필 또는 실패 응답
     */
    private ResultData uptPreparedProfile(Long userNumb, UserDto userDto, FileService.PreparedImage profile
                                          , FileService.PreparedImage background, TransactionStatus status) {
        // 동일 사용자의 파일 교체를 직렬화하여 기존 참조와 신규 파일의 경합 방지
        UserDto currentUser = userMapper.getUserFileForUpdate(userNumb);
        // 준비 중 탈퇴하거나 삭제된 사용자의 이미지 저장 차단
        if (StringUtil.isEmpty(currentUser) || !Constant.USER_STAT_ACTIVE.equals(currentUser.getUserStat())) {
            // "인증에 실패했어요.\n다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 이미지 준비 중 다른 사용자가 사용한 닉네임의 뒤늦은 저장 방지
        if (userMapper.getUserNickDuplicateCnt(userDto) > 0) {
            // "이미 사용 중인 닉네임이에요."
            return ResultData.fail(ResultEnum.USER_NICK_DUPLICATED);
        }

        // 메타정보 실패는 현재 트랜잭션 및 등록된 물리 파일 정리로 복구
        try {
            // 저장소 I/O 없이 준비된 프로필 메타정보 등록
            userDto.setProfNumb(fileService.setPreparedImage(profile));
            // 저장소 I/O 없이 준비된 배경 메타정보 등록
            userDto.setBgimNumb(fileService.setPreparedImage(background));
        }

        catch (InvalidImageFileException e) {
            // 재선택 또는 만료된 임시 토큰이면 앞서 저장한 파일도 롤백
            status.setRollbackOnly();
            // "JPG 또는 PNG 형식의 10MB 이하 이미지 파일만 업로드할 수 있어요."
            return ResultData.fail(ResultEnum.COMMON_IMAGE_INVALID);
        }

        catch (IOException e) {
            // 원본 경로나 사용자 입력 없이 저장 실패 진단
            log.error("Profile image storage failed. failure={}", LogSafe.getFailure(e));
            // 파일 메타정보와 신규 물리 파일을 함께 정리
            status.setRollbackOnly();
            // "수정에 실패했어요.\n다시 시도해주세요."
            return ResultData.fail(ResultEnum.COMMON_UPDATE_REJECTED);
        }

        // 사진 피드 공개를 허용한 회원의 직접 업로드만 변경 활동 시각을 기록
        UserSettingDto userSetting = userMapper.getUserSettingDtl(userNumb);
        userDto.setImageFeedYsno(!StringUtil.isEmpty(userSetting)
                && Constant.COMM_YES.equals(userSetting.getImageFeedYsno())
                ? Constant.COMM_YES
                : Constant.COMM_NO);
        // UserProfile 데이터를 DB에서 수정
        int updateCnt = userMapper.uptUserProfile(userDto);

        // 요청값이 업무에서 허용한 범위와 상태를 만족하는지 구분
        if (updateCnt == 0) {
            // 사용자 UPDATE가 반영되지 않았다면 같은 요청에서 먼저 저장한 이미지도 유지하지 않음
            status.setRollbackOnly();
            // "수정에 실패했어요.\n다시 시도해주세요."
            return ResultData.fail(ResultEnum.COMMON_UPDATE_REJECTED);
        }

        // 새 프로필 이미지가 저장되었으면 사용자 참조에서 교체된 이전 파일을 정리
        if (!StringUtil.isEmpty(userDto.getProfNumb()) && !StringUtil.isEmpty(currentUser.getProfNumb())
                && !userDto.getProfNumb().equals(currentUser.getProfNumb())) {
            // 교체로 사라지는 이전 프로필 사진의 좋아요와 댓글을 함께 정리
            deleteImageReactions(Constant.LIKE_TARGET_PROFILE_IMAGE, currentUser.getProfNumb());
            // DB 커밋 이후에만 이전 프로필 물리 파일이 삭제되도록 메타정보 정리와 후처리를 등록
            fileService.delFile(currentUser.getProfNumb());
        }

        // 새 배경 이미지가 저장되었으면 사용자 참조에서 교체된 이전 파일을 정리
        if (!StringUtil.isEmpty(userDto.getBgimNumb()) && !StringUtil.isEmpty(currentUser.getBgimNumb())
                && !userDto.getBgimNumb().equals(currentUser.getBgimNumb())) {
            // 교체로 사라지는 이전 배경 사진의 좋아요와 댓글을 함께 정리
            deleteImageReactions(Constant.LIKE_TARGET_BACKGROUND_IMAGE, currentUser.getBgimNumb());
            // DB 커밋 이후에만 이전 배경 물리 파일이 삭제되도록 메타정보 정리와 후처리를 등록
            fileService.delFile(currentUser.getBgimNumb());
        }

        /*
         * DB commit이 실패했는데 Redis만 먼저 바뀌면 두 저장소의 닉네임이 달라짐
         * 실제 커밋이 완료된 직후에만 같은 로그인 세션의 Redis 닉네임을 갱신
         */
        uptUserNickAfterCommit(userNumb, userDto.getUserNick());
        // 로그인 사용자의 프로필 정보를 수정한 결과를 반환
        return getMe(userNumb);
    }

    /** 교체되는 사진에 연결된 좋아요와 댓글 및 댓글 좋아요를 참조 순서에 맞춰 삭제 */
    private void deleteImageReactions(String targetType, Long targetNumb) {
        FeedDto request = new FeedDto();
        request.setTagtType(targetType);
        request.setTagtNumb(targetNumb);
        feedMapper.delImageReplyLikes(request);
        feedMapper.delImageChildReplies(request);
        feedMapper.delImageParentReplies(request);
        feedMapper.delImageLikes(request);
    }

    /**
     * 최초 로그인 사용자의 닉네임을 검증해 저장하고 온보딩 완료 상태로 변경
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param userDto 사용자가 확정한 닉네임
     * @return 온보딩 완료 후 최신 프로필 조회 결과
     */
    @Override
    @Transactional
    public ResultData uptOnboarding(Long userNumb, UserDto userDto) {
        // 인증 사용자 번호가 없으면 온보딩 상태를 변경하지 않음
        if (StringUtil.isEmpty(userNumb)) {
            // "인증에 실패했어요.\n다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 요청 본문이 없으면 닉네임 검증을 진행할 수 없으므로 요청을 거절
        if (StringUtil.isEmpty(userDto)) {
            // "요청값이 올바르지 않아요."
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        // 수정 대상을 로그인 사용자로 제한
        userDto.setUserNumb(userNumb);
        // 닉네임 형식 검증 전에 앞뒤 공백만 제거
        userDto.setUserNick(StringUtil.normalizePlainText(userDto.getUserNick()));

        // 프로필과 온보딩이 같은 닉네임 형식과 비속어 및 중복 정책을 사용하도록 공통 검증
        Optional<ResultData> validationResult = validateUserNick(userDto, null);

        // 공통 닉네임 검증에 실패하면 온보딩 완료 상태를 변경하지 않음
        if (validationResult.isPresent()) {
            // 형식과 비속어 및 중복 검증에 대응하는 공통 실패 응답을 반환
            return validationResult.get();
        }

        // 닉네임 저장과 온보딩 완료 상태를 동일한 사용자 행에 원자적으로 반영
        int updateCnt = userMapper.uptUserOnboarding(userDto);

        // 이미 완료했거나 사용자가 사라져 수정되지 않은 요청은 성공으로 처리하지 않음
        if (updateCnt == 0) {
            // 온보딩 상태가 바뀌지 않았으므로 현재 쓰기 트랜잭션을 롤백
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            // "수정에 실패했어요.\n다시 시도해주세요."
            return ResultData.fail(ResultEnum.COMMON_UPDATE_REJECTED);
        }

        // DB 커밋 뒤 현재 로그인 세션의 닉네임도 같은 값으로 갱신
        uptUserNickAfterCommit(userNumb, userDto.getUserNick());
        // 온보딩 완료 상태가 포함된 최신 사용자 프로필을 반환
        return getMe(userNumb);
    }

    /**
     * 최초 로그인 화면에 노출할 활성 독서 관심분야를 조회
     *
     * @author SeungHyeon.Kang
     * @return 대분류와 세부코드가 포함된 관심분야 목록
     */
    @Override
    public ResultData getUserInterestCatalog() {
        // 관리자 공통코드에서 활성 상태인 독서 관심분야를 조회
        List<UserDto.UserInterestDto> interestCatalog = userMapper.getUserInterestCatalog();
        // 최초 로그인 화면이 대분류별 선택 항목을 구성할 수 있도록 전체 목록을 반환
        return ResultData.success(interestCatalog);
    }

    /**
     * 로그인 사용자가 현재 선택한 독서 관심분야를 조회
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @return 선택한 관심분야 목록
     */
    @Override
    public ResultData getUserInterestList(Long userNumb) {
        // 인증 사용자 번호가 없으면 관심분야를 조회하지 않음
        if (StringUtil.isEmpty(userNumb)) {
            // "인증에 실패했어요. 다시 로그인 해주세요."
            return ResultData.fail(ResultEnum.AUTH_FAIL);
        }

        // 사용자가 현재 저장한 독서 관심분야를 조회
        List<UserDto.UserInterestDto> interests = userMapper.getUserInterestList(userNumb);
        // 현재 선택된 독서 관심분야 목록을 반환
        return ResultData.success(interests);
    }

    /**
     * 로그인 사용자의 독서 관심분야를 검증한 선택 목록으로 전체 교체
     *
     * @author SeungHyeon.Kang
     * @param userNumb 로그인 사용자 번호
     * @param request 선택한 관심분야 목록
     * @return 관심분야 저장 결과
     */
    @Override
    @Transactional
    public ResultData uptUserInterests(Long userNumb, UserDto.UserInterestReqDto request) {
        // 인증 사용자와 요청 본문이 모두 있어야 본인의 관심분야를 변경할 수 있음
        if (StringUtil.hasEmpty(userNumb, request)) {
            // "요청값이 올바르지 않아요."
            return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
        }

        // 요청 본문에서 사용자가 선택한 관심분야 목록을 가져옴
        List<UserDto.UserInterestDto> requestedInterests = request.getInterestList();
        // 빈 목록은 관심분야를 건너뛴 사용자에게 허용하므로 Null만 빈 목록으로 보정
        if (StringUtil.isEmpty(requestedInterests)) {
            // 검증과 저장에서 같은 빈 목록을 사용하도록 초기화
            requestedInterests = List.of();
        }

        // 현재 활성 CATE_CODE 하위 세부코드만 저장할 수 있도록 허용 코드를 구성
        Set<String> validInterestCodes = new HashSet<>();
        // 활성 관심분야 세부코드를 허용 목록에 추가
        for (UserDto.UserInterestDto interest : userMapper.getUserInterestCatalog()) {
            // CATE_CODE 그룹은 고정값이므로 세부코드만 저장 검증에 사용
            validInterestCodes.add(interest.getIntrCode());
        }

        Set<String> requestedInterestCodes = new HashSet<>();
        // 선택 목록의 유효성과 중복 여부를 저장 전에 모두 확인
        for (UserDto.UserInterestDto interest : requestedInterests) {
            // 비어 있거나 비활성인 관심분야 세부코드는 저장하지 않음
            if (StringUtil.isEmpty(interest) || StringUtil.isEmpty(interest.getIntrCode())) {
                // "요청값이 올바르지 않아요."
                return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
            }

            // CATE_CODE의 활성 하위 코드가 아니거나 같은 코드가 반복되면 전체 요청을 거절
            if (!validInterestCodes.contains(interest.getIntrCode())
                    || !requestedInterestCodes.add(interest.getIntrCode())) {
                // "요청값이 올바르지 않아요."
                return ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST);
            }
        }

        // 전체 교체 정책에 따라 기존 관심분야를 먼저 삭제
        userMapper.delUserInterests(userNumb);
        // 검증된 선택 조합을 사용자 관심분야로 저장
        for (UserDto.UserInterestDto interest : requestedInterests) {
            // 같은 트랜잭션에서 선택 항목 한 건을 저장
            userMapper.setUserInterest(userNumb, interest);
        }

        // 선택 항목이 없더라도 건너뛰기 상태를 정상 저장 결과로 반환
        return ResultData.success();
    }

    /**
     * 프로필 수정과 온보딩에서 사용하는 닉네임 형식과 비속어 및 중복 정책을 검증
     *
     * @author SeungHyeon.Kang
     * @param userDto 로그인 사용자와 정규화한 닉네임을 담은 요청
     * @param additionalText 닉네임과 함께 검사할 한줄소개
     * @return 검증 실패 응답 또는 검증 통과를 나타내는 빈 값
     */
    private Optional<ResultData> validateUserNick(UserDto userDto, String additionalText) {
        // 닉네임이 비어 있거나 허용 문자와 구분자 및 길이 정책을 위반하면 저장하지 않음
        if (StringUtil.isEmpty(userDto.getUserNick()) || !isValidUserNick(userDto.getUserNick())) {
            // "요청값이 올바르지 않아요."
            return Optional.of(ResultData.fail(ResultEnum.COMMON_INVALID_REQUEST));
        }

        // 닉네임에서 저장을 차단할 비속어를 먼저 조회
        Optional<String> badWord = badWordDetectionService.findBadWord(userDto.getUserNick());

        // 프로필 수정은 한줄소개도 닉네임과 같은 비속어 정책으로 검사
        if (badWord.isEmpty() && !StringUtil.isEmpty(additionalText)) {
            // 닉네임을 통과한 요청의 한줄소개에서 저장을 차단할 비속어를 조회
            badWord = badWordDetectionService.findBadWord(additionalText);
        }

        // 닉네임이나 한줄소개에 비속어가 있으면 감지된 단어와 함께 요청을 거절
        if (badWord.isPresent()) {
            // "욕설이나 비속어는 사용할 수 없어요.\n감지된 단어: {0}"
            return Optional.of(ResultData.fail(ResultEnum.COMMON_BAD_WORD_INCLUDED, badWord.get()));
        }

        // 본인을 제외한 다른 사용자가 같은 닉네임을 사용하면 중복 저장을 차단
        if (userMapper.getUserNickDuplicateCnt(userDto) > 0) {
            // "이미 사용 중인 닉네임이에요."
            return Optional.of(ResultData.fail(ResultEnum.USER_NICK_DUPLICATED));
        }

        // 닉네임 저장 정책을 모두 통과한 결과를 반환
        return Optional.empty();
    }

    /**
     * 닉네임이 한글, 영문, 숫자와 문자 사이의 단일 허용 구분자로 구성됐는지 확인
     *
     * @author SeungHyeon.Kang
     * @param userNick 정규화한 닉네임
     * @return 닉네임 형식 충족 여부
     */
    private boolean isValidUserNick(String userNick) {

        // 닉네임이 최대 길이와 문자 사이의 단일 구분자 형식을 모두 충족하는지 반환
        return userNick.length() <= Constant.USER_NICK_MAX_LENGTH && USER_NICK_PATTERN.matcher(userNick).matches();
    }

    /**
     * 프로필 DB 트랜잭션이 커밋된 직후 Redis 로그인 사용자 닉네임을 갱신
     *
     * @author SeungHyeon.Kang
     * @param userNumb 닉네임을 수정한 사용자 번호
     * @param userNick DB에 저장한 최신 닉네임
     */
    private void uptUserNickAfterCommit(Long userNumb, String userNick) {

        Runnable updateUserNick = () -> {
            // 외부 연동이나 데이터 변환 실패를 예외 흐름으로 분리하기 위한 블록
            try {
                // uptUserNick 업무 로직을 tokenRedisService에 위임
                tokenRedisService.uptUserNick(userNumb, userNick);
            }

            // 예외 발생 시 기본값 보정 또는 공통 실패 흐름으로 전환
            catch (RuntimeException e) {
                /*
                 * Redis 갱신 실패 시 예전 닉네임을 그대로 쓰는 것이 가장 위험
                 * 가능한 경우 닉네임 키를 제거해 다음 로그인 또는 재발급 때 최신 DB 값으로 다시 생성되도록 처리
                 */
                try {
                    // delUserNick 업무 로직을 tokenRedisService에 위임
                    tokenRedisService.delUserNick(userNumb);
                }

                // 예외 발생 시 기본값 보정 또는 공통 실패 흐름으로 전환
                catch (RuntimeException deleteException) {
                    // 실패 원인과 처리 대상을 오류 로그로 남김
                    log.error("Redis user nickname cleanup failed. userNumb={} failure={}", userNumb, LogSafe.getFailure(deleteException));
                }

                // 실패 원인과 처리 대상을 오류 로그로 남김
                log.error("Redis user nickname update failed. userNumb={} failure={}", userNumb, LogSafe.getFailure(e));
            }
        };

        // 요청값이 업무에서 허용한 범위와 상태를 만족하는지 구분
        if (TransactionSynchronizationManager.isSynchronizationActive()) {

            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                /**
                 * 현재 트랜잭션이 커밋된 후 예약된 후처리를 실행
                 *
                 * @author SeungHyeon.Kang
                 * @return 반환값이 없음
                 */
                @Override
                public void afterCommit() {
                    // 검증 대상 작업을 실행
                    updateUserNick.run();
                }
            });

            // 현재 트랜잭션이 커밋된 후 예약된 후처리를 실행 결과를 반환
            return;
        }

        // 검증 대상 작업을 실행
        updateUserNick.run();
    }
}
