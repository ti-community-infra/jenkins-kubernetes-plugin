package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class RetryMetadataSessionTest {
    @RegisterExtension
    final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void resumesInsideRetryWithOriginalAttempt() throws Throwable {
        sessions.then(r -> {
            var cloud = RetryMetadataTest.cloud(r);
            var job = r.createProject(WorkflowJob.class, "resume");
            job.setDefinition(new CpsFlowDefinition("""
                podTemplate {
                    semaphore 'labels'
                    int n = 0
                    retry(3) {
                        node(POD_LABEL) {
                            if (++n == 1) { error 'simulate failure' }
                            semaphore 'checkpoint'
                            if (n == 2) { error 'retry after restart' }
                        }
                    }
                }
                """, true));
            var run = job.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("labels/1", run);
            r.jenkins.setLabelString(
                    PodTemplateMap.get().getTemplates(cloud).get(0).getLabel());
            r.jenkins.save();
            SemaphoreStep.success("labels/1", null);
            SemaphoreStep.waitForStart("checkpoint/1", run);
            RetryMetadataTest.sample(cloud, 1);
        });
        sessions.then(r -> {
            var cloud = (KubernetesCloud) r.jenkins.getCloud("local");
            var run = r.jenkins.getItemByFullName("resume", WorkflowJob.class).getLastBuild();
            r.waitForMessage("Ready to run", run);
            RetryMetadataTest.sample(cloud, 1);
            SemaphoreStep.success("checkpoint/1", null);
            SemaphoreStep.waitForStart("checkpoint/2", run);
            RetryMetadataTest.sample(cloud, 2);
            SemaphoreStep.success("checkpoint/2", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(run));
            assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
        });
    }
}
