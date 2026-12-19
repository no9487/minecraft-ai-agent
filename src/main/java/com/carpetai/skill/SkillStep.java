package com.carpetai.skill;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * AST node for a skill step supporting nested {@code sequence}, {@code fallback},
 * {@code call} (nested skill invocation), {@code repeat}, and atomic primitives.
 */
public sealed interface SkillStep permits
        SkillStep.SequenceStep,
        SkillStep.FallbackStep,
        SkillStep.CallStep,
        SkillStep.RepeatStep,
        SkillStep.LoopStep,
        SkillStep.ActionStep {

    RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry);

    interface RuntimeNode {
        SkillStatus tick(SkillContext ctx);

        default void abort(SkillContext ctx) {}
    }

    record SequenceStep(List<SkillStep> steps) implements SkillStep {
        @Override
        public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            return new RuntimeNode() {
                private int index = 0;
                private RuntimeNode activeChild = null;

                @Override
                public SkillStatus tick(SkillContext c) {
                    while (index < steps.size()) {
                        if (activeChild == null) {
                            activeChild = steps.get(index).instantiate(c, registry);
                        }
                        SkillStatus status = activeChild.tick(c);
                        if (status == SkillStatus.RUNNING) {
                            return SkillStatus.RUNNING;
                        }
                        activeChild = null;
                        if (status == SkillStatus.FAILURE) {
                            return SkillStatus.FAILURE;
                        }
                        index++;
                    }
                    return SkillStatus.SUCCESS;
                }

                @Override
                public void abort(SkillContext c) {
                    if (activeChild != null) {
                        activeChild.abort(c);
                        activeChild = null;
                    }
                }
            };
        }
    }

    record FallbackStep(List<SkillStep> branches) implements SkillStep {
        @Override
        public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            return new RuntimeNode() {
                private int index = 0;
                private RuntimeNode activeChild = null;
                private final List<String> branchErrors = new ArrayList<>();

                @Override
                public SkillStatus tick(SkillContext c) {
                    while (index < branches.size()) {
                        if (activeChild == null) {
                            activeChild = branches.get(index).instantiate(c, registry);
                        }
                        SkillStatus status = activeChild.tick(c);
                        if (status == SkillStatus.RUNNING) {
                            return SkillStatus.RUNNING;
                        }
                        activeChild = null;
                        if (status == SkillStatus.SUCCESS) {
                            c.setError("");
                            return SkillStatus.SUCCESS;
                        }
                        if (!c.lastError().isBlank()) {
                            branchErrors.add(c.lastError());
                        }
                        index++;
                    }
                    if (!branchErrors.isEmpty()) {
                        c.setError(String.join(" | ", branchErrors));
                    }
                    return SkillStatus.FAILURE;
                }

                @Override
                public void abort(SkillContext c) {
                    if (activeChild != null) {
                        activeChild.abort(c);
                        activeChild = null;
                    }
                }
            };
        }
    }

    record CallStep(String skillName, Map<String, Object> rawParams) implements SkillStep {
        @Override
        public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            return new RuntimeNode() {
                private boolean initialized = false;
                private boolean pushed = false;
                private RuntimeNode bodyNode = null;

                @Override
                public SkillStatus tick(SkillContext c) {
                    if (!initialized) {
                        initialized = true;
                        SkillDefinition def = registry.get(skillName);
                        if (def == null) {
                            c.setError("Unknown skill: " + skillName);
                            return SkillStatus.FAILURE;
                        }
                        @SuppressWarnings("unchecked")
                        Map<String, Object> resolved = (Map<String, Object>) c.resolveValue(rawParams);
                        Map<String, Object> bound = def.bindParams(resolved);
                        if (!c.pushCall(skillName, bound)) {
                            return SkillStatus.FAILURE;
                        }
                        pushed = true;
                        c.chatStatus("進入子技能 " + c.callStackString());
                        bodyNode = new SequenceStep(def.steps()).instantiate(c, registry);
                    }
                    SkillStatus status = bodyNode.tick(c);
                    if (status != SkillStatus.RUNNING && pushed) {
                        c.popCall();
                        pushed = false;
                    }
                    return status;
                }

                @Override
                public void abort(SkillContext c) {
                    if (bodyNode != null) {
                        bodyNode.abort(c);
                    }
                    if (pushed) {
                        c.popCall();
                        pushed = false;
                    }
                }
            };
        }
    }

    record RepeatStep(Object rawTimes, List<SkillStep> body) implements SkillStep {
        @Override
        public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            Object resolved = ctx.resolveValue(rawTimes);
            int parsed = 1;
            if (resolved instanceof Number n) {
                parsed = n.intValue();
            } else if (resolved != null) {
                try {
                    parsed = Integer.parseInt(String.valueOf(resolved).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            final int maxIterations = parsed < 0 ? Integer.MAX_VALUE : parsed;
            return new RuntimeNode() {
                private int iteration = 0;
                private RuntimeNode activeChild = null;

                @Override
                public SkillStatus tick(SkillContext c) {
                    while (iteration < maxIterations) {
                        if (activeChild == null) {
                            activeChild = new SequenceStep(body).instantiate(c, registry);
                        }
                        SkillStatus status = activeChild.tick(c);
                        if (status == SkillStatus.RUNNING) {
                            return SkillStatus.RUNNING;
                        }
                        activeChild = null;
                        if (status == SkillStatus.FAILURE) {
                            return SkillStatus.FAILURE;
                        }
                        iteration++;
                    }
                    return SkillStatus.SUCCESS;
                }

                @Override
                public void abort(SkillContext c) {
                    if (activeChild != null) {
                        activeChild.abort(c);
                        activeChild = null;
                    }
                }
            };
        }
    }

    /** Repeatedly runs a composite body without blocking a server tick. */
    record LoopStep(List<SkillStep> body,String until,Map<String,Object> conditionArgs) implements SkillStep {
        @Override public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            return new RuntimeNode() {
                private RuntimeNode child=new SequenceStep(body).instantiate(ctx,registry);
                @Override public SkillStatus tick(SkillContext c){
                    if(until!=null&&!until.isBlank()){
                        RuntimeNode condition=new ActionStep(until,conditionArgs==null?Map.of():conditionArgs).instantiate(c,registry);
                        SkillStatus done=condition.tick(c);
                        if(done==SkillStatus.SUCCESS)return SkillStatus.SUCCESS;
                        if(done==SkillStatus.FAILURE)c.setError("");
                    }
                    SkillStatus status=child.tick(c);
                    if(status==SkillStatus.RUNNING)return status;
                    if(status==SkillStatus.FAILURE&&!c.lastError().isBlank())c.setError("");
                    child=new SequenceStep(body).instantiate(c,registry);
                    return SkillStatus.RUNNING;
                }
                @Override public void abort(SkillContext c){child.abort(c);}
            };
        }
    }

    record ActionStep(String actionName, Map<String, Object> rawArgs) implements SkillStep {
        @Override
        public RuntimeNode instantiate(SkillContext ctx, SkillRegistry registry) {
            @SuppressWarnings("unchecked")
            Map<String, Object> resolved = (Map<String, Object>) ctx.resolveValue(rawArgs);
            return SkillPrimitives.createRuntime(actionName, resolved, ctx);
        }
    }
}
