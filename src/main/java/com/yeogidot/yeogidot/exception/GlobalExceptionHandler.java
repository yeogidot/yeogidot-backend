package com.yeogidot.yeogidot.exception;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.yeogidot.yeogidot.config.UploadLimitConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * 전역 예외 처리기
 * Spring Security 예외를 포함한 모든 예외를 일관된 형식으로 처리
 *
 * 우선순위: 구체적 예외 → 일반적 예외 순서로 처리
 *
 * [보안] 500 계열 예외의 detail 필드 제거
 * - e.getMessage()를 그대로 노출하면 DB 스키마, 클래스 구조, R2 버킷명 등 내부 정보가 유출될 수 있음
 * - 비즈니스 예외(400/401/403 등)는 의도적으로 메시지를 보여주는 용도이므로 그대로 유지
 * - 500 계열 fallback 핸들러에서만 detail 제거, 상세 내용은 서버 로그에만 기록
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);
    private static final String FILE_COUNT_LIMIT_EXCEPTION = "FileCountLimitExceededException";

    @Value(UploadLimitConfig.MAX_PHOTOS_PROPERTY)
    private int maxPhotosPerRequest = 100;

    @ExceptionHandler(CommentSelectionRequiredException.class)
    public ResponseEntity<Map<String, Object>> handleCommentSelectionRequired(CommentSelectionRequiredException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "status", 409,
                "error", "COMMENT_SELECTION_REQUIRED",
                "message", e.getMessage()
        ));
    }

    @ExceptionHandler(DuplicateNicknameException.class)
    public ResponseEntity<Map<String, Object>> handleDuplicateNickname(DuplicateNicknameException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of(
                "status", 409,
                "error", "NICKNAME_ALREADY_EXISTS",
                "message", e.getMessage()
        ));
    }

    /**
     * ===== 인증/인가 예외 (Spring Security) =====
     */

    /**
     * 인증 실패 (401 Unauthorized)
     * - JWT 토큰 없음
     * - JWT 토큰 만료
     * - JWT 토큰 형식 오류
     */
    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<Map<String, Object>> handleAuthenticationException(AuthenticationException e) {
        log.error("인증 실패: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 401);
        response.put("error", "UNAUTHORIZED");
        response.put("message", "인증이 필요합니다. JWT 토큰을 확인해주세요.");
        // detail 제거 - 내부 인증 오류 메시지 노출 방지

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(response);
    }

    /**
     * 권한 없음 (403 Forbidden)
     * - 로그인은 했지만 해당 리소스에 접근할 권한이 없음
     */
    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<Map<String, Object>> handleAccessDeniedException(AccessDeniedException e) {
        log.error("권한 없음: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 403);
        response.put("error", "FORBIDDEN");
        response.put("message", "해당 리소스에 접근할 권한이 없습니다.");
        // detail 제거 - 내부 권한 오류 메시지 노출 방지

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
    }

    /**
     * 인증된 유저가 DB에 없음 (401 Unauthorized)
     * - JWT는 유효하지만 DB에 유저가 없는 경우 (탈퇴 등)
     */
    @ExceptionHandler(UnauthenticatedException.class)
    public ResponseEntity<Map<String, Object>> handleUnauthenticatedException(UnauthenticatedException e) {
        log.error("인증 유저 없음: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 401);
        response.put("error", "UNAUTHORIZED");
        response.put("message", "인증이 필요합니다. 다시 로그인해주세요.");

        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(response);
    }

    /**
     * 보안 예외 (403 Forbidden)
     * - 본인의 리소스가 아님
     * - 삭제/수정 권한 없음
     */
    @ExceptionHandler(SecurityException.class)
    public ResponseEntity<Map<String, Object>> handleSecurityException(SecurityException e) {
        log.error("보안 예외: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 403);
        response.put("error", "SECURITY_VIOLATION");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
    }

    @ExceptionHandler(ForbiddenException.class)
    public ResponseEntity<Map<String, Object>> handleForbiddenException(ForbiddenException e) {
        log.error("권한 없음: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 403);
        response.put("error", "FORBIDDEN");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(response);
    }

    /**
     * ===== 요청 파라미터/바디 관련 예외 (400 Bad Request) =====
     */

    /**
     * 필수 파일 누락 (400 Bad Request)
     * - multipart/form-data 요청에서 필수 파일(files)이 없음
     */
    @ExceptionHandler(MissingServletRequestPartException.class)
    public ResponseEntity<Map<String, Object>> handleMissingServletRequestPartException(MissingServletRequestPartException e) {
        log.error("필수 파일 누락: {}", e.getMessage());

        String partName = e.getRequestPartName();
        String message = "필수 파일이 누락되었습니다.";

        if ("files".equals(partName)) {
            message = "업로드할 사진 파일(files)이 필요합니다.";
        } else if ("metadata".equals(partName)) {
            message = "사진 메타데이터(metadata)가 필요합니다.";
        }

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "MISSING_REQUIRED_PART");
        response.put("message", message);
        response.put("detail", String.format("필수 파라미터 '%s'가 누락되었습니다.", partName));

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * 필수 파라미터 누락 (400 Bad Request)
     * - @RequestParam으로 지정된 필수 파라미터가 없음
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<Map<String, Object>> handleMissingServletRequestParameterException(MissingServletRequestParameterException e) {
        log.error("필수 파라미터 누락: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "MISSING_PARAMETER");
        response.put("message", String.format("필수 파라미터 '%s'가 누락되었습니다.", e.getParameterName()));
        // detail 제거 - 내부 파라미터 정보 노출 방지

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * 요청 바디 형식 오류 (400 Bad Request)
     * - JSON 파싱 실패
     * - 잘못된 데이터 형식
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleHttpMessageNotReadableException(HttpMessageNotReadableException e) {
        log.error("요청 바디 형식 오류: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "INVALID_REQUEST_BODY");
        response.put("message", "요청 데이터 형식이 올바르지 않습니다.");
        response.put("detail", "JSON 형식을 확인해주세요.");

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * 파라미터 타입 불일치 (400 Bad Request)
     * - 숫자를 기대했는데 문자열이 들어옴
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentTypeMismatchException(MethodArgumentTypeMismatchException e) {
        log.error("파라미터 타입 불일치: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "INVALID_PARAMETER_TYPE");
        response.put("message", String.format("파라미터 '%s'의 값이 올바르지 않습니다.", e.getName()));
        response.put("detail", "올바른 값을 입력해주세요.");

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * Validation 실패 (400 Bad Request)
     * - @Valid 검증 실패
     */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, Object>> handleMethodArgumentNotValidException(MethodArgumentNotValidException e) {
        log.error("검증 실패: {}", e.getMessage());

        String firstError = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(error -> error.getField() + ": " + error.getDefaultMessage())
                .orElse("입력값이 올바르지 않습니다.");

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "VALIDATION_FAILED");
        response.put("message", firstError);
        response.put("detail", "입력값을 확인해주세요.");

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * 로그인 시도 횟수 초과 (429 Too Many Requests)
     * - 5회 실패 시 5분간 잠금
     */
    @ExceptionHandler(TooManyRequestsException.class)
    public ResponseEntity<Map<String, Object>> handleTooManyRequestsException(TooManyRequestsException e) {
        log.warn("로그인 시도 초과: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 429);
        response.put("error", "TOO_MANY_REQUESTS");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(response);
    }

    /**
     * 잘못된 인자 (400 Bad Request)
     * - 필수 파라미터 누락
     * - 잘못된 데이터 형식
     * - PhotoService에서 던지는 비즈니스 로직 예외
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalArgumentException(IllegalArgumentException e) {
        log.error("잘못된 요청: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "BAD_REQUEST");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequestException(BadRequestException e) {
        log.error("잘못된 요청: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 400);
        response.put("error", "BAD_REQUEST");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(response);
    }

    /**
     * ===== 리소스 관련 예외 (404 Not Found) =====
     */

    /**
     * 서버 내부 상태 오류 (500 Internal Server Error)
     * - 외부 API 대기 시간 초과, 설정 누락, 작업 중 인터럽트 등
     * - 예전에는 404로 응답해 서버 오류가 "찾을 수 없음"으로 보였다. 없는 리소스는 ResourceNotFoundException(404)을 쓴다.
     */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<Map<String, Object>> handleIllegalStateException(IllegalStateException e) {
        return handleRuntimeException(e);
    }

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<Map<String, Object>> handleResourceNotFoundException(ResourceNotFoundException e) {
        log.error("리소스를 찾을 수 없음: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 404);
        response.put("error", "NOT_FOUND");
        response.put("message", e.getMessage());

        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(response);
    }

    /**
     * ===== 파일 업로드 관련 예외 =====
     */

    /**
     * 파일 크기 초과 (413 Payload Too Large)
     */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSizeExceededException(MaxUploadSizeExceededException e) {
        log.error("파일 크기 초과: {}", e.getMessage());

        Map<String, Object> response = new HashMap<>();
        response.put("status", 413);
        response.put("error", "FILE_TOO_LARGE");
        response.put("message", "업로드 파일 크기가 제한을 초과했습니다.");
        response.put("detail", "최대 파일 크기는 50MB입니다.");

        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(response);
    }

    /**
     * 요청당 파일 수 초과 (413 Payload Too Large)
     * - Tomcat이 multipart 파트 수 한도를 넘는 요청을 읽기 전에 거부한다.
     * - 그 외 multipart 해석 실패는 기존처럼 500으로 응답한다.
     */
    @ExceptionHandler(MultipartException.class)
    public ResponseEntity<Map<String, Object>> handleMultipartException(MultipartException e) {
        if (!isFileCountLimitExceeded(e)) {
            return handleRuntimeException(e);
        }
        log.warn("업로드 파일 수 초과: 최대 {}장", maxPhotosPerRequest);

        Map<String, Object> response = new HashMap<>();
        response.put("status", 413);
        response.put("error", "TOO_MANY_FILES");
        response.put("message", "한 번에 올릴 수 있는 사진 수를 초과했습니다.");
        response.put("detail", "한 번에 최대 " + maxPhotosPerRequest + "장까지 올릴 수 있습니다.");
        response.put("maxFiles", maxPhotosPerRequest);

        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(response);
    }

    private static boolean isFileCountLimitExceeded(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause.getClass().getSimpleName().equals(FILE_COUNT_LIMIT_EXCEPTION)) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /**
     * IO 예외 (500 Internal Server Error)
     * - 파일 업로드/다운로드 실패
     * - GCS 연결 실패
     */
    @ExceptionHandler(IOException.class)
    public ResponseEntity<Map<String, Object>> handleIOException(IOException e) {
        log.error("IO 오류: {}", e.getMessage(), e);

        Map<String, Object> response = new HashMap<>();
        response.put("status", 500);
        response.put("error", "IO_ERROR");
        response.put("message", "파일 처리 중 오류가 발생했습니다.");
        // detail 제거 - IO 오류 내부 정보(파일 경로, R2 버킷 등) 노출 방지

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    /**
     * ===== 일반 예외 (500 Internal Server Error) =====
     * 주의: 가장 마지막에 처리되어야 함
     */

    /**
     * 런타임 예외 (500 Internal Server Error)
     * - 예상치 못한 런타임 오류
     */
    @ExceptionHandler(RuntimeException.class)
    public ResponseEntity<Map<String, Object>> handleRuntimeException(RuntimeException e) {
        if (e instanceof ErrorResponse errorResponse) {
            return handleErrorResponse(e, errorResponse);
        }
        log.error("런타임 예외: {}", e.getMessage(), e);

        Map<String, Object> response = new HashMap<>();
        response.put("status", 500);
        response.put("error", "RUNTIME_ERROR");
        response.put("message", "서버 처리 중 오류가 발생했습니다.");
        // detail 제거 - 런타임 예외 내부 정보(클래스 구조, DB 스키마 등) 노출 방지

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    /**
     * 그 외 모든 예외 (500 Internal Server Error)
     * - 최후의 안전망
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleException(Exception e) {
        if (e instanceof ErrorResponse errorResponse) {
            return handleErrorResponse(e, errorResponse);
        }
        log.error("예상치 못한 예외: {}", e.getMessage(), e);

        Map<String, Object> response = new HashMap<>();
        response.put("status", 500);
        response.put("error", "INTERNAL_SERVER_ERROR");
        response.put("message", "예상치 못한 오류가 발생했습니다.");
        // detail 제거 - 내부 예외 메시지(DB 스키마, 클래스 정보 등) 노출 방지

        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(response);
    }

    /**
     * 스프링이 상태 코드를 정해 둔 예외 (없는 주소 404, 지원하지 않는 메서드 405, 요청 형식 415 등)
     * - 위의 마지막 처리기들이 이 예외까지 500으로 바꾸지 않도록, 스프링이 정한 상태 코드와 헤더(405의 Allow 등)를 그대로 쓴다.
     * - 요청 오류는 장애가 아니므로 스택트레이스 없이 WARN으로 남긴다.
     */
    private ResponseEntity<Map<String, Object>> handleErrorResponse(Exception e, ErrorResponse errorResponse) {
        HttpStatusCode status = errorResponse.getStatusCode();
        if (status.is5xxServerError()) {
            log.error("서버 오류: {}", e.getMessage(), e);
        } else {
            log.warn("요청 오류 {}: {}", status.value(), e.getMessage());
        }

        HttpStatus known = HttpStatus.resolve(status.value());
        Map<String, Object> response = new HashMap<>();
        response.put("status", status.value());
        response.put("error", known != null ? known.name() : "ERROR");
        response.put("message", messageFor(status));

        return ResponseEntity.status(status).headers(errorResponse.getHeaders()).body(response);
    }

    private static String messageFor(HttpStatusCode status) {
        return switch (status.value()) {
            case 404 -> "요청한 주소를 찾을 수 없습니다.";
            case 405 -> "지원하지 않는 요청 방식입니다.";
            case 406 -> "요청한 응답 형식을 지원하지 않습니다.";
            case 415 -> "지원하지 않는 요청 형식입니다.";
            default -> status.is5xxServerError() ? "서버 처리 중 오류가 발생했습니다." : "요청을 처리할 수 없습니다.";
        };
    }
}
