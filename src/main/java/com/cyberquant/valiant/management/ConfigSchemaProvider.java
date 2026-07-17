package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSONObject;

/**
 * 策略应用配置 Schema 提供器。
 */
@FunctionalInterface
public interface ConfigSchemaProvider {

    /**
     * 返回用于生成编辑表单的 JSON Schema。
     *
     * @return JSON Schema
     */
    JSONObject schema();

    /**
     * 返回只约束根节点为 object 的默认 Schema。
     *
     * @return 默认 Schema 提供器
     */
    static ConfigSchemaProvider objectSchema() {
        return () -> {
            JSONObject schema = new JSONObject();
            schema.put("type", "object");
            return schema;
        };
    }
}
