package com.carpetai.skill;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Parsed representation of a reusable YAML skill.
 */
public record SkillDefinition(
        String name,
        String description,
        Map<String, ParamSpec> params,
        List<SkillStep> steps,
        List<SkillStep> onFail,
        String rawYaml
) {
    public Map<String, Object> bindParams(Map<String, Object> provided) {
        Map<String, Object> bound = new HashMap<>();
        for (Map.Entry<String, ParamSpec> entry : params.entrySet()) {
            if (entry.getValue().defaultValue() != null) {
                bound.put(entry.getKey(), entry.getValue().defaultValue());
            }
        }
        if (provided != null) {
            bound.putAll(provided);
        }
        return bound;
    }

    public record ParamSpec(String type, Object defaultValue, boolean required) {}
}
