package io.github.caijiang.common.job.scheduler

import io.fabric8.kubernetes.api.model.Pod
import io.fabric8.kubernetes.api.model.PodBuilder
import io.fabric8.kubernetes.api.model.PodList
import io.fabric8.kubernetes.api.model.batch.v1.CronJob
import io.fabric8.kubernetes.api.model.batch.v1.Job
import io.fabric8.kubernetes.client.KubernetesClient
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation
import io.fabric8.kubernetes.client.dsl.PodResource
import io.fabric8.kubernetes.client.dsl.Resource
import io.fabric8.kubernetes.client.dsl.ScalableResource
import io.github.caijiang.common.job.worker.PersistentJob
import io.github.caijiang.common.job.worker.TemporaryJob
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledForJreRange
import org.junit.jupiter.api.condition.JRE
import org.mockito.Mockito.RETURNS_DEEP_STUBS
import org.mockito.kotlin.*
import java.util.TimeZone

// Fabric8 7.x 的 Pod 类需要 Java 11，避免 JUnit 在 Java 8 发现测试时加载它。
private fun workerPod() = PodBuilder()
    .withNewMetadata().withName("worker").withNamespace("test-ns").endMetadata()
    .withNewSpec().addNewContainer().withName("worker").withImage("sample:1").endContainer().endSpec()
    .build()

private class PodFixture {
    val source = mock<PodResource>()
    val client = mock<KubernetesClient>(defaultAnswer = RETURNS_DEEP_STUBS).apply {
        val namespace = mock<NonNamespaceOperation<Pod, PodList, PodResource>>()
        whenever(pods().inNamespace("test-ns")).thenReturn(namespace)
        whenever(namespace.withName("worker")).thenReturn(source)
    }
}

@EnabledForJreRange(min = JRE.JAVA_11)
class KubernetesJobSourceTest {
    private val fixture = PodFixture()
    private val scheduler = KubernetesJobScheduler(fixture.client)
    private val job = object : TemporaryJob, PersistentJob {
        override val type = "sample"
        override val name = "periodic"
        override val parameters = emptyMap<String, String>()
    }

    @Test
    fun missingSourcePodStopsBeforeCreatingJob() {
        val error = assertThrows(IllegalStateException::class.java) {
            scheduler.submitTemporaryJob("test-ns", "worker", job)
        }

        assertTrue(error.message.orEmpty().contains("test-ns/worker"))
        verify(fixture.source).get()
        verify(fixture.client, never()).batch()
    }

    @Test
    fun missingSpecStopsBeforeCreatingCronJob() {
        whenever(fixture.source.get()).thenReturn(PodBuilder().withNewMetadata().withName("worker").endMetadata().build())

        val error = assertThrows(IllegalStateException::class.java) {
            scheduler.submitPersistentJob("test-ns", "worker", "* * * * *", job, TimeZone.getTimeZone("UTC"))
        }

        assertTrue(error.message.orEmpty().contains("test-ns/worker"))
        assertTrue(error.message.orEmpty().contains("spec"))
        verify(fixture.client, never()).batch()
    }

    @Test
    fun labelsAndTemplateUseTheSamePod() {
        whenever(fixture.source.get()).thenReturn(workerPod(), null)
        val jobs = fixture.client.batch().v1().jobs()
        val resource = mock<ScalableResource<Job>>()
        whenever(jobs.resource(any<Job>())).thenReturn(resource)

        scheduler.submitTemporaryJob("test-ns", "worker", job)

        verify(fixture.source).get()
        val captured = argumentCaptor<Job>()
        verify(jobs).resource(captured.capture())
        verify(resource).create()
        val request = captured.firstValue
        assertEquals("worker", request.metadata.labels["job.common-ext.caijiang.github.io/deployment-id"])
        assertEquals(request.metadata.labels, request.spec.template.metadata.labels)
        assertEquals("sample:1", request.spec.template.spec.containers.single().image)
    }

    @Test
    fun cronJobAlsoReadsTheSourceOnce() {
        whenever(fixture.source.get()).thenReturn(workerPod(), null)
        val cronJobs = fixture.client.batch().v1().cronjobs()
        val resource = mock<Resource<CronJob>>()
        whenever(cronJobs.resource(any<CronJob>())).thenReturn(resource)

        scheduler.submitPersistentJob("test-ns", "worker", "* * * * *", job, TimeZone.getTimeZone("UTC"))

        verify(fixture.source).get()
        val captured = argumentCaptor<CronJob>()
        verify(cronJobs).resource(captured.capture())
        verify(resource).createOr(any())
        val request = captured.firstValue
        assertEquals(request.metadata.labels, request.spec.jobTemplate.spec.template.metadata.labels)
        assertEquals("sample", request.metadata.labels["job.common-ext.caijiang.github.io/type"])
    }
}
