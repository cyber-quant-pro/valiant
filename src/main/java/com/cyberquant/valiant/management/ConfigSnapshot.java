package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;

import java.nio.file.Path;
import java.time.Instant;

/**
 * 不可变配置快照。
 *
 * @param config 配置内容
 * @param version opaque 配置版本
 * @param sha256 原始文件 SHA-256
 * @param updatedAt 文件更新时间
 * @param path 当前配置路径
 */
public record ConfigSnapshot(JSONObject config, String version, String sha256, Instant updatedAt, Path path) {

    public ConfigSnapshot {
        if (config == null) {
            throw new IllegalArgumentException("config is null");
        }
        config = copy(config);
    }

    @Override
    public JSONObject config() {
        return copy(config);
    }

    @Override
    public String toString() {
        return "ConfigSnapshot[version=%s, sha256=%s, updatedAt=%s, path=%s]".formatted(version, sha256,
            updatedAt, path);
    }

    private static JSONObject copy(JSONObject source) {
        byte[] bytes = JSON.toJSONBytes(source);
        return JSON.parseObject(bytes);
    }
}
