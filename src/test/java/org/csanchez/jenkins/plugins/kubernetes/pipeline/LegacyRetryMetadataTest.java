package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import hudson.model.Label;
import hudson.model.Run;
import java.util.concurrent.TimeUnit;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesSlave;
import org.csanchez.jenkins.plugins.kubernetes.PodRetryListener;
import org.csanchez.jenkins.plugins.kubernetes.PodTemplate;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class LegacyRetryMetadataTest {
    @RegisterExtension
    final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @Test
    void restoresOnlyTheOwningTemplateFromLegacyBodyContexts() throws Throwable {
        sessions.then(r -> {
            RetryMetadataTest.cloud(r);
            r.jenkins.clouds.add(new KubernetesCloud("other"));
            r.jenkins.setLabelString("worker");
            r.jenkins.save();
            var job = r.createProject(WorkflowJob.class, "legacy");
            // Reproduce the two contexts saved by 4437 and 4560 without a direct PodTemplate.
            job.setDefinition(new CpsFlowDefinition("""
                import org.csanchez.jenkins.plugins.kubernetes.pipeline.PodTemplateStep
                import org.csanchez.jenkins.plugins.kubernetes.pipeline.PodTemplateContext
                def step = new PodTemplateStep()
                step.cloud = 'local'
                withContext(step) {
                    withContext(new PodTemplateContext('ci', 'legacy-template')) {
                        int n = 0
                        retry(3) {
                            node('worker') {
                                if (++n == 1) { semaphore 'upgrade'; error 'lost' }
                                semaphore 'replacement'
                                if (n == 2) { error 'retry again' }
                            }
                        }
                        node('worker') { semaphore 'freshAllocation' }
                    }
                }
                """, false));
            var run = job.scheduleBuild2(0).waitForStart();
            SemaphoreStep.waitForStart("upgrade/1", run);
        });
        sessions.then(r -> {
            var cloud = (KubernetesCloud) r.jenkins.getCloud("local");
            var other = (KubernetesCloud) r.jenkins.getCloud("other");
            var run = r.jenkins.getItemByFullName("legacy", WorkflowJob.class).getLastBuild();
            r.waitForMessage("Ready to run", run);
            var sibling = register(cloud, run, "different", "ci");
            var wrongNamespace = register(cloud, run, "legacy-template", "other");
            var wrongCloud = register(other, run, "legacy-template", "ci");
            var wrongBuild = register(cloud, null, "legacy-template", "ci");
            var owner = register(cloud, run, "legacy-template", "ci");
            SemaphoreStep.success("upgrade/1", null);
            SemaphoreStep.waitForStart("replacement/1", run);
            check(cloud, owner, 1);
            check(cloud, sibling, 0);
            check(cloud, wrongNamespace, 0);
            check(cloud, wrongBuild, 0);
            check(other, wrongCloud, 0);
            SemaphoreStep.success("replacement/1", null);
            SemaphoreStep.waitForStart("replacement/2", run);
            check(cloud, owner, 2);
            SemaphoreStep.success("replacement/2", null);
            SemaphoreStep.waitForStart("freshAllocation/1", run);
            check(cloud, owner, 0);
            SemaphoreStep.success("freshAllocation/1", null);
            r.assertBuildStatusSuccess(r.waitForCompletion(run));
        });
    }

    @Test
    void queuedRetryIsRecoveredOnlyForTheInnermostMatchingScope() throws Throwable {
        sessions.then(r -> {
            var cloud = RetryMetadataTest.cloud(r);
            var job = r.createProject(WorkflowJob.class, "queue");
            // Keep Jenkins from provisioning a real pod. Supply a matching pre-upgrade template
            // directly to the recovery hook while the node request waits for a local executor.
            job.setDefinition(new CpsFlowDefinition("""
                podTemplate(label: 'outer') {
                    podTemplate(label: 'inner') {
                        int n = 0
                        retry(2) {
                            if (++n == 1) { error 'lost' }
                            node('worker') { echo 'replacement' }
                        }
                    }
                }
                """, true));
            var run = job.scheduleBuild2(0).waitForStart();
            await().atMost(30, TimeUnit.SECONDS)
                    .until(() -> r.jenkins.getQueue().getItems().length == 1);
            var scopes = run.getExecution().getCurrentExecutions(false).get(10, TimeUnit.SECONDS).stream()
                    .filter(PodTemplateStepExecution.class::isInstance)
                    .toList();
            assertEquals(2, scopes.size());
            for (var scope : scopes) {
                var ctx = scope.getContext();
                var template = new PodTemplate();
                template.setName("legacy");
                template.setLabel("unrelated");
                PodRetryListener.restoreQueuedAttempt(template, ctx);
                check(cloud, template, 0);
                template.setLabel("worker");
                PodRetryListener.restoreQueuedAttempt(template, ctx);
                PodRetryListener.restoreQueuedAttempt(template, ctx);
                check(cloud, template, ctx.get(PodTemplateContext.class) == null ? 0 : 1);
            }
            r.createOnlineSlave(Label.get("worker"));
            r.assertBuildStatusSuccess(r.waitForCompletion(run));
            assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
        });
    }

    @Test
    void defaultCloudLookupRejectsAmbiguousOrRemovedTemplates() throws Throwable {
        sessions.then(r -> {
            var cloud = RetryMetadataTest.cloud(r);
            var job = r.createProject(WorkflowJob.class, "owner");
            job.setDefinition(new CpsFlowDefinition("echo 'owner'", true));
            var run = r.buildAndAssertSuccess(job);
            var context = mock(StepContext.class);
            when(context.get(PodTemplateStep.class)).thenReturn(new PodTemplateStep());
            when(context.get(PodTemplateContext.class)).thenReturn(new PodTemplateContext(null, "legacy"));
            when(context.get(Run.class)).thenReturn(run);
            var unrelated = register(cloud, r.buildAndAssertSuccess(job), "legacy", null);
            assertNull(PodTemplateStepExecution.templateForNode(context));
            var owner = register(cloud, run, "legacy", null);
            assertSame(owner, PodTemplateStepExecution.templateForNode(context));
            var duplicate = register(cloud, run, "legacy", null);
            assertNull(PodTemplateStepExecution.templateForNode(context));
            cloud.removeDynamicTemplate(duplicate);
            cloud.removeDynamicTemplate(owner);
            assertNull(PodTemplateStepExecution.templateForNode(context));
            cloud.removeDynamicTemplate(unrelated);
            assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
        });
    }

    private static PodTemplate register(KubernetesCloud cloud, WorkflowRun run, String name, String namespace) {
        var t = new PodTemplate();
        t.setName(name);
        t.setLabel("worker");
        t.setNamespace(namespace);
        if (run != null) {
            t.setRun(run);
        }
        cloud.addDynamicTemplate(t);
        return t;
    }

    private static void check(KubernetesCloud cloud, PodTemplate template, int attempt) throws Exception {
        var agent = KubernetesSlave.builder().cloud(cloud).podTemplate(template).build();
        assertEquals(attempt, agent.getRetryAttempt());
        var metadata = template.build(agent).getMetadata();
        assertEquals(attempt == 0 ? null : "true", metadata.getLabels().get("kubernetes.jenkins.io/retry"));
        assertEquals(
                attempt == 0 ? null : Integer.toString(attempt),
                metadata.getAnnotations().get("kubernetes.jenkins.io/retry-attempt"));
    }
}
