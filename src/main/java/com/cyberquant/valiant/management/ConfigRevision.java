package com.cyberquant.valiant.management;

import java.time.Instant;

/**
 * 配置历史版本元数据。
 *
 * @param version opaque 配置版本
 * @param sha256 文件 SHA-256
 * @param updatedAt 版本文件更新时间
 * @param current 是否为当前版本
 */
public record ConfigRevision(String version, String sha256, Instant updatedAt, boolean current) {
}
