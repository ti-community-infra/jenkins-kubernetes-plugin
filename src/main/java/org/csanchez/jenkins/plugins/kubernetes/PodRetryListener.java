package org.csanchez.jenkins.plugins.kubernetes;

import hudson.model.Label;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.csanchez.jenkins.plugins.kubernetes.pipeline.PodTemplateStepExecution;
import org.jenkinsci.plugins.variant.OptionalExtension;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.actions.BodyInvocationAction;
import org.jenkinsci.plugins.workflow.flow.StepListener;
import org.jenkinsci.plugins.workflow.graph.BlockEndNode;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.StepNode;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.support.steps.ExecutorStep;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** Capture Pipeline retries before the node step enters the queue, outside Jenkins' provisioning locks. */
@OptionalExtension(requirePlugins = "workflow-durable-task-step")
public final class PodRetryListener implements StepListener {
    private static final Logger LOGGER = Logger.getLogger(PodRetryListener.class.getName());

    @Override
    public void notifyOfNewStep(Step step, StepContext context) {
        if (!(step instanceof ExecutorStep node) || node.getLabel() == null) {
            return;
        }
        try {
            var template = PodTemplateStepExecution.templateForNode(context);
            if (template == null) {
                return;
            }
            var label = Label.get(node.getLabel());
            if (label == null || !label.matches(template.getLabelSet())) {
                return;
            }
            // Clear a previous scope even when a partial flow graph cannot be read.
            template.retryAttempt = 0;
            template.retryAttempt = attempt(context.get(FlowNode.class));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            LOGGER.log(Level.FINE, "Could not read the Pipeline retry scope", failure);
        }
    }

    /** An already queued node does not fire StepListener again when the controller resumes. */
    @Restricted(NoExternalUse.class)
    public static void restoreQueuedAttempt(PodTemplate template, StepContext context) {
        if (template.retryAttempt != 0) {
            return;
        }
        try {
            var owner = context.get(FlowNode.class);
            if (owner == null) {
                return;
            }
            // Only inspect current node requests owned by this exact podTemplate invocation.
            for (var head : owner.getExecution().getCurrentHeads()) {
                if (!(head instanceof BlockStartNode) || !isStep(head, "node") || !belongsTo(head, owner)) {
                    continue;
                }
                var argument = ArgumentsAction.getArguments(head).get("label");
                if (argument instanceof String expression) {
                    var label = Label.get(expression);
                    if (label != null && label.matches(template.getLabelSet())) {
                        template.retryAttempt = attempt(head);
                        return;
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            LOGGER.log(Level.FINE, "Could not recover queued retry metadata", failure);
        }
    }

    private static boolean belongsTo(FlowNode node, FlowNode owner) {
        for (var block : node.iterateEnclosingBlocks()) {
            if (isStep(block, "podTemplate")) {
                return block.getId().equals(owner.getId());
            }
        }
        return false;
    }

    private static boolean isStep(FlowNode node, String name) {
        var descriptor = node instanceof StepNode step ? step.getDescriptor() : null;
        return descriptor != null
                && name.equals(descriptor.getFunctionName())
                && node.getPersistentAction(BodyInvocationAction.class) == null;
    }

    private static int attempt(FlowNode node) {
        if (node == null) {
            return 0;
        }
        int attempt = 0;
        for (var block : node.iterateEnclosingBlocks()) {
            var descriptor = block instanceof StepNode step ? step.getDescriptor() : null;
            if (descriptor == null) {
                continue;
            }
            switch (descriptor.getFunctionName()) {
                case "podTemplate":
                    return attempt;
                case "parallel":
                    // Branches sharing a template also share one scheduling label. Never
                    // promote a sibling's first allocation for a branch-local retry.
                    attempt = 0;
                    break;
                case "retry":
                    if (block.getPersistentAction(BodyInvocationAction.class) != null) {
                        attempt = Math.max(attempt, previousBodies(block));
                    }
                    break;
                default:
                    break;
            }
        }
        return attempt;
    }

    // Each retry body follows the preceding body's end. Jump directly to its start,
    // skipping everything inside the body, including nested steps and their logs.
    private static int previousBodies(FlowNode body) {
        int count = 0;
        var parents = body.getParents();
        while (parents.size() == 1
                && parents.get(0) instanceof BlockEndNode<?> end
                && end.getPersistentAction(BodyInvocationAction.class) != null) {
            count++;
            parents = end.getStartNode().getParents();
        }
        return count;
    }
}
