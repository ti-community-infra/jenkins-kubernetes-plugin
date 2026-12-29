package org.csanchez.jenkins.plugins.kubernetes;

import hudson.model.Label;
import java.io.IOException;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.variant.OptionalExtension;
import org.jenkinsci.plugins.workflow.actions.BodyInvocationAction;
import org.jenkinsci.plugins.workflow.flow.StepListener;
import org.jenkinsci.plugins.workflow.graph.BlockEndNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graph.StepNode;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.support.steps.ExecutorStep;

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
            var template = context.get(PodTemplate.class);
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
