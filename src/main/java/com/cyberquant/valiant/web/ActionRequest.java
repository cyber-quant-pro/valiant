package com.cyberquant.valiant.web;

import com.alibaba.fastjson2.JSONObject;
import lombok.Data;

@Data
public class ActionRequest {

    private String method;

    private JSONObject params;
}
