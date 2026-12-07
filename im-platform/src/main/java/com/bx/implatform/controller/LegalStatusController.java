package com.bx.implatform.controller;
import com.bx.implatform.result.Result;
import com.bx.implatform.result.ResultUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import java.util.Map;

@RestController
public class LegalStatusController {
    @Value("${legal.enabled:false}") private boolean enabled;
    @Value("${legal.ai.enabled:false}") private boolean aiEnabled;
    @GetMapping("/legal/status")
    public Result<Map<String, Boolean>> status() {
        return ResultUtils.success(Map.of("enabled", enabled, "aiEnabled", aiEnabled));
    }
}
