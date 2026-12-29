package org.csanchez.jenkins.plugins.kubernetes.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import hudson.model.Label;
import java.util.List;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesCloud;
import org.csanchez.jenkins.plugins.kubernetes.KubernetesSlave;
import org.csanchez.jenkins.plugins.kubernetes.PodTemplate;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class RetryMetadataTest {
    static KubernetesCloud cloud(JenkinsRule r) {
        var cloud = new KubernetesCloud("local");
        cloud.setServerUrl("https://127.0.0.1:1");
        r.jenkins.clouds.add(cloud);
        return cloud;
    }

    static KubernetesSlave sample(KubernetesCloud cloud, int attempt) throws Exception {
        var templates = PodTemplateMap.get().getTemplates(cloud);
        assertEquals(1, templates.size());
        var resolved = cloud.getUnwrappedTemplate(templates.get(0));
        var agent = KubernetesSlave.builder().cloud(cloud).podTemplate(resolved).build();
        check(agent, attempt);
        return agent;
    }

    private static void check(KubernetesSlave agent, int attempt) {
        var pod = agent.getTemplate().build(agent);
        assertEquals(attempt > 0 ? "true" : null, pod.getMetadata().getLabels().get("kubernetes.jenkins.io/retry"));
        assertEquals(
                attempt > 0 ? String.valueOf(attempt) : null,
                pod.getMetadata().getAnnotations().get("kubernetes.jenkins.io/retry-attempt"));
    }

    @Test
    void actualRetryBodiesOnly(JenkinsRule r) throws Exception {
        var cloud = cloud(r);
        var base = new PodTemplate();
        base.setName("base");
        cloud.setTemplates(List.of(base));
        r.createOnlineSlave(Label.get("worker"));
        var job = r.createProject(WorkflowJob.class, "p");
        job.setDefinition(new CpsFlowDefinition("""
            podTemplate(label: 'worker', inheritFrom: 'base') {
                int n = 0
                retry(3) {
                    node('worker') {
                        semaphore 'attempt'
                        if (++n < 3) { error 'lost' }
                    }
                }
                node('worker') { semaphore 'fresh' }
            }
            """, true));
        var run = job.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("attempt/1", run);
        var original = sample(cloud, 0);
        sample(cloud, 0);
        SemaphoreStep.success("attempt/1", null);
        SemaphoreStep.waitForStart("attempt/2", run);
        var retry = sample(cloud, 1);
        sample(cloud, 1);
        SemaphoreStep.success("attempt/2", null);
        SemaphoreStep.waitForStart("attempt/3", run);
        sample(cloud, 2);
        check(original, 0);
        check(retry, 1);
        SemaphoreStep.success("attempt/3", null);
        SemaphoreStep.waitForStart("fresh/1", run);
        sample(cloud, 0);
        SemaphoreStep.success("fresh/1", null);
        r.assertBuildStatusSuccess(r.waitForCompletion(run));
        assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
    }

    @Test
    void declarativeReentersStageAfterAgentRemoval(JenkinsRule r) throws Exception {
        var cloud = cloud(r);
        var first = r.createOnlineSlave(Label.get("agent"));
        var job = r.createProject(WorkflowJob.class, "declarative");
        job.setDefinition(new CpsFlowDefinition("""
            pipeline {
                agent { kubernetes { label 'agent'; retries 2 } }
                stages {
                    stage('Execute') {
                        steps { echo 'enter-stage'; semaphore 'stageBody'; pwd() }
                    }
                }
            }
            """, true));
        var run = job.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("stageBody/1", run);
        sample(cloud, 0);
        r.createOnlineSlave(Label.get("agent"));
        r.jenkins.removeNode(first);
        SemaphoreStep.success("stageBody/1", null);
        r.waitForMessage("Retrying", run);
        SemaphoreStep.waitForStart("stageBody/2", run);
        sample(cloud, 1);
        SemaphoreStep.success("stageBody/2", null);
        r.assertBuildStatusSuccess(r.waitForCompletion(run));
        assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
    }

    @Test
    void parallelTemplatesStayIndependent(JenkinsRule r) throws Exception {
        var cloud = cloud(r);
        r.jenkins.setLabelString("a b");
        r.jenkins.setNumExecutors(2);
        var job = r.createProject(WorkflowJob.class, "parallel");
        job.setDefinition(new CpsFlowDefinition("""
            parallel left: {
                podTemplate(label: 'a') {
                    int n = 0
                    retry(2) {
                        node('a') {
                            if (++n == 1) { error 'retry left' }
                            semaphore 'left'
                        }
                    }
                }
            }, right: {
                podTemplate(label: 'b') {
                    node('b') { semaphore 'right' }
                }
            }
            """, true));
        var run = job.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("left/1", run);
        SemaphoreStep.waitForStart("right/1", run);
        var templates = PodTemplateMap.get().getTemplates(cloud);
        assertEquals(2, templates.size());
        for (var template : templates) {
            var agent =
                    KubernetesSlave.builder().cloud(cloud).podTemplate(template).build();
            check(agent, "a".equals(template.getLabel()) ? 1 : 0);
        }
        SemaphoreStep.success("left/1", null);
        SemaphoreStep.success("right/1", null);
        r.assertBuildStatusSuccess(r.waitForCompletion(run));
        assertTrue(PodTemplateMap.get().getTemplates(cloud).isEmpty());
    }

    @Test
    void sharedParallelLabelDoesNotPromoteSiblings(JenkinsRule r) throws Exception {
        var cloud = cloud(r);
        r.jenkins.setLabelString("shared");
        r.jenkins.setNumExecutors(2);
        var job = r.createProject(WorkflowJob.class, "shared");
        job.setDefinition(new CpsFlowDefinition("""
            podTemplate(label: 'shared') {
                parallel first: {
                    int n = 0
                    retry(2) {
                        node('shared') {
                            if (++n == 1) { error 'retry first' }
                            semaphore 'secondAttempt'
                        }
                    }
                }, other: {
                    node('shared') { semaphore 'sibling' }
                }
            }
            """, true));
        var run = job.scheduleBuild2(0).waitForStart();
        SemaphoreStep.waitForStart("sibling/1", run);
        SemaphoreStep.waitForStart("secondAttempt/1", run);
        sample(cloud, 0);
        SemaphoreStep.success("sibling/1", null);
        SemaphoreStep.success("secondAttempt/1", null);
        r.assertBuildStatusSuccess(r.waitForCompletion(run));
    }
}
