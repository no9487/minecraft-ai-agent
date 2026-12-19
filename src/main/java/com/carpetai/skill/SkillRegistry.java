package com.carpetai.skill;

import org.yaml.snakeyaml.Yaml;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** Loads user-authored YAML skills from the world save's carpetai/skills directory. */
public final class SkillRegistry {
    private final Map<String, SkillDefinition> skills = new LinkedHashMap<>();
    public SkillDefinition get(String name) { return skills.get(name); }
    public Collection<SkillDefinition> all() { return List.copyOf(skills.values()); }
    public void load(Path dir) throws IOException {
        Files.createDirectories(dir); skills.clear(); Yaml yaml = new Yaml();
        try (var paths = Files.list(dir)) {
            for (Path p : paths.filter(f -> f.toString().endsWith(".yaml") || f.toString().endsWith(".yml")).toList()) {
                Object data; try (var in = Files.newInputStream(p)) { data = yaml.load(in); }
                if (!(data instanceof Map<?,?> m)) continue;
                String name = str(m.containsKey("name") ? m.get("name") : stripExt(p.getFileName().toString()));
                Map<String, SkillDefinition.ParamSpec> params = new LinkedHashMap<>();
                if (m.get("params") instanceof Map<?,?> pm) for (var e : pm.entrySet()) {
                    Map<?,?> spec = e.getValue() instanceof Map<?,?> x ? x : Map.of("default", e.getValue());
                    params.put(str(e.getKey()), new SkillDefinition.ParamSpec(str(spec.containsKey("type") ? spec.get("type") : "string"), spec.get("default"), Boolean.TRUE.equals(spec.get("required"))));
                }
                skills.put(name, new SkillDefinition(name, str(m.get("description")), params, parseSteps(m.get("steps")), parseSteps(m.get("onFail")), Files.readString(p)));
            }
        }
    }
    private static List<SkillStep> parseSteps(Object o) {
        if (!(o instanceof List<?> list)) return List.of(); List<SkillStep> out = new ArrayList<>();
        for (Object item : list) if (item instanceof Map<?,?> m) {
            if (m.containsKey("sequence")) out.add(new SkillStep.SequenceStep(parseSteps(m.get("sequence"))));
            else if (m.containsKey("fallback")) out.add(new SkillStep.FallbackStep(parseSteps(m.get("fallback"))));
            else if (m.containsKey("repeat")) { Object v=m.get("repeat"); if(v instanceof Map<?,?> r) { Object times=r.containsKey("times")?r.get("times"):1; out.add(new SkillStep.RepeatStep(((Number)times).intValue(), parseSteps(r.get("steps")))); } }
            else if (m.containsKey("loop")) { Object body=m.get("loop"); if(body instanceof Map<?,?> loop)out.add(new SkillStep.LoopStep(parseSteps(loop.get("steps")),loop.get("until")==null?null:str(loop.get("until")),map(loop.get("args")))); else out.add(new SkillStep.LoopStep(parseSteps(body),null,Map.of())); }
            else if (m.containsKey("call")) out.add(new SkillStep.CallStep(str(m.get("call")), map(m.get("params"))));
            else if (m.containsKey("action")) out.add(new SkillStep.ActionStep(str(m.get("action")), map(m.get("args"))));
        }
        return out;
    }
    private static Map<String,Object> map(Object o) { Map<String,Object> x=new LinkedHashMap<>(); if(o instanceof Map<?,?> m) m.forEach((k,v)->x.put(str(k),v)); return x; }
    private static String str(Object o) { return Objects.toString(o, ""); }
    private static String stripExt(String s) { return s.replaceFirst("\\.(yaml|yml)$", ""); }
}
