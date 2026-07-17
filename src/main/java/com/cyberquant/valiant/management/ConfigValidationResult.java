package com.cyberquant.valiant.management;

import java.util.List;

/**
 * 配置校验结果。
 *
 * @param valid 是否通过校验
 * @param errors 字段级错误列表
 */
public record ConfigValidationResult(boolean valid, List<ConfigValidationError> errors) {

    public ConfigValidationResult {
        errors = errors == null ? List.of() : List.copyOf(errors);
        if (valid && !errors.isEmpty()) {
            throw new IllegalArgumentException("valid result must not contain errors");
        }
        if (!valid && errors.isEmpty()) {
            throw new IllegalArgumentException("invalid result must contain at least one error");
        }
    }

    /**
     * 创建通过结果。
     *
     * @return 通过结果
     */
    public static ConfigValidationResult success() {
        return new ConfigValidationResult(true, List.of());
    }

    /**
     * 创建失败结果。
     *
     * @param errors 字段级错误
     * @return 失败结果
     */
    public static ConfigValidationResult failure(List<ConfigValidationError> errors) {
        if (errors == null || errors.isEmpty()) {
            throw new IllegalArgumentException("invalid result must contain at least one error");
        }
        return new ConfigValidationResult(false, errors);
    }

    /**
     * 字段级配置错误。
     *
     * @param path JSON 路径
     * @param code 稳定错误码
     * @param message 可展示错误信息
     */
    public record ConfigValidationError(String path, String code, String message) {

        public ConfigValidationError {
            if (path == null || path.isBlank()) {
                throw new IllegalArgumentException("validation error path is blank");
            }
            if (code == null || code.isBlank()) {
                throw new IllegalArgumentException("validation error code is blank");
            }
            if (message == null || message.isBlank()) {
                throw new IllegalArgumentException("validation error message is blank");
            }
        }
    }
}
