package com.ozonagent;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class HealthController {
    /**
     * 供工作台检查后端 HTTP 服务是否可达。
     *
     * @return 包含 status 字段的响应，值为 UP
     */
    @GetMapping("/api/health")
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}
