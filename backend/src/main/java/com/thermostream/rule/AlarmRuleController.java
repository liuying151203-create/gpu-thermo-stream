package com.thermostream.rule;

import com.thermostream.common.ApiException;
import com.thermostream.pipeline.TelemetryStreamProcessor;
import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/alarm-rules")
public class AlarmRuleController {
    private final AlarmRuleService ruleService;
    private final TelemetryStreamProcessor processor;

    public AlarmRuleController(AlarmRuleService ruleService, TelemetryStreamProcessor processor) {
        this.ruleService = ruleService;
        this.processor = processor;
    }

    @GetMapping
    public List<Map<String, Object>> list() {
        return ruleService.listAllRules();
    }

    @PostMapping
    public Map<String, Object> create(@Valid @RequestBody AlarmRuleService.RuleUpsertRequest req) {
        Map<String, Object> created = ruleService.create(req);
        processor.invalidateRulesAndWindows();
        return created;
    }

    @PatchMapping("/{id}")
    public Map<String, Object> update(@PathVariable UUID id, @Valid @RequestBody AlarmRuleService.RuleUpsertRequest req) {
        Map<String, Object> updated = ruleService.update(id, req);
        processor.invalidateRulesAndWindows();
        return updated;
    }

    @PatchMapping("/{id}/enabled")
    public Map<String, Object> toggle(@PathVariable UUID id, @RequestBody Map<String, Boolean> body) {
        if (body == null || body.get("enabled") == null) {
            throw ApiException.badRequest("MISSING_ENABLED", "请提供 enabled 参数");
        }
        boolean enabled = body.get("enabled");
        Map<String, Object> updated = ruleService.toggleEnabled(id, enabled);
        processor.invalidateRulesAndWindows();
        return updated;
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable UUID id) {
        ruleService.archive(id);
        processor.invalidateRulesAndWindows();
        return Map.of("ok", true);
    }
}
