package vn.edu.sales.api.common;

import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import vn.edu.sales.domain.exception.BusinessConflictException;
import vn.edu.sales.domain.exception.ExternalProviderUnavailableException;
import vn.edu.sales.domain.exception.ForbiddenOperationException;
import vn.edu.sales.domain.exception.IdempotencyConflictException;
import vn.edu.sales.domain.exception.InvalidCredentialsException;
import vn.edu.sales.domain.exception.QueueBackpressureException;
import vn.edu.sales.domain.exception.ResourceNotFoundException;
import vn.edu.sales.domain.exception.StorageUnavailableException;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ResourceNotFoundException.class)
    ResponseEntity<ApiError> handleNotFound(ResourceNotFoundException exception, HttpServletRequest request) {
        return error(HttpStatus.NOT_FOUND, "RESOURCE_NOT_FOUND", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(ForbiddenOperationException.class)
    ResponseEntity<ApiError> handleForbidden(ForbiddenOperationException exception, HttpServletRequest request) {
        return error(HttpStatus.FORBIDDEN, "FORBIDDEN", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(StorageUnavailableException.class)
    ResponseEntity<ApiError> handleStorageUnavailable(StorageUnavailableException exception, HttpServletRequest request) {
        log.warn("Object storage unavailable at {}: {}", request.getRequestURI(), exception.getMessage());
        return error(HttpStatus.SERVICE_UNAVAILABLE, "STORAGE_UNAVAILABLE", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(ExternalProviderUnavailableException.class)
    ResponseEntity<ApiError> handleExternalProviderUnavailable(
            ExternalProviderUnavailableException exception,
            HttpServletRequest request
    ) {
        log.warn("External provider {} unavailable ({}) at {}: {}",
                exception.getProviderName(), exception.getReasonCode(), request.getRequestURI(), exception.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header("Retry-After", String.valueOf(exception.getRetryAfterSeconds()))
                .body(ApiError.of(
                        HttpStatus.SERVICE_UNAVAILABLE.value(),
                        exception.getReasonCode() != null ? exception.getReasonCode() : "EXTERNAL_PROVIDER_UNAVAILABLE",
                        exception.getMessage(),
                        request.getRequestURI(),
                        null
                ));
    }

    @ExceptionHandler(QueueBackpressureException.class)
    ResponseEntity<ApiError> handleQueueBackpressure(QueueBackpressureException exception, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header("Retry-After", String.valueOf(exception.getRetryAfterSeconds()))
                .body(ApiError.of(
                        HttpStatus.TOO_MANY_REQUESTS.value(),
                        "JOB_QUEUE_FULL",
                        exception.getMessage(),
                        request.getRequestURI(),
                        null
                ));
    }

    @ExceptionHandler(BusinessConflictException.class)
    ResponseEntity<ApiError> handleConflict(BusinessConflictException exception, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "BUSINESS_CONFLICT", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    ResponseEntity<ApiError> handleIdempotencyConflict(IdempotencyConflictException exception, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiError> handleDataConflict(DataIntegrityViolationException exception, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "DATA_CONFLICT", "Dữ liệu trùng hoặc vi phạm ràng buộc",
                request.getRequestURI(), null);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class,
            TransactionSystemException.class})
    ResponseEntity<ApiError> handleDatabaseFailure(Exception exception, HttpServletRequest request) {
        log.error("Database operation failed at {}", request.getRequestURI(), exception);
        return error(HttpStatus.INTERNAL_SERVER_ERROR, "DATABASE_ERROR",
                "Không thể truy cập cơ sở dữ liệu; vui lòng thử lại sau", request.getRequestURI(), null);
    }

    @ExceptionHandler({ObjectOptimisticLockingFailureException.class, PessimisticLockingFailureException.class,
            DeadlockLoserDataAccessException.class})
    ResponseEntity<ApiError> handleConcurrentChange(Exception exception, HttpServletRequest request) {
        return error(HttpStatus.CONFLICT, "CONCURRENT_CHANGE", "Dữ liệu vừa được thay đổi; vui lòng thử lại",
                request.getRequestURI(), null);
    }

    @ExceptionHandler(InvalidCredentialsException.class)
    ResponseEntity<ApiError> handleUnauthorized(InvalidCredentialsException exception, HttpServletRequest request) {
        return error(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<ApiError> handleBadRequest(IllegalArgumentException exception, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", exception.getMessage(), request.getRequestURI(), null);
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> handleValidation(MethodArgumentNotValidException exception, HttpServletRequest request) {
        Map<String, String> fields = new LinkedHashMap<>();
        exception.getBindingResult().getFieldErrors().forEach(fieldError ->
                fields.putIfAbsent(fieldError.getField(), fieldError.getDefaultMessage()));
        return error(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "Dữ liệu không hợp lệ", request.getRequestURI(), fields);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class})
    ResponseEntity<ApiError> handleMalformedRequest(Exception exception, HttpServletRequest request) {
        return error(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Dữ liệu yêu cầu không hợp lệ",
                request.getRequestURI(), null);
    }

    private ResponseEntity<ApiError> error(
            HttpStatus status,
            String code,
            String message,
            String path,
            Map<String, String> fields
    ) {
        return ResponseEntity.status(status).body(ApiError.of(status.value(), code, message, path, fields));
    }
}