package com.cyberquant.valiant.management;

import java.util.List;

/**
 * 策略应用及管理协议元数据。
 *
 * @param applicationId 应用稳定标识
 * @param instanceId 本次运行实例标识
 * @param applicationVersion 策略应用版本
 * @param valiantVersion Valiant 版本
 * @param protocolVersion 管理协议版本
 * @param schemaVersion 配置 Schema 版本
 * @param capabilities 能力列表
 */
public record ApplicationDescriptor(String applicationId, String instanceId, String applicationVersion,
                                    String valiantVersion, int protocolVersion, String schemaVersion,
                                    List<String> capabilities) {

    public ApplicationDescriptor {
        requireText(applicationId, "applicationId");
        requireText(instanceId, "instanceId");
        applicationVersion = defaultText(applicationVersion);
        valiantVersion = defaultText(valiantVersion);
        if (protocolVersion < 1) {
            throw new IllegalArgumentException("protocolVersion must be positive");
        }
        schemaVersion = defaultText(schemaVersion);
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is blank");
        }
    }

    private static String defaultText(String value) {
        return value == null || value.isBlank() ? "unknown" : value;
    }
}
