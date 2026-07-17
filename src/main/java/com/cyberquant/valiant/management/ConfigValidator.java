package com.cyberquant.valiant.management;

import com.alibaba.fastjson2.JSONObject;

/**
 * 策略应用配置扩展校验器。
 */
@FunctionalInterface
public interface ConfigValidator {

    /**
     * 校验候选配置，不得修改入参。
     *
     * @param candidate 候选配置
     * @return 校验结果
     */
    ConfigValidationResult validate(JSONObject candidate);

    /**
     * 返回接受任意 JSON object 的默认校验器。
     *
     * @return 默认校验器
     */
    static ConfigValidator acceptingAll() {
        return ignored -> ConfigValidationResult.success();
    }
}
